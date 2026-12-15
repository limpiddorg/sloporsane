"""Explicit confirmation for destructive actions."""
from textual.binding import Binding
from textual import events, on
from textual.containers import Horizontal, Vertical
from textual.widgets import Button, Static
from .dialog_screen import DialogScreen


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

    def __init__(self, kind, *lines):
        super().__init__()
        self.kind = kind
        self.lines = lines
        self.selected_action = "cancel"

    def compose(self):
        with Vertical(classes="popup-dialog"):
            yield Static(f"Delete {self.kind}", classes="popup-heading")
            for line in self.lines:
                yield Static(line, markup=False)
            with Horizontal(id=f"{self.kind}-delete-actions"):
                yield Button("Cancel", id=f"{self.kind}-delete-cancel", classes="selected-action")
                yield Button("Validate" if self.kind == "worktree" else "Delete", id=f"{self.kind}-delete-validate")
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
    def __init__(self, entry):
        super().__init__("worktree", "Branch: " + entry.get("branch", "detached").removeprefix("refs/heads/"), entry["path"])
