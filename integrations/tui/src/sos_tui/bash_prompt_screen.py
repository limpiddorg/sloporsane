"""One-shot input for a Bash command, separate from the conversation."""

from rich.text import Text
from textual.app import ComposeResult
from textual.binding import Binding
from textual.containers import VerticalScroll
from textual.widgets import Input, Static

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
    BINDINGS = [Binding("escape", "dismiss_prompt", "Cancel"), Binding("enter", "submit_prompt", "Run")]
    DEFAULT_CSS = """
    BashPromptScreen CommandPreview {
        height: auto; max-height: 5; border-left: solid $muted;
        border-right: solid $muted; padding: 0 1; background: $content-background;
        scrollbar-size: 1 1;
    }
    BashPromptScreen CommandPreview:focus { border-left: solid $title-md; border-right: solid $title-md; }
    BashPromptScreen .bash-prompt-label { height: 1; margin-top: 1; }
    """

    def __init__(self, event: dict) -> None:
        super().__init__()
        self.question_id = event["questionId"]
        self.session_id = event["sessionId"]
        self.command = event["command"]
        self.workdir = event["workdir"]
        self.fields: dict[str, bool] = event["fields"]

    def compose(self) -> ComposeResult:
        with VerticalScroll(classes="popup-dialog"):
            yield Static("Bash prompt", classes="popup-heading")
            with CommandPreview():
                yield Static(preview_text(self.command))
            yield Static(preview_text(f"Working directory: {self.workdir}"), classes="popup-status")
            if any(self.fields.values()):
                yield Static("Only enter secrets if you trust this command and its destination. Output will be withheld.",
                             classes="popup-status")
            for name, hidden in self.fields.items():
                yield Static(f"{name} (hidden)" if hidden else name, markup=False, classes="bash-prompt-label")
                yield PromptInput(password=hidden, max_length=4096, select_on_focus=False)
            yield Static("Tab Focus (including command) · ↑/↓ Scroll command · Enter Run · Esc Cancel",
                         classes="popup-status")
            yield Static("", markup=False, classes="popup-status", id="bash-prompt-error")

    def on_mount(self) -> None:
        self.query_one(PromptInput).focus()

    def dismiss(self, result=None):
        for field in self.query(PromptInput):
            field.value = ""
        return super().dismiss(result)

    def on_input_submitted(self, event: Input.Submitted) -> None:
        event.stop()
        self.action_submit_prompt()

    def action_submit_prompt(self) -> None:
        fields = list(self.query(PromptInput))
        values = {name: field.value for name, field in zip(self.fields, fields, strict=True)}
        for (name, value), field in zip(values.items(), fields, strict=True):
            if "\0" in value or len(value.encode("utf-8")) > 4096:
                self.query_one("#bash-prompt-error", Static).update(f"{name} exceeds input limits (4 KiB, no null bytes).")
                field.focus()
                return
        self.dismiss(values)

    def action_dismiss_prompt(self) -> None:
        self.dismiss(None)
