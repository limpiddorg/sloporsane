"""One-shot input for a Bash command, separate from the conversation."""

from rich.text import Text
from textual.app import ComposeResult
from textual.binding import Binding
from textual.containers import VerticalScroll
from textual.widgets import Input, Static

from .config import SLOP_COLOR
from .dialog_screen import DialogScreen


class CommandPreview(VerticalScroll, can_focus=True):
    pass


class PromptInput(Input):
    def action_copy(self) -> None:
        if not self.password:
            super().action_copy()

    def action_cut(self) -> None:
        if not self.password:
            super().action_cut()


def preview_text(value: str) -> Text:
    # Show control characters explicitly so they cannot conceal command text.
    return Text("".join(c if c == "\n" or c.isprintable() else ascii(c)[1:-1] for c in value))


class BashPromptScreen(DialogScreen):
    BINDINGS = [Binding("escape", "dismiss_prompt", "Cancel")]
    DEFAULT_CSS = """
    BashPromptScreen CommandPreview {
        height: auto; max-height: 5; border-left: solid $muted;
        border-right: solid $muted; padding: 0 1; background: $content-background;
        scrollbar-size: 1 1;
    }
    BashPromptScreen CommandPreview:focus { border-left: solid $title-md; border-right: solid $title-md; }
    BashPromptScreen .bash-prompt-label { height: 1; margin-top: 1; }
    BashPromptScreen PromptInput, BashPromptScreen PromptInput:focus {
        height: 1; min-height: 1; border: none; padding: 0; margin: 0 0 1 0;
    }
    BashPromptScreen .bash-prompt-secret { color: $slop; }
    """

    def __init__(self, event: dict) -> None:
        super().__init__()
        self.question_id = event["questionId"]
        self.session_id = event["sessionId"]
        self.command = event["command"]
        self.workdir = event["workdir"]
        self.fields: dict[str, bool] = event["fields"]
        self.pending_fields = iter(self.fields.items())
        self.current = next(self.pending_fields)
        self.values: dict[str, str] = {}

    def compose(self) -> ComposeResult:
        with VerticalScroll(classes="popup-dialog"):
            yield Static("Bash prompt", classes="popup-heading")
            with CommandPreview():
                yield Static(preview_text(self.command))
            yield Static(preview_text(self.workdir), classes="popup-status")
            yield Static("", classes="bash-prompt-label", id="bash-prompt-label")
            yield PromptInput(max_length=4096, select_on_focus=False)
            yield Static("", markup=False, classes="popup-status", id="bash-prompt-error")
            yield Static("The model won’t see this value in the command, but it can see it if the command prints it.",
                         classes="popup-status bash-prompt-secret", id="bash-prompt-warning")
            yield Static("Enter Confirm · Esc Cancel", classes="popup-status")

    def on_mount(self) -> None:
        self.show_field()

    def show_field(self) -> None:
        name, hidden = self.current
        field = self.query_one(PromptInput)
        field.value = ""
        field.password = hidden
        label = Text(name)
        if hidden:
            label.append(" (secret)", style=SLOP_COLOR)
        self.query_one("#bash-prompt-label", Static).update(label)
        self.query_one("#bash-prompt-warning").display = hidden
        self.query_one("#bash-prompt-error").display = False
        field.focus()

    def dismiss(self, result=None):
        self.values = {}
        for field in self.query(PromptInput):
            field.value = ""
        return super().dismiss(result)

    def on_input_submitted(self, event: Input.Submitted) -> None:
        event.stop()
        name, _ = self.current
        if "\0" in event.value or len(event.value.encode("utf-8")) > 4096:
            error = self.query_one("#bash-prompt-error", Static)
            error.update(f"{name} exceeds input limits (4 KiB, no null bytes).")
            error.display = True
            return
        self.values[name] = event.value
        following = next(self.pending_fields, None)
        if following is None:
            self.dismiss(self.values)
        else:
            self.current = following
            self.show_field()

    def action_dismiss_prompt(self) -> None:
        self.dismiss(None)
