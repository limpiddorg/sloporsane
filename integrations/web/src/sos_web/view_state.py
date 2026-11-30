"""In-memory view data, independent of the terminal sidebar."""

from dataclasses import dataclass, field


@dataclass
class SessionView:
    # These fields seed/retain the comparison TUI's drafts. Native input stays in the browser.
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
    version_index: int | None = None
    diff_positions: dict[tuple, tuple[str, int, int]] = field(default_factory=dict)
