"""Choose a daemon without closing the current connection first."""

from textual.app import ComposeResult
from textual.binding import Binding
from textual.containers import Horizontal, Vertical
from textual.widgets import Button, Input, OptionList, Rule, Static
from textual.widgets.option_list import Option

from .daemon_targets import DaemonTargets
from .dialog_screen import DialogScreen, dialog_row


class DaemonScreen(DialogScreen):
    BINDINGS = [("escape", "close", "Back / Close"),
                Binding("left", "select_action('save')", show=False, priority=True),
                Binding("right", "select_action('delete')", show=False, priority=True),
                Binding("enter", "confirm", show=False, priority=True)]
    DEFAULT_CSS = """
    DaemonScreen .popup-dialog { overflow: hidden auto; }
    #daemon-picker { margin: 1 0; }
    #daemon-modes, #daemon-form { height: auto; }
    #daemon-modes { max-height: 12; }
    #daemon-form { display: none; margin: 1 0; }
    DaemonScreen Input, DaemonScreen Input:focus { height: 1; min-height: 1;
        border: none; padding: 0 1; background: $input-background;
        overflow-x: hidden; scrollbar-size-horizontal: 0; }
    #daemon-url-label, #daemon-token-label { margin-top: 1; }
    #daemon-actions { height: 1; margin-bottom: 1; }
    #daemon-actions Button { margin-right: 1; }
    #daemon-actions Button.selected-action { background: $depth-md !important; color: $foreground !important; }
    """

    PICKER_HELP = "↑/↓ Connection · ←/→ Action · Enter Confirm · Esc Close"
    FORM_HELP = "Tab Next field · Enter Connect · Esc Back"

    def __init__(self, targets: DaemonTargets, connected: bool) -> None:
        super().__init__()
        self.targets, self.connected = targets, connected
        self.editing_remote = False
        self.connecting = False
        self.selected_action = "save"

    def compose(self) -> ComposeResult:
        with Vertical(classes="popup-dialog"):
            yield Static("Select a daemon", id="daemon-title", classes="popup-heading")
            with Vertical(id="daemon-picker", classes="popup-picker"):
                yield Static("Connections", classes="popup-columns")
                yield Rule(line_style="solid", classes="popup-separator")
                yield OptionList(id="daemon-modes", classes="popup-list")
            with Horizontal(id="daemon-actions"):
                yield Button("Save", id="daemon-save")
                yield Button("Delete", id="daemon-delete", disabled=True)
            with Vertical(id="daemon-form"):
                yield Static("Connection name", classes="popup-section")
                yield Input(placeholder="Connection name", id="daemon-name", max_length=80)
                yield Static("WebSocket URL", id="daemon-url-label", classes="popup-section")
                yield Input(placeholder="wss://sos.example.com/sos", id="daemon-url")
                yield Static("Bearer token", id="daemon-token-label", classes="popup-section")
                yield Input(password=True, placeholder="Leave blank to reuse a saved token", id="daemon-token")
            yield Static("", id="daemon-status", classes="popup-status", markup=False)
            yield Static(self.PICKER_HELP, id="daemon-help", classes="popup-status")

    def on_mount(self) -> None:
        self.refresh_picker()

    def refresh_picker(self) -> None:
        modes = self.query_one(OptionList)
        status = "Current" if self.connected else "Last used"
        selected = self.targets.endpoint if self.targets.remote else "daemon-local"
        options = [Option(dialog_row("Local", status if selected == "daemon-local" else ""), id="daemon-local")]
        options.extend(Option(dialog_row(name, status if url == selected else ""), id=url)
                       for url, name in self.targets.profiles.items())
        options.append(Option(dialog_row("Add remote daemon connection"), id="daemon-add"))
        modes.clear_options().add_options(options)
        modes.highlighted = modes.get_option_index(selected)
        modes.focus()
        self.action_select_action("save")

    def show_form(self, visible: bool) -> None:
        self.editing_remote = visible
        self.query_one("#daemon-picker").display = not visible
        self.query_one("#daemon-actions").display = not visible
        self.query_one("#daemon-form").display = visible
        self.query_one("#daemon-title", Static).update("Add remote daemon connection" if visible else "Select a daemon")
        self.query_one("#daemon-status", Static).update("")
        self.query_one("#daemon-help", Static).update(self.FORM_HELP if visible else self.PICKER_HELP)
        if visible:
            self.query_one("#daemon-name", Input).focus()
        else:
            for field in self.query(Input):
                field.value = ""
            self.query_one(OptionList).focus()

    def check_action(self, action, parameters):
        if action in ("select_action", "confirm"):
            return not self.editing_remote and not self.connecting
        return super().check_action(action, parameters)

    def selected(self) -> str | None:
        modes = self.query_one(OptionList)
        return modes.get_option_at_index(modes.highlighted).id if modes.highlighted is not None else None

    def action_select_action(self, action: str) -> None:
        self.selected_action = action
        self.update_actions()

    def update_actions(self) -> None:
        deletable = self.selected() in self.targets.profiles
        if not deletable:
            self.selected_action = "save"
        for action in ("save", "delete"):
            button = self.query_one(f"#daemon-{action}", Button)
            button.set_class(self.selected_action == action, "selected-action")
            button.disabled = self.connecting or (action == "delete" and not deletable)

    def on_option_list_option_highlighted(self, event: OptionList.OptionHighlighted) -> None:
        self.update_actions()

    def on_option_list_option_selected(self, event: OptionList.OptionSelected) -> None:
        event.stop()
        self.action_confirm()

    def on_button_pressed(self, event: Button.Pressed) -> None:
        event.stop()
        self.action_select_action("delete" if event.button.id == "daemon-delete" else "save")
        self.action_confirm()

    def action_confirm(self) -> None:
        if self.connecting or self.editing_remote:
            return
        selected = self.selected()
        if selected is None:
            return
        if self.selected_action == "delete" and selected in self.targets.profiles:
            self.app.delete_daemon(self, selected)
        elif selected == "daemon-add":
            self.show_form(True)
        else:
            self.connect("" if selected == "daemon-local" else selected)

    def on_input_submitted(self, event: Input.Submitted) -> None:
        event.stop()
        if self.editing_remote and not self.connecting:
            self.connect(self.query_one("#daemon-url", Input).value.strip(),
                         self.query_one("#daemon-name", Input).value)

    def connect(self, endpoint: str, name: str | None = None, *, forget: str = "") -> None:
        token_input = self.query_one("#daemon-token", Input)
        token = token_input.value.strip()
        token_input.value = ""
        self.set_connecting(True)
        self.query_one("#daemon-status", Static).update("Connecting…")
        self.app.switch_daemon(self, endpoint, token, name, forget=forget)

    def set_connecting(self, connecting: bool) -> None:
        self.connecting = connecting
        self.query_one(OptionList).disabled = connecting
        for field in self.query(Input):
            field.disabled = connecting
        self.query_one("#daemon-help", Static).display = not connecting
        self.update_actions()

    def deleted(self) -> None:
        self.set_connecting(False)
        self.refresh_picker()
        self.query_one("#daemon-status", Static).update("Daemon connection deleted")

    def failed(self, error: str) -> None:
        self.set_connecting(False)
        self.query_one("#daemon-status", Static).update(error)
        if self.editing_remote:
            self.query_one("#daemon-name", Input).focus()
        else:
            self.query_one(OptionList).focus()

    def action_close(self) -> None:
        if self.connecting:
            return
        if self.editing_remote:
            self.show_form(False)
        else:
            self.dismiss()
