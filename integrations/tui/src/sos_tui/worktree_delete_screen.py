"""Explicit confirmation for destructive actions."""
from textual.binding import Binding
from textual import events, on
from textual.containers import Horizontal, Vertical
from textual.widgets import Button, Checkbox, Static
from .dialog_screen import DialogScreen
from .config import MISC_MD, TITLE_MD
from rich.text import Text


class DeleteScreen(DialogScreen):
    AUTO_FOCUS = ".selected-action"
    BINDINGS = [Binding("enter", "confirm", show=False, priority=True),
                Binding("left", "select_action('cancel')", show=False, priority=True),
                Binding("right", "select_action('validate')", show=False, priority=True),
                Binding("escape", "back", show=False, priority=True)]
    DEFAULT_CSS = """
    DeleteScreen Horizontal { height: 1; margin-top: 1; }
    DeleteScreen Button { margin-right: 1; }
    DeleteScreen Button.selected-action { background: $depth-md !important; color: $foreground !important; }
    """

    def __init__(self, kind, *lines, action_label='Delete'):
        super().__init__()
        self.kind = kind
        self.lines = lines
        self.action_label = action_label
        self.selected_action = "cancel"

    def compose(self):
        with Vertical(classes="popup-dialog"):
            yield Static(getattr(self, 'heading', f"Delete {self.kind}"), classes="popup-heading")
            for line in self.lines:
                yield line if isinstance(line, (Checkbox, Static)) else Static(line, markup=False)
            with Horizontal(id=f"{self.kind}-delete-actions"):
                yield Button("Cancel", id=f"{self.kind}-delete-cancel", classes="selected-action")
                yield Button(self.action_label, id=f"{self.kind}-delete-validate")
            yield Static("←/→ Action · Enter Confirm · Esc Cancel", classes="popup-status")

    def action_select_action(self, action):
        self.query_one(f"#{self.kind}-delete-{action}", Button).focus()

    @on(events.DescendantFocus)
    def select_focused_action(self, event):
        if isinstance(event.widget, Button):
            self.selected_action = "validate" if event.widget.id == f"{self.kind}-delete-validate" else "cancel"
            for button in self.query(Button):
                button.set_class(button is event.widget, "selected-action")

    def on_button_pressed(self, event):
        event.stop()
        self.dismiss(event.button.id == f"{self.kind}-delete-validate")

    def action_confirm(self):
        self.dismiss(self.selected_action == "validate")

    def action_back(self):
        self.dismiss(False)


class WorktreeDeleteScreen(DeleteScreen):
    DEFAULT_CSS = '''
    WorktreeDeleteScreen .popup-dialog { overflow-y: auto; }
    WorktreeDeleteScreen Checkbox { border: none; padding: 0; height: 1; background: transparent; }
    '''
    BINDINGS = [Binding('space', 'toggle_sessions', show=False, priority=True)]

    def refresh_sizes(self, size):
        for line, paths, prefix, suffix in self.size_lines:
            line.update(prefix + size(paths) + suffix)

    def __init__(self, plan, size, warning, delete_sessions=False, *, cleanup=False):
        self.size_lines = []
        self.delete_sessions = delete_sessions
        self.toggle = None
        targets = plan['targets']
        moving = [c for c in plan['conversations'] if not c['remove']]
        removing = [c for c in plan['conversations'] if c['remove']]
        def branch(item):
            return item.get('branch', 'detached').removeprefix('refs/heads/')
        def conversation(item):
            return Text.assemble((item['title'], MISC_MD), ('  Current' if item['current'] else '', TITLE_MD))
        lines = []
        if cleanup:
            lines.append('Session deleted. Cancel keeps the worktrees created by the session.')
        if warning:
            self.heading = 'Confirm permanent deletion'
            dirty = [item for item in targets if item['dirty']]
            if dirty:
                lines.append(Text('Uncommitted changes will be permanently lost:', TITLE_MD))
                lines.extend(f"{branch(item)} · {item['path']}" for item in dirty)
            if delete_sessions:
                lines.append(Text('These sessions and their history will be permanently deleted:', TITLE_MD))
                lines.extend(map(conversation, moving))
        else:
            self.heading = f"Delete {len(targets)} worktree{'s' if len(targets) != 1 else ''}?"
            if plan.get('changed'):
                lines.append(Text('The selection changed. Review the updated list.', TITLE_MD))
            total = Static(markup=False)
            self.size_lines.append((total, [item['path'] for item in targets], '', ' on disk. Git branches will be kept.'))
            lines.append(total)
            for item in targets:
                label = Static(markup=False)
                self.size_lines.append((label, [item['path']], f'{branch(item)} · ', ''))
                lines.extend([label, item['path']])
            self.refresh_sizes(size)
            if moving:
                primary = plan['primary']
                self.toggle = Checkbox('Delete sessions on those worktrees', id='delete-sessions')
                self.move_label = f"Move {len(moving)} to Primary · {branch(primary)} · {primary['path']}"
                lines.extend([self.toggle, Static(self.move_label, id='session-impact', markup=False)])
                lines.extend(map(conversation, moving))
        if removing:
            lines.append(Text('Active Implement: these sessions cannot move and will be permanently deleted with their history:', TITLE_MD))
        lines.extend(map(conversation, removing))
        if any(c['running'] for c in plan['conversations']):
            lines.append(Text('Running tasks in affected conversations will be stopped.', TITLE_MD))
        super().__init__('worktree', *lines, action_label='Validate')

    def action_toggle_sessions(self):
        if self.toggle is not None:
            self.toggle.toggle()

    def on_checkbox_changed(self, event):
        self.delete_sessions = event.value
        self.query_one('#session-impact', Static).update(
            Text('These sessions and their history will be permanently deleted:', TITLE_MD) if event.value else self.move_label)
        self.action_select_action('cancel')
