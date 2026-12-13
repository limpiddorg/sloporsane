"""Session picker with keyboard navigation and a read-only prompt preview."""

from datetime import datetime
from typing import Any

from rich.align import Align
from rich.table import Table
from rich.text import Text
from textual.app import ComposeResult
from textual.containers import Vertical, VerticalScroll
from textual.message import Message
from textual.widgets import OptionList, Rule, Static
from textual.widgets.option_list import Option
from .dialog_screen import DialogScreen


class ResumeScreen(DialogScreen):
    DEFAULT_CSS = """
    ResumeScreen #resume-dialog { height: 80%; }
    ResumeScreen #resume-picker { height: 1fr; margin: 1 0; }
    ResumeScreen #resume-sessions { height: 1fr; overflow-y: scroll; }
    ResumeScreen #resume-sessions > .option-list--option-disabled,
    ResumeScreen #resume-sessions > .option-list--separator { color: $misc-md; }
    ResumeScreen #resume-preview-scroll { height: 4; max-height: 25%; min-height: 1; margin: 1 0;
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

    def __init__(self, current_id: str | None = None) -> None:
        super().__init__()
        self.current_id = current_id
        self.activity: dict[str, dict[str, Any]] = {}
        self.timestamps: dict[str, str] = {}
        self.selected_id: str | None = None
        self.attaching = False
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
            yield Static("Loading sessions…", id="resume-status", classes="popup-status", markup=False)

    @staticmethod
    def session_row(title: str, status: str, timestamp: str) -> Table:
        row = Table.grid(expand=True, padding=(0, 1))
        row.add_column(ratio=1, no_wrap=True, overflow="ellipsis")
        row.add_column(width=15, no_wrap=True)
        row.add_column(width=17, justify="right", no_wrap=True)
        row.add_row(Text(title), Text(status), Text(timestamp))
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
                status = "Idle"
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
            options.focus()
            if self.selected_id:
                self.request_preview(self.selected_id)
        self.set_status("↑/↓ Select · Enter Resume · Esc Close" if sessions else "No saved sessions · Esc Close")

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

    def on_option_list_option_selected(self, event: OptionList.OptionSelected) -> None:
        event.stop()
        if self.attaching or event.option.disabled or event.option.id is None:
            return
        self.attaching = True
        self.query_one(OptionList).disabled = True
        self.set_status("Resuming session…")
        self.post_message(self.ResumeRequested(event.option.id))

    def attach_failed(self, error: str) -> None:
        self.attaching = False
        self.set_status(error)
        self.query_one(OptionList).disabled = False
        self.query_one(OptionList).focus()
