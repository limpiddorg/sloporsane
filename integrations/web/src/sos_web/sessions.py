"""Lightweight per-session view state and the browser-only session sidebar."""

from dataclasses import dataclass, field
from rich.table import Table
from rich.text import Text
from textual.containers import Vertical
from textual.widgets import Button, OptionList, Static
from textual.widgets.option_list import Option

from sos_tui.config import ALGAE_MD, MISC_MD, TITLE_MD


@dataclass
class SessionView:
    draft: str = ""
    review_draft: str = ""
    tab: str = "discussion"
    selection: tuple[int, int] | None = None
    diff_index: int = 0
    expanded: set[int] = field(default_factory=set)
    plan_visible: bool = False
    conclusion_visible: bool = False
    explanations_visible: bool = True
    chat_open: bool = False


class SessionSidebar(Vertical):
    DEFAULT_CSS = """
    SessionSidebar { width: 28; min-width: 16; max-width: 32%; height: 1fr;
        padding: 0; }
    #sessions-heading { height: 1; padding: 0 1; text-style: bold;
        color: $background; background: $title-md; }
    #sessions-body { height: 1fr; border-right: solid $muted; padding: 1 1 0 1; }
    #preview-new-session { height: 1; min-height: 1; width: 1fr; min-width: 0;
        border: none; background: $input-background; margin-bottom: 1; }
    #preview-new-session:hover, #preview-new-session:focus { background: $depth-md; }
    #preview-sessions { height: 1fr; border: none; padding: 0; background: $background; }
    #preview-sessions > .option-list--option { padding: 0; }
    #preview-sessions > .option-list--option-highlighted { background: $depth-md; }
    #sessions-hint { height: auto; color: $muted; }
    """

    def __init__(self):
        super().__init__(id="preview-sidebar")

    def compose(self):
        yield Static("Sessions", id="sessions-heading")
        with Vertical(id="sessions-body"):
            yield Button("New session", id="preview-new-session", compact=True)
            yield OptionList(id="preview-sessions")
            yield Static("↑/↓ Select · Enter Open\nPreview data only", id="sessions-hint")

    def sync(self, sessions, selected):
        listing = self.query_one(OptionList)
        for index, session in enumerate(sessions.values()):
            active = session.id == selected
            row = Table.grid(expand=True, padding=0)
            row.add_column(no_wrap=True, overflow="ellipsis")
            row.add_row(Text(("▸ " if active else "  ") + session.title, style="bold" if active else ""))
            row.add_row(Text("  " + session.status,
                             style={"Idle": ALGAE_MD, "Running": MISC_MD, "Needs attention": TITLE_MD}[session.status]))
            if index < listing.option_count:
                listing.replace_option_prompt_at_index(index, row)
            else:
                listing.add_option(Option(row, id=session.id))
        if selected in sessions:
            listing.highlighted = list(sessions).index(selected)
