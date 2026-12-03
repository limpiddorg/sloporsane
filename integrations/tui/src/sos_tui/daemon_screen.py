"""Choose a daemon without closing the current connection first."""

from textual.app import ComposeResult
from textual.containers import Vertical
from textual.widgets import Input, OptionList, Rule, Static
from textual.widgets.option_list import Option

from .dialog_screen import DialogScreen, dialog_row


class DaemonScreen(DialogScreen):
    BINDINGS = [("escape", "close", "Back / Close")]
    DEFAULT_CSS = """
    DaemonScreen .popup-dialog { overflow: hidden auto; }
    #daemon-picker { margin: 1 0; }
    #daemon-modes, #daemon-form { height: auto; }
    #daemon-form { display: none; margin: 1 0; }
    DaemonScreen Input, DaemonScreen Input:focus { height: 1; min-height: 1;
        border: none; padding: 0 1; background: $input-background;
        overflow-x: hidden; scrollbar-size-horizontal: 0; }
    #daemon-token-label { margin-top: 1; }
    """

    PICKER_HELP = "↑/↓ Select · Enter Confirm · Esc Close"
    FORM_HELP = "Tab Next field · Enter Connect · Esc Back"

    def __init__(self, remote: bool, endpoint: str, connected: bool) -> None:
        super().__init__()
        self.remote, self.endpoint, self.connected = remote, endpoint, connected
        self.editing_remote = False
        self.connecting = False

    def compose(self) -> ComposeResult:
        status = "Current" if self.connected else "Last used"
        modes = [Option(dialog_row("Local", "" if self.remote else status), id="daemon-local"),
                 Option(dialog_row("Remote", status if self.remote else ""), id="daemon-remote")]
        if not self.connected:
            modes.append(Option(dialog_row("Retry last connection"), id="daemon-retry"))
        with Vertical(classes="popup-dialog"):
            yield Static("Select a daemon", id="daemon-title", classes="popup-heading")
            with Vertical(id="daemon-picker", classes="popup-picker"):
                yield Static("Connection mode", classes="popup-columns")
                yield Rule(line_style="solid", classes="popup-separator")
                yield OptionList(*modes, id="daemon-modes", classes="popup-list")
            with Vertical(id="daemon-form"):
                yield Static("WebSocket URL", classes="popup-section")
                yield Input(self.endpoint, placeholder="wss://sos.example.com/sos", id="daemon-url")
                yield Static("Bearer token", id="daemon-token-label", classes="popup-section")
                yield Input(password=True, placeholder="Leave blank to reuse a saved token", id="daemon-token")
            yield Static("", id="daemon-status", classes="popup-status", markup=False)
            yield Static(self.PICKER_HELP, id="daemon-help", classes="popup-status")

    def on_mount(self) -> None:
        modes = self.query_one(OptionList)
        modes.highlighted = int(self.remote)
        modes.focus()

    def show_form(self, visible: bool) -> None:
        self.editing_remote = visible
        self.query_one("#daemon-picker").display = not visible
        self.query_one("#daemon-form").display = visible
        self.query_one("#daemon-title", Static).update("Remote daemon" if visible else "Select a daemon")
        self.query_one("#daemon-status", Static).update("")
        self.query_one("#daemon-help", Static).update(self.FORM_HELP if visible else self.PICKER_HELP)
        if visible:
            self.query_one("#daemon-url", Input).focus()
        else:
            self.query_one("#daemon-token", Input).value = ""
            self.query_one(OptionList).focus()

    def on_option_list_option_selected(self, event: OptionList.OptionSelected) -> None:
        event.stop()
        if self.connecting or self.editing_remote:
            return
        if event.option_id == "daemon-remote":
            self.show_form(True)
        elif event.option_id in ("daemon-local", "daemon-retry"):
            self.connect(event.option_id)

    def on_input_submitted(self, event: Input.Submitted) -> None:
        event.stop()
        if self.editing_remote and not self.connecting:
            self.connect("daemon-remote")

    def connect(self, choice: str) -> None:
        endpoint = self.query_one("#daemon-url", Input).value.strip()
        token_input = self.query_one("#daemon-token", Input)
        token = token_input.value.strip()
        token_input.value = ""
        self.set_connecting(True)
        self.query_one("#daemon-status", Static).update("Connecting…")
        self.app.switch_daemon(self, choice, endpoint, token)

    def set_connecting(self, connecting: bool) -> None:
        self.connecting = connecting
        self.query_one(OptionList).disabled = connecting
        for field in self.query(Input):
            field.disabled = connecting
        self.query_one("#daemon-help", Static).display = not connecting

    def failed(self, error: str) -> None:
        self.set_connecting(False)
        self.query_one("#daemon-status", Static).update(error)
        if self.editing_remote:
            self.query_one("#daemon-url", Input).focus()
        else:
            self.query_one(OptionList).focus()

    def action_close(self) -> None:
        if self.connecting:
            return
        if self.editing_remote:
            self.show_form(False)
        else:
            self.dismiss()
