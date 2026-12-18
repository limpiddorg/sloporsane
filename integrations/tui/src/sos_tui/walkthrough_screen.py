"""Repository walkthrough picker and offline browser handoff."""
import asyncio
from datetime import datetime
import json
from pathlib import Path
import tempfile
from threading import Timer
import webbrowser

from rich.text import Text
from textual.binding import Binding
from textual.containers import Vertical
from textual.widgets import Input, OptionList, Static
from textual.widgets.option_list import Option

from .dialog_screen import DialogScreen


def viewer_html(document):
    # Always run the bundled viewer, never a script supplied by a remote daemon.
    source = Path(__file__).with_name('viewer.js')
    if not source.exists():
        source = source.parents[3] / 'web/frontend/src/walkthrough/viewer.js'
    data = json.dumps(document, ensure_ascii=True).replace('<', r'\u003c')
    return ("<!doctype html><html lang=en><meta charset=utf-8>"
            "<meta http-equiv=Content-Security-Policy content=\"default-src 'none'; script-src 'unsafe-inline'; "
            "style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'\">"
            "<meta name=viewport content='width=device-width, initial-scale=1'><title>Walkthrough</title>"
            "<body style='margin:0'><div id=viewer></div>"
            f"<script type=application/json id=doc>{data}</script><script type=module>\n"
            f"{source.read_text(encoding='utf-8')}\n"
            "renderWalkthrough(document.getElementById('viewer'), JSON.parse(document.getElementById('doc').textContent));"
            "</script></body></html>")


def open_document(document):
    # A private temporary file on the TUI host, not a server path or a bearer URL.
    directory = tempfile.TemporaryDirectory(prefix='sos-walkthrough-')
    opened = False
    try:
        path = Path(directory.name) / 'index.html'
        path.write_text(viewer_html(document), encoding='utf-8')
        path.chmod(0o600)
        opened = webbrowser.open(path.as_uri())
        return opened
    finally:
        if opened:
            # Keep the private directory alive for asynchronous launchers, at most until exit.
            cleanup = Timer(60, directory.cleanup)
            cleanup.daemon = True
            cleanup.start()
        else:
            directory.cleanup()


def download_document(document):
    html = viewer_html(document)
    directory = Path.home() / 'Downloads'
    directory.mkdir(mode=0o700, exist_ok=True)
    # A unique, private file; never use a remote branch or title as a path.
    prefix = f"walkthrough-{document['id']:d}-v{document['version']:d}-"
    output = tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', dir=directory,
                                         prefix=prefix, suffix='.html', delete=False)
    try:
        with output:
            output.write(html)
    except OSError:
        Path(output.name).unlink(missing_ok=True)
        raise
    return Path(output.name)


def date(seconds):
    return datetime.fromtimestamp(seconds).strftime('%Y-%m-%d %H:%M') if seconds else 'Date unavailable'


def saved_label(entry, *, previous=False):
    local = entry['scope'] == 'snapshot'
    kind = 'Local snapshot' if local else 'Commit range' if entry['scope'] == 'range' else 'Walkthrough'
    if entry['version'] > 1:
        kind += ' (update)'
    end = 'Local edits' if local else entry['head'][:7]
    label = 'Previous walkthrough' if previous else kind
    return f"{label}  {entry['base'][:7]} → {end}  {date(entry['created'])}"


def commit_label(commit):
    return f"{commit['hash'][:7]}  {commit['date']}  {commit['subject']}"


def count(n, unit):
    plural = 'activities' if unit == 'activity' else unit + 's'
    return f'{n} {unit if n == 1 else plural}'


