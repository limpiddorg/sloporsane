"""Repository walkthrough picker and offline browser handoff."""
import asyncio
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


class WalkthroughScreen(DialogScreen):
    BINDINGS = [Binding('escape', 'back', show=False, priority=True),
                Binding('enter', 'confirm', show=False, priority=True)]
    DEFAULT_CSS = 'WalkthroughScreen OptionList { height: auto; max-height: 45vh; margin: 1 0; }'

    def compose(self):
        with Vertical(classes='popup-dialog'):
            yield Static('Walkthrough', classes='popup-heading')
            yield Static('', id='range', markup=False)
            yield Input(placeholder='Branch or commit')
            yield OptionList(classes='popup-list')
            yield Static('', id='walkthrough-status', classes='popup-status', markup=False)

    async def on_mount(self):
        self.page = 'scopes'
        self.choices = []
        self.field = self.query_one(Input)
        self.listing = self.query_one(OptionList)
        self.field.display = False
        await self.request(action='list')

    def status(self, text):
        self.query_one('#walkthrough-status', Static).update(text)

    async def request(self, **fields):
        self.pending = True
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
            if self.page == 'scopes' and self.sent['action'] == 'preview':
                self.edit_base(self.sent)
            self.status(event['error'] + ' · Esc Back')
        elif 'commits' in event:
            start = self.sent['offset']
            self.commits = (self.commits if start else []) + event['commits']
            self.head, self.more, self.search_text = event['head'], event['more'], self.sent['query']
            self.show_history(start)
        elif 'preview' in event:
            self.show_preview(event['preview'])
        elif 'document' in event:
            document = event['document']
            key = (document['id'], document['version'])
            if not any((item['id'], item['version']) == key for item in self.entries):
                entry = dict(id=key[0], version=key[1], title=document['content']['title'])
                self.entries.insert(0, entry)
                if self.branch and document.get('branch') == self.branch:
                    self.resume = dict(entry, base=document['base'])
            self.show_scopes()
            self.pending = True
            self.run_worker(self.open(event))
        else:
            self.target = event.get('target', '')
            self.branch = event.get('branch', '')
            self.entries = event['entries']
            self.resume = event.get('resume')
            self.show_scopes()

    def show_scopes(self):
        choices = []
        if last := self.resume:
            label = f"Continue · {last['title']} · v{last['version']} · since {last['base'][:8]}"
            choices.append((label, dict(action='preview', id=last['id'], version=last['version'])))
        self.show_choices('scopes', self.branch or 'Detached HEAD', choices + [
            ('Current branch', dict(action='generate', scope='branch')),
            ('Since commit', dict(action='history', query='', offset=0)),
            ('Uncommitted changes', dict(action='generate', scope='local')),
            ('Existing walkthrough', dict(action='existing')),
        ])

    def show_history(self, index):
        choices = [(f"{item['hash'][:8]}  {item['date']}  {item['subject']}",
                    dict(action='preview', scope='since', base=item['hash'])) for item in self.commits]
        if self.more:
            choices.append(('Load older commits', dict(action='history', offset=len(self.commits), query=self.search_text, base=self.head)))
        self.field.placeholder = 'Search messages or paste a commit hash'
        self.field.value = self.search_text
        self.show_choices('history', f"Since commit · {self.branch or 'Detached HEAD'}", choices)
        if choices:
            self.listing.highlighted = min(index, len(choices) - 1)
            self.status('↑↓ Browse · Tab Search · Enter Preview · Esc Back')
        else:
            self.field.focus()
            self.status('No matching commits. · Enter Search · Esc Back')

    def show_preview(self, preview):
        self.return_page = self.page
        self.return_index = self.listing.highlighted
        summary = (f"Since {preview['base'][:8]} · {preview['subject']}\n"
                   f"Commits: {preview['commits']} · Changed files: {preview['files']} · +{preview['added']} −{preview['removed']}\n"
                   'Includes uncommitted changes.' + (' No new changes.' if preview['unchanged'] else ''))
        update = 'id' in self.sent
        label = 'Open saved version' if preview['unchanged'] else ('Update' if update else 'Generate')
        confirm = dict(self.sent, action='update' if update else 'generate', confirmation=preview['confirmation'])
        self.show_choices('preview', summary, [(label, confirm), ('Back', dict(action='back'))])

    def edit_base(self, choice):
        self.page = 'base'
        self.selection = choice
        self.listing.display = False
        self.field.display = True
        branch = choice.get('scope') == 'branch'
        self.field.value = self.target if branch else ''
        self.field.placeholder = 'Branch or commit' if branch else 'Leave blank to keep the original base'
        self.field.focus()
        self.status('Target branch · Enter Generate' if branch else 'Starting commit · Enter Confirm')

    def show_versions(self):
        if not self.entries:
            self.status('No saved walkthroughs yet.')
            return
        choices = []
        seen = set()
        for item in self.entries:
            key = dict(id=item['id'], version=item['version'])
            label = f"{item['title']} · v{item['version']}"
            choices.append(('Open · ' + label, dict(action='open', **key)))
            if item['id'] not in seen:
                choices.append(('Update · ' + label, dict(action='update', **key)))
                seen.add(item['id'])
        self.show_choices('versions', 'Saved versions', choices)

    def show_choices(self, page, heading, choices):
        self.page = page
        self.query_one('#range', Static).update(heading)
        self.field.display = page == 'history'
        self.choices = choices
        self.listing.display = True
        self.listing.clear_options()
        self.listing.add_options([Option(Text(label, no_wrap=True, overflow='ellipsis')) for label, _ in choices])
        if choices:
            self.listing.highlighted = 0
            self.listing.focus()
        self.status('Enter Select · Esc Close' if page == 'scopes' else 'Enter Select · Esc Back')

    async def open(self, event):
        try:
            opened = await asyncio.to_thread(open_document, event['document'])
            self.status(('No new changes. ' if event.get('unchanged') else '') +
                        ('Opened in browser.' if opened else 'No browser. Open the saved version on web or mobile.') + ' · Esc Close')
        except (OSError, webbrowser.Error) as error:
            self.status(str(error))
        finally:
            self.pending = False

    async def action_confirm(self):
        if self.pending:
            return
        if self.page == 'history' and self.field.has_focus:
            await self.request(action='history', query=self.field.value.strip(), offset=0)
        elif self.page == 'base':
            await self.request(**self.selection, base=self.field.value.strip())
        elif self.listing.highlighted is not None:
            _, choice = self.choices[self.listing.highlighted]
            if choice['action'] == 'existing':
                self.show_versions()
            elif choice['action'] == 'back':
                self.action_back()
            elif choice.get('scope') == 'branch' or (self.page == 'versions' and choice['action'] == 'update'):
                self.edit_base(choice)
            else:
                await self.request(**choice)

    def action_back(self):
        if self.pending or self.page == 'scopes':
            self.dismiss()
        elif self.page == 'preview' and self.return_page == 'history':
            self.show_history(self.return_index)
        else:
            self.show_scopes()
