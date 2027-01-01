"""Session picker with keyboard navigation and a read-only prompt preview."""

from datetime import datetime
from typing import Any

from rich.align import Align
from rich.table import Table
from rich.text import Text
from textual.app import ComposeResult
from textual.binding import Binding
from textual.containers import Horizontal, Vertical, VerticalScroll
from textual.message import Message
from textual.widgets import Button, Input, OptionList, Rule, Static
from textual.widgets.option_list import Option
from .config import MISC_MD
from .dialog_screen import DialogScreen
from .worktree_delete_screen import DeleteScreen


class RenameSessionScreen(DialogScreen):
    BINDINGS = [Binding("escape", "back", show=False, priority=True)]

    def __init__(self, title: str) -> None:
        super().__init__()
        self.initial_title = title

    def compose(self) -> ComposeResult:
        with Vertical(classes="popup-dialog"):
            yield Static("Rename session", classes="popup-heading")
            yield Input(value=self.initial_title, placeholder="Session title", select_on_focus=True)
            yield Static("Enter Save · Esc Cancel", classes="popup-status")

    def on_input_submitted(self, event: Input.Submitted) -> None:
        event.stop()
        if title := event.value.strip():
            self.dismiss(title)
        else:
            self.query_one(".popup-status", Static).update("Enter a session title · Esc Cancel")

    def action_back(self) -> None:
        self.dismiss()