class WalkthroughScreen(DialogScreen):
    SAVED_HELP = 'Enter Open in browser · D Download HTML · Esc Back'
    BINDINGS = [Binding('escape', 'back', show=False, priority=True),
                Binding('d', 'download', show=False),
                Binding('enter', 'confirm', show=False, priority=True)]
    DEFAULT_CSS = '''
    WalkthroughScreen .popup-dialog { overflow-y: auto; }
    WalkthroughScreen OptionList { height: auto; max-height: 45vh; margin: 1 0;
        text-wrap: nowrap; text-overflow: ellipsis; }
    WalkthroughScreen #range { text-wrap: nowrap; text-overflow: ellipsis; }
    WalkthroughScreen .popup-heading { text-overflow: ellipsis; }
    WalkthroughScreen #sources { max-height: 20vh; margin-top: 0; }
    '''

    def compose(self):
        with Vertical(classes='popup-dialog'):
            yield Static('Walkthrough', classes='popup-heading', markup=False)
            yield Static('', id='range', markup=False)
            yield Input(placeholder='Search messages or paste a commit hash')
            yield OptionList(id='choices', classes='popup-list')
            yield Static('Conversations used for this walkthrough', id='source-title', classes='popup-section')
            yield OptionList(id='sources', classes='popup-list')
            yield Static('', id='walkthrough-status', classes='popup-status', markup=False)

    async def on_mount(self):
        self.page = 'scopes'
        self.choices = []
        self.field = self.query_one(Input)
        self.listing = self.query_one('#choices', OptionList)
        self.sources = self.query_one('#sources', OptionList)
        self.source_title = self.query_one('#source-title', Static)
        self.field.display = self.listing.display = self.sources.display = self.source_title.display = False
        self.notice = ''
        await self.request(action='list', scope='range')

    def status(self, text):
        self.query_one('#walkthrough-status', Static).update(text)

    async def request(self, *, download=False, **fields):
        self.pending = True
        self.download = download
        self.sent = fields
        self.status('Generating walkthrough…' if fields['action'] in ('generate', 'update') else 'Loading…')
        self.app.request_number += 1
        request_id = str(self.app.request_number)
        self.app.walkthrough_requests[request_id] = self
        try:
            await self.app.client.send({'type': 'walkthrough', 'requestId': request_id, **fields})
        except (OSError, ValueError) as error:
            self.app.walkthrough_requests.pop(request_id, None)
            self.receive({'error': str(error)})

    def receive(self, event):
        self.pending = False
        if 'error' in event:
            self.show_choices('error', event['error'], [('Reload', 'reload')])
        elif 'commits' in event:
            offset = self.sent['offset']
            self.commits = (self.commits if offset else []) + event['commits']
            self.more, self.search_text = event['more'], self.sent['query']
            self.show_history(offset)
        elif 'preview' in event:
            preview = event['preview']
            if preview['head'] != self.tip['hash'] or preview['branch'] != self.branch:
                self.show_choices('error', 'History changed.', [('Reload', 'reload')])
                return
            self.preview = preview
            self.show_preview()
        elif 'document' in event:
            self.pending = True
            self.status('Saving HTML…' if self.download else 'Opening in browser…')
            self.run_worker(self.deliver(event['document']))
        else:
            self.branch = event['branch']
            self.repository = event['repository']
            self.entries = event['entries']
            self.updates = [item for item in self.entries if item['compatible']]
            self.tip, self.default_start = event.get('tip'), event.get('start')
            self.show_scopes()
            if self.notice:
                self.status(self.notice + ' · Esc Close')
                self.notice = ''

    def show_choices(self, page, heading, choices, index=0):
        self.page = page
        title = 'Walkthrough'
        if page == 'preview':
            title = {'range': 'Commit range', 'snapshot': 'Uncommitted changes', 'update': 'Update walkthrough'}[self.scope]
            title += ' · ' + (self.branch or 'Detached HEAD')
        self.query_one('.popup-heading', Static).update(title)
        self.query_one('#range', Static).update(heading)
        self.field.display = page == 'history'
        self.sources.display = self.source_title.display = False
        self.choices = choices
        self.listing.display = bool(choices)
        self.listing.clear_options()
        self.listing.add_options([Option(Text(label)) for label, _ in choices])
        if choices:
            self.listing.highlighted = min(index, len(choices) - 1)
            self.listing.focus()
        self.status('Enter Select · Esc Close' if page == 'scopes' else 'Enter Select · Esc Back')

    def show_scopes(self):
        choices = [('Update walkthrough', 'update')] if self.updates else []
        choices.extend([('Commit range', 'range'), ('Uncommitted changes', 'snapshot'),
                        ('Saved walkthroughs', 'saved')])
        self.show_choices('scopes', f"{self.repository} · {self.branch or 'Detached HEAD'}", choices)

    def show_saved(self, previous=False):
        entries = self.updates if previous else self.entries
        if not entries:
            self.status('No saved walkthroughs yet.')
            return
        self.show_choices('previous' if previous else 'saved',
                          'Previous walkthrough' if previous else 'Saved walkthroughs · Created ↓',
                          [(saved_label(entry), entry) for entry in entries],
                          entries.index(self.previous) if previous else 0)
        if not previous:
            self.status(self.SAVED_HELP)

    async def fetch_history(self, query='', offset=0):
        fields = dict(action='history', base=self.tip['hash'], query=query, offset=offset)
        if self.endpoint == 'end':
            fields['after'] = self.previous['head'] if self.previous else self.start['hash']
        await self.request(**fields)

    def show_history(self, offset):
        choices = []
        index = 0
        for i, item in enumerate(self.commits):
            if self.endpoint == 'start' and item['hash'] == self.tip['hash']:
                continue
            if i < offset:
                index += 1
            choices.append((commit_label(item), item))
        if self.more:
            choices.append(('Load older commits', 'more'))
        self.field.value = self.search_text
        heading = 'Start after' if self.endpoint == 'start' else 'New End Commit' if self.previous else 'End at'
        self.show_choices('history', heading, choices, index)
        if choices:
            self.status('↑↓ Browse · Tab Search · Enter Select · Esc Back')
        else:
            self.field.focus()
            self.status('No matching commits. · Enter Search · Esc Back')

    async def fetch_preview(self):
        fields = dict(action='preview', scope='snapshot' if self.scope == 'snapshot' else 'range')
        if self.previous:
            fields.update(id=self.previous['id'], version=self.previous['version'], end=self.end['hash'])
        elif self.scope == 'range':
            fields.update(base=self.start['hash'], end=self.end['hash'])
        self.selection = fields
        await self.request(**fields)

    def show_preview(self):
        preview = self.preview
        if self.previous:
            choices = [(saved_label(self.previous, previous=True), 'previous'),
                       ('New End Commit  ' + commit_label(self.end), 'end')]
        elif self.scope == 'range':
            choices = [('Start after  ' + commit_label(self.start), 'start'),
                       ('End at       ' + commit_label(self.end), 'end')]
        else:
            choices = []
        sources = sorted(preview.get('conversations', []), key=lambda source: source['date'], reverse=True)
        summary = preview.get('error')
        if not summary:
            activities = sum(item['activities'] for item in sources)
            summary = ' · '.join([count(preview['commits'], 'new commit'), count(preview['files'], 'file'),
                                  count(activities, 'activity')])
            if preview['files'] and not preview['unchanged']:
                choices.append(('Create', 'create'))
            else:
                summary += ' · No new changes.'
        if self.scope == 'snapshot':
            summary = f'Latest commit  {commit_label(self.tip)}\n{summary}'
        self.show_choices('preview', summary, choices, max(0, len(choices) - 1))
        if sources:
            self.sources.clear_options()
            self.sources.add_options([Option(Text(f"{date(item['date'])}  {count(item['activities'], 'activity')}  "
                                                 f"{' '.join(item['title'].split()) or 'Untitled conversation'}"))
                                      for item in sources])
            self.sources.display = self.source_title.display = True
            self.status('Enter Select · Tab Conversations · Esc Back')
        elif not choices:
            self.status('Esc Back')

    async def deliver(self, document):
        try:
            if self.download:
                path = await asyncio.to_thread(download_document, document)
                message = f'Saved {path}'
            else:
                opened = await asyncio.to_thread(open_document, document)
                message = 'Opened in browser.' if opened else 'No browser. Download HTML from Saved walkthroughs or open on web or mobile.'
        except (OSError, webbrowser.Error, KeyError, TypeError, ValueError) as error:
            message = str(error)
        if self.sent['action'] == 'open':
            self.pending = False
            self.status(message + '\n' + self.SAVED_HELP)
        else:
            # Refresh eligibility and timestamps from the daemon after saving a revision.
            self.notice = message
            await self.request(action='list', scope='range')

    async def on_option_list_option_selected(self, event):
        if event.option_list is self.listing:
            await self.action_confirm()

    async def action_download(self):
        if self.page == 'saved':
            await self.action_confirm(download=True)

    async def action_confirm(self, download=False):
        if self.pending or self.sources.has_focus:
            return
        if self.page == 'history' and self.field.has_focus:
            await self.fetch_history(self.field.value.strip())
            return
        if self.listing.highlighted is None:
            return
        _, choice = self.choices[self.listing.highlighted]
        if self.page == 'saved':
            await self.request(action='open', id=choice['id'], version=choice['version'], download=download)
        elif self.page == 'previous':
            self.previous, self.end = choice, self.tip
            await self.fetch_preview()
        elif self.page == 'history':
            if choice == 'more':
                await self.fetch_history(self.search_text, len(self.commits))
                return
            if self.endpoint == 'start':
                self.start, self.end = choice, self.tip
            else:
                self.end = choice
            await self.fetch_preview()
        elif choice == 'reload':
            await self.request(action='list', scope='range')
        elif choice in ('saved', 'previous'):
            self.show_saved(previous=choice == 'previous')
        elif choice in ('start', 'end'):
            self.endpoint = choice
            await self.fetch_history()
        elif choice == 'create':
            await self.request(**dict(self.selection, action='update' if self.previous else 'generate',
                                      confirmation=self.preview['confirmation']))
        elif not self.tip or (choice == 'range' and not self.default_start):
            self.status('No earlier commit.' if self.tip else 'No commits yet.')
        else:
            self.scope = choice
            self.previous = self.updates[0] if choice == 'update' else None
            self.start, self.end = self.default_start, self.tip
            await self.fetch_preview()

    def action_back(self):
        if self.pending or self.page in ('scopes', 'error'):
            self.dismiss()
        elif self.page in ('history', 'previous'):
            self.show_preview()
        else:
            self.show_scopes()
