"""Switch worktrees, or explicitly enter batch selection."""
from time import time
from rich.table import Table
from rich.text import Text
from textual.app import ComposeResult
from textual.binding import Binding
from textual.containers import Horizontal, Vertical
from textual.message import Message
from textual.widgets import Button, Input, OptionList, Rule, Static
from textual.widgets.option_list import Option
from .config import TITLE_MD, INPUT_BACKGROUND_COLOR
from .dialog_screen import DialogScreen
from .worktree_delete_screen import DeleteScreen, WorktreeDeleteScreen


def age(item):
    if item.get('current'):
        return 'Now'
    if not item.get('lastUsed'):
        return 'Never'
    minutes = int((time() - item['lastUsed'] / 1000) // 60)
    if minutes < 1:
        return 'Just now'
    if minutes < 60:
        return f'{minutes} min ago'
    if minutes < 1440:
        return f'{minutes // 60} h ago'
    return 'Yesterday' if minutes < 2880 else f'{minutes // 1440} days ago'


def row(branch, status, last, size, marked=False):
    table = Table.grid(expand=True, padding=(0, 1))
    table.add_column(ratio=1, no_wrap=True, overflow='ellipsis')
    table.add_column(width=24, no_wrap=True, overflow='ellipsis')
    table.add_column(width=12, no_wrap=True)
    table.add_column(width=9, justify='right', no_wrap=True)
    table.add_row(Text(branch), Text(status, style=TITLE_MD), Text(last), Text(size),
                  style=f'on {INPUT_BACKGROUND_COLOR}' if marked else '')
    return table


class WorktreeScreen(DialogScreen):
    BINDINGS = [Binding('escape', 'back', show=False, priority=True),
                Binding('left', 'choose(0)', show=False, priority=True),
                Binding('right', 'choose(1)', show=False, priority=True),
                Binding('space', 'mark', show=False, priority=True),
                Binding('enter', 'confirm', show=False, priority=True)]
    DEFAULT_CSS = '''
    WorktreeScreen #worktree-picker { margin: 1 0 0 0; }
    WorktreeScreen #worktree-list { height: auto; max-height: 45vh; }
    WorktreeScreen #worktree-name { margin: 1 0; }
    WorktreeScreen #worktree-actions { height: 1; margin: 1 0; }
    WorktreeScreen #worktree-total { width: 1fr; text-align: right; }
    WorktreeScreen Button { margin-right: 1; }
    WorktreeScreen Button.selected-action { background: $depth-md !important; color: $foreground !important; }
    '''

    class Requested(Message):
        def __init__(self, screen, payload):
            super().__init__()
            self.screen, self.payload = screen, payload
            if screen.cleanup:
                self.payload['cleanup'] = screen.cleanup

    class Closed(Message):
        def __init__(self, screen):
            super().__init__()
            self.screen = screen

    def __init__(self, created_worktrees=(), *, requires_slop=False):
        super().__init__()
        self.groups = iter(created_worktrees) if created_worktrees else None
        self.requires_slop = requires_slop
        self.cleanup = None
        self.pending = self.finished = self.creating = self.selecting = False
        self.entries = []
        self.marked = set()
        self.sizes = {}
        self.estimates = set()
        self.choice = 0
        self.size_request = None

    def compose(self) -> ComposeResult:
        with Vertical(classes='popup-dialog'):
            if self.groups is not None:
                yield Static('Session deleted', classes='popup-heading')
                yield Static('', id='worktree-status', classes='popup-status')
                return
            yield Static('Worktrees', classes='popup-heading', markup=False)
            yield Static('Switching worktrees automatically updates your working directory.', classes='popup-status')
            with Vertical(id='worktree-picker', classes='popup-picker'):
                yield Static(row('Branch', 'Status', 'Last used ↓', 'Size'), id='worktree-columns', classes='popup-columns')
                yield Rule(line_style='solid', classes='popup-separator')
                yield OptionList(id='worktree-list', classes='popup-list')
            yield Static('', id='worktree-path', classes='popup-status', markup=False)
            with Horizontal(id='worktree-actions'):
                yield Button('Switch', id='worktree-left')
                yield Button('Select', id='worktree-right')
                yield Static('', id='worktree-total')
            yield Input(placeholder='Worktree name', id='worktree-name')
            yield Static('', id='worktree-status', classes='popup-status', markup=False)

    def on_mount(self):
        if self.requires_slop:
            dialog = DeleteScreen('worktree', 'Switch to Slop to review worktrees created by the deleted session?',
                                  'Cancel keeps the worktrees.', action_label='Switch to Slop')
            dialog.heading = 'Session deleted'
            self.app.push_screen(dialog, self.switch_for_cleanup)
        elif self.groups is not None:
            self.next_cleanup()
        else:
            self.query_one(Input).display = False
            self.request({'type': 'worktree.list'})

    def switch_for_cleanup(self, confirmed):
        if not confirmed or not self.app.connected:
            self.action_back(close=True)
            return
        self.query_one('#worktree-status', Static).update('Switching to Slop… · Esc Close')
        self.app.send_mode('slop', cleanup=self)

    def next_cleanup(self):
        # A peer can hold only one pending preview, even across repositories.
        group = next(self.groups, None)
        if not group or not self.app.connected:
            self.action_back(close=True)
            return
        self.cleanup = group['cleanup']
        self.size_request = None
        self.sizes = {}
        self.estimates.clear()
        self.request({'type': 'worktree.preview', 'paths': group['paths']})

    def request(self, payload):
        if self.pending or self.finished:
            return
        self.pending = True
        if not self.cleanup:
            self.query_one(Input).disabled = True
            self.update_actions()
        loading = payload['type'] == 'worktree.list' or (self.cleanup and payload['type'] == 'worktree.preview')
        self.query_one('#worktree-status', Static).update('Loading worktrees… · Esc Close' if loading else 'Updating worktrees… · Esc Close')
        self.post_message(self.Requested(self, payload))

    def disk_size(self, paths):
        values = [self.sizes[path] for path in paths if self.sizes.get(path) is not None]
        if paths and not values:
            return '…' if any(path not in self.sizes for path in paths) else 'N/A'
        total = sum(values)
        label = f'{total / 1e9:.1f} GB' if total >= 1e9 else f'{(total + 999999) // 1000000} MB'
        return '≈' + label if len(values) != len(paths) or self.estimates.intersection(paths) else label

    def measure(self, scan=''):
        self.size_request = None
        self.post_message(self.Requested(self, {'type': 'worktree.sizes', 'progressive': True, 'scan': scan}))

    def receive(self, event):
        kind = event['type']
        if kind == 'worktree.sizes' or self.size_request and event.get('requestId') == self.size_request:
            if kind == 'worktree.sizes':
                self.sizes = event['sizes']
                self.estimates = set(event.get('partial', ())).union(event.get('cached', ()))
                if event.get('scan'):
                    self.measure(event['scan'])
            if not event.get('scan'):
                for item in self.entries:
                    self.sizes.setdefault(item['path'], None)
            if event.get('error'):
                self.notify(event['error'], title='Disk usage', severity='warning', markup=False)
            if not self.cleanup:
                self.populate(self.index())
            if isinstance(self.app.screen, WorktreeDeleteScreen):
                self.app.screen.refresh_sizes(self.disk_size)
            return
        self.pending = False
        if self.groups is not None:
            self.receive_cleanup(event)
            return
        self.query_one(Input).disabled = False
        if kind == 'worktree.switched':
            self.action_back(close=True)
            return
        if kind in ('worktree.listed', 'worktree.deleted'):
            self.entries = [item for item in event['worktrees'] if not item.get('bare') and not item.get('prunable')]
            for item in self.entries:
                item.setdefault('current', item['path'] == event['workspace'])
            self.selecting = False
            self.choice = 0
            self.marked.clear()
            self.populate(next((i for i, item in enumerate(self.entries) if item['current']), -1))
            self.measure()
        self.update_actions()
        (self.query_one(Input) if self.creating else self.query_one(OptionList)).focus()
        self.help_line()
        if kind == 'worktree.previewed':
            self.review(event)
        elif event.get('error'):
            self.query_one('#worktree-status', Static).update(event['error'] + ' · Esc Back')
        elif kind == 'worktree.deleted':
            self.query_one('#worktree-status', Static).update(f"{event['deleted']} deleted · {self.result_summary} · Esc Close")

    def receive_cleanup(self, event):
        if self.requires_slop:
            if event['type'] == 'mode.updated' and event.get('mode') == 'slop':
                self.requires_slop = False
                self.next_cleanup()
            elif isinstance(self.app.screen, DeleteScreen):
                self.app.screen.dismiss(False)
            else:
                self.notify(event.get('error', 'Could not switch to Slop.'), title='Worktrees', severity='error', markup=False)
                self.action_back(close=True)
            return
        if event['type'] == 'worktree.previewed':
            self.entries = event['targets']
            self.measure()
            self.review(event)
            return
        if event.get('error'):
            self.notify(event['error'], title='Worktrees', severity='error', markup=False)
        elif event['type'] == 'worktree.deleted':
            self.notify(f"{event['deleted']} deleted · {self.result_summary}", title='Worktrees')
        if isinstance(self.app.screen, WorktreeDeleteScreen):
            self.app.screen.dismiss(False)  # Disconnect invalidated the pending confirmation.
        else:
            self.next_cleanup()

    def review(self, plan, warning=False, delete_sessions=False):
        paths = [target['path'] for target in plan['targets']]
        screen = WorktreeDeleteScreen(plan, self.disk_size, warning, delete_sessions, cleanup=bool(self.cleanup))
        def answer(confirmed):
            if not confirmed:
                if self.cleanup:
                    self.next_cleanup()
                return
            delete = screen.delete_sessions
            if (plan['requiresLoss'] or delete) and not warning:
                self.review(plan, True, delete)
                return
            moved = sum(not delete and not c['remove'] for c in plan['conversations'])
            removed = len(plan['conversations']) - moved
            self.result_summary = f'{self.disk_size(paths)} freed · {moved} moved to Primary'
            if removed:
                self.result_summary += f' · {removed} sessions deleted'
            self.request({'type': 'worktree.remove', 'paths': paths, 'confirmation': plan['confirmation'],
                          'acceptLoss': warning, 'deleteSessions': delete})
        self.app.push_screen(screen, answer)

    def index(self):
        i = self.query_one(OptionList).highlighted
        return -1 if i is None else i - int(not self.selecting)

    def populate(self, index):
        listing = self.query_one(OptionList)
        listing.clear_options()
        if not self.selecting:
            listing.add_option(Option('New…'))
        paths = [item['path'] for item in self.entries]
        repo = next((item['path'].split('/')[-1] for item in self.entries if item.get('primary')), '')
        self.query_one('.popup-heading', Static).update(f'Worktrees   {repo} · {len(paths)} worktrees · {self.disk_size(paths)} on disk')
        for item in self.entries:
            path = item['path']
            marked = path in self.marked
            prefix = ('[x] ' if marked else '[ ] ' if item.get('selectable') else '    ') if self.selecting else ''
            labels = [('current', 'Current'), ('primary', 'Primary'), ('external', 'External'),
                      ('opened', 'Open in another session'), ('locked', 'Git locked')]
            status = ' · '.join(label for key, label in labels if item.get(key))
            branch = item.get('branch', 'detached').removeprefix('refs/heads/')
            listing.add_option(Option(row(prefix + branch, status, age(item), self.disk_size([path]), marked)))
        listing.highlighted = max(0, index + int(not self.selecting)) if listing.option_count else None
        self.update_actions()

    def help_line(self):
        mode = 'Space Toggle · ' if self.selecting else ''
        self.query_one('#worktree-status', Static).update(f'↑/↓ Worktree · {mode}←/→ Action · Enter Confirm · Esc ' + ('Cancel' if self.selecting else 'Close'))

    def check_action(self, action, parameters):
        if action in ('choose', 'confirm', 'mark'):
            return self.groups is None and not self.creating and not self.pending
        return super().check_action(action, parameters)

    def action_choose(self, choice):
        self.choice = choice
        self.update_actions()

    def action_mark(self):
        if self.pending:
            return
        index = self.index()
        if self.selecting and index >= 0 and self.entries[index].get('selectable'):
            self.marked.symmetric_difference_update([self.entries[index]['path']])
            self.populate(index)
            self.help_line()

    def update_actions(self):
        index = self.index()
        for i, button in enumerate(self.query('#worktree-actions Button')):
            button.label = (('Cancel', 'Delete') if self.selecting else ('Switch', 'Select'))[i]
            button.set_class(self.choice == i, 'selected-action')
            button.disabled = self.pending or (self.selecting and i == 1 and not self.marked)
        path = self.entries[index]['path'] if 0 <= index < len(self.entries) else ''
        self.query_one('#worktree-path', Static).update(path)
        self.query_one('#worktree-total', Static).update(f'{len(self.marked)} selected · {self.disk_size(self.marked)}' if self.selecting else '')

    def on_option_list_option_highlighted(self, event):
        self.update_actions()

    def on_button_pressed(self, event):
        event.stop()
        self.action_choose(int(event.button.id == 'worktree-right'))
        self.action_confirm()

    def change_mode(self):
        index = self.index()
        self.choice = 0
        self.selecting = not self.selecting
        self.marked.clear()
        self.populate(index)
        self.help_line()
        self.query_one(OptionList).focus()

    def action_confirm(self):
        if self.pending or self.creating:
            return
        index = self.index()
        if self.selecting and self.choice:
            if self.marked:
                self.request({'type': 'worktree.preview', 'paths': sorted(self.marked)})
        elif self.selecting or self.choice:
            self.change_mode()
        elif index == -1:
            self.creating = True
            self.show_picker(False)
            self.query_one(Input).focus()
            self.query_one('#worktree-status', Static).update('Create from committed HEAD; local changes are not copied. Enter Create · Esc Back')
        else:
            self.request({'type': 'worktree.switch', 'path': self.entries[index]['path']})

    def on_option_list_option_selected(self, event):
        event.stop()
        if self.selecting:
            self.action_mark()
        else:
            self.action_confirm()

    def show_picker(self, visible):
        for selector in ('#worktree-picker', '#worktree-path', '#worktree-actions'):
            self.query_one(selector).display = visible
        self.query_one(Input).display = not visible

    def on_input_submitted(self, event):
        event.stop()
        if event.value.strip():
            self.request({'type': 'worktree.create', 'name': event.value.strip()})

    def action_back(self, close=False):
        if self.pending:
            close = True
        if self.selecting and not close:
            self.change_mode()
        elif self.creating and not close:
            self.creating = False
            self.show_picker(True)
            self.query_one(OptionList).focus()
            self.help_line()
        else:
            self.finished = True
            self.post_message(self.Closed(self))