class ResumeScreen(DialogScreen):
    ACTIONS = ("load", "rename", "delete")
    BINDINGS = [Binding("left", "move_action(-1)", priority=True, show=False),
                Binding("right", "move_action(1)", priority=True, show=False)]
    DEFAULT_CSS = """
    ResumeScreen #resume-actions { height: 1; }
    ResumeScreen Button { margin-right: 1; }
    ResumeScreen Button.selected-action { background: $depth-md !important; color: $foreground !important; }
    ResumeScreen #resume-dialog { height: 90%; }
    ResumeScreen #resume-picker { height: 1fr; margin: 1 0; }
    ResumeScreen #resume-sessions { height: 1fr; overflow-y: scroll; }
    ResumeScreen #resume-sessions > .option-list--option-disabled,
    ResumeScreen #resume-sessions > .option-list--separator { color: $misc-md; }
    ResumeScreen #resume-preview-scroll { height: 4; max-height: 25%; min-height: 1; margin-bottom: 1;
        scrollbar-size: 1 1; scrollbar-color: $muted; scrollbar-background: $background; }
    ResumeScreen #resume-preview { height: auto; color: $foreground; }
    """

    class PreviewRequested(Message):
        def __init__(self, session_id: str) -> None:
            super().__init__()
            self.session_id = session_id

    class ResumeRequested(Message):
        def __init__(self, session_id: str) -> None:
            super().__init__()
            self.session_id = session_id

    class RenameRequested(Message):
        def __init__(self, session_id: str, title: str) -> None:
            super().__init__()
            self.session_id = session_id
            self.title = title

    class DeleteRequested(Message):
        def __init__(self, session_id: str) -> None:
            super().__init__()
            self.session_id = session_id

    def __init__(self, current_id: str | None = None) -> None:
        super().__init__()
        self.current_id = current_id
        self.activity: dict[str, dict[str, Any]] = {}
        self.timestamps: dict[str, str] = {}
        self.selected_id: str | None = None
        self.attaching = False
        self.selected_action = "load"
        self.titles: dict[str, str] = {}

    def compose(self) -> ComposeResult:
        with Vertical(id="resume-dialog", classes="popup-dialog"):
            yield Static("Resume Session", id="resume-heading", classes="popup-heading")
            with Vertical(id="resume-picker", classes="popup-picker"):
                yield Static(self.session_row("Title", "Status", "Last activity"), id="resume-columns", classes="popup-columns")
                yield Rule(line_style="solid", classes="popup-separator")
                yield OptionList(id="resume-sessions", classes="popup-list")
            yield Static("Last user request", id="resume-preview-heading", classes="popup-section")
            with VerticalScroll(id="resume-preview-scroll"):
                yield Static("", id="resume-preview", markup=False)
            with Horizontal(id="resume-actions"):
                for action in self.ACTIONS:
                    yield Button(action.capitalize(), id=f"resume-{action}", disabled=True)
            yield Static("Loading sessions…", id="resume-status", classes="popup-status", markup=False)

    @staticmethod
    def session_row(title: str, status: str, timestamp: str) -> Table:
        row = Table.grid(expand=True, padding=(0, 1))
        row.add_column(ratio=1, no_wrap=True, overflow="ellipsis")
        row.add_column(width=15, no_wrap=True)
        row.add_column(width=17, justify="right", no_wrap=True)
        row.add_row(Text(title), Text(status, style=MISC_MD if status == "Working" else ""), Text(timestamp))
        return row

    def row(self, session_id: str) -> Table:
        activity = self.activity.get(session_id, {})
        status = {"permission": "Approval needed", "question": "Reply needed",
                  "bash_prompt": "Input needed"}.get(activity.get("waitingFor"))
        if not status:
            if activity.get("working"):
                status = "Working"
            elif session_id == self.current_id:
                status = "Current"
            elif owner := activity.get("openedBy"):
                status = {"web": "Open in web", "tui": "Open in TUI"}.get(owner, "Open elsewhere")
            else:
                status = ""
        return self.session_row(self.titles[session_id], status, self.timestamps[session_id])

    def update_sessions(self, sessions: list[dict[str, Any]] | None, activity: dict[str, dict[str, Any]]) -> None:
        if sessions is not None:
            self.set_sessions(sessions, activity, preserve=True)
            return
        previous, self.activity = self.activity, activity
        options = self.query_one(OptionList)
        for session_id in previous.keys() | activity.keys():
            if session_id in self.titles and previous.get(session_id) != activity.get(session_id):
                options.replace_option_prompt(session_id, self.row(session_id))

    def set_sessions(self, sessions: list[dict[str, Any]], activity: dict[str, dict[str, Any]] | None = None,
                     *, preserve: bool = False) -> None:
        options = self.query_one(OptionList)
        selected = self.selected_id if preserve else None
        self.activity = activity or {}
        self.attaching = options.disabled = False
        self.titles.clear()
        self.timestamps.clear()
        sessions = [item for item in sessions if not (item.get("dive") or item.get("voyage"))]
        recent = sorted((item for item in sessions if item.get("terminalLastOpenedAt", 0)),
                        key=lambda item: item["terminalLastOpenedAt"], reverse=True)
        others = sorted((item for item in sessions if not item.get("terminalLastOpenedAt", 0)),
                        key=lambda item: item["updatedAt"], reverse=True)
        with options.prevent(OptionList.OptionHighlighted):
            options.clear_options()
            if recent:
                options.add_option(Option(Align.center(Text("Invoked from this terminal session", style="bold")), disabled=True))
            self.add_sessions(options, recent)
            if recent and others:
                options.add_option(None)
            self.add_sessions(options, others)
            self.selected_id = selected if selected in self.titles else next(iter(self.titles), None)
            options.highlighted = options.get_option_index(self.selected_id) if self.selected_id else None
        if not selected or selected != self.selected_id:
            self.query_one("#resume-preview", Static).update("")
            self.action_select_action("load")
            if self.selected_id:
                self.request_preview(self.selected_id)
        self.set_status("↑/↓ Session · ←/→ Action · Enter Confirm · Esc Close" if sessions else "No saved sessions · Esc Close")

    def add_sessions(self, options: OptionList, sessions: list[dict[str, Any]]) -> None:
        for session in sessions:
            timestamp = datetime.fromtimestamp(session["updatedAt"] / 1000).strftime("%H:%M  %d/%m/%Y")
            self.titles[session["id"]] = " ".join(session["title"].split()) or "Untitled session"
            self.timestamps[session["id"]] = timestamp
            options.add_option(Option(self.row(session["id"]), id=session["id"]))

    def set_status(self, text: str) -> None:
        self.query_one("#resume-status", Static).update(text)

    def set_preview(self, session_id: str, text: str) -> None:
        if session_id != self.selected_id:
            return
        self.query_one("#resume-preview", Static).update(text or "No user request yet")
        self.query_one("#resume-preview-scroll", VerticalScroll).scroll_home(animate=False)

    def on_option_list_option_highlighted(self, event: OptionList.OptionHighlighted) -> None:
        event.stop()
        if event.option.disabled or event.option.id is None:
            return
        if event.option_index == 1 and event.option_list.get_option_at_index(0).disabled:
            event.option_list.scroll_home(animate=False, immediate=True)
        if self.selected_id != event.option.id:
            self.request_preview(event.option.id)

    def request_preview(self, session_id: str) -> None:
        self.selected_id = session_id
        self.query_one("#resume-preview", Static).update("Loading…")
        self.post_message(self.PreviewRequested(self.selected_id))

    def action_move_action(self, direction: int) -> None:
        index = self.ACTIONS.index(self.selected_action) + direction
        if 0 <= index < len(self.ACTIONS):
            self.action_select_action(self.ACTIONS[index])

    def action_select_action(self, action: str) -> None:
        self.selected_action = action
        if not self.attaching:
            self.query_one(OptionList).focus()
        for button in self.query(Button):
            button.set_class(button.id == f"resume-{action}", "selected-action")
            button.disabled = self.attaching or not self.titles

    def on_button_pressed(self, event: Button.Pressed) -> None:
        event.stop()
        self.action_select_action(event.button.id.removeprefix("resume-"))
        self.choose(self.selected_id)

    def on_option_list_option_selected(self, event: OptionList.OptionSelected) -> None:
        event.stop()
        self.choose(event.option.id)

    def choose(self, session_id: str | None) -> None:
        if self.attaching or not session_id or session_id not in self.titles:
            return
        if self.selected_action == "rename":
            def rename(title: str | None) -> None:
                if title and title != self.titles.get(session_id):
                    self.submit(self.RenameRequested(session_id, title), "Renaming session…")
            self.app.push_screen(RenameSessionScreen(self.titles[session_id]), rename)
        elif self.selected_action == "delete":
            dialog = DeleteScreen("session", self.titles[session_id],
                                  "This permanently deletes the session and its implementation history. Project files are kept.")
            self.app.push_screen(dialog, lambda confirmed: self.submit(self.DeleteRequested(session_id), "Deleting session…") if confirmed else None)
        else:
            self.submit(self.ResumeRequested(session_id), "Resuming session…")

    def submit(self, message: Message, status: str) -> None:
        self.attaching = True
        self.action_select_action("load")
        self.query_one(OptionList).disabled = True
        self.set_status(status)
        self.post_message(message)

    def renamed(self, session_id: str, title: str) -> None:
        if session_id in self.titles:
            self.titles[session_id] = title
            self.query_one(OptionList).replace_option_prompt(session_id, self.row(session_id))
        self.finish_request("Session renamed · ↑/↓ Session · ←/→ Action · Enter Confirm · Esc Close")

    def finish_request(self, status: str) -> None:
        self.attaching = False
        self.query_one(OptionList).disabled = False
        self.action_select_action("load")
        self.set_status(status)
