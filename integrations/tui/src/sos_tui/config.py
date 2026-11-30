"""Compatible public palette for the TUI; values live in visual_tokens."""

from .visual_tokens import PALETTE as _PALETTE

BACKGROUND_COLOR = _PALETTE["background"]
TEXT_COLOR = _PALETTE["text"]
MUTED_COLOR = _PALETTE["muted"]
INPUT_BACKGROUND_COLOR = _PALETTE["input"]
SCROLLBAR_HOVER_COLOR = _PALETTE["scrollbar-hover"]
SCROLLBAR_HOVER_BACKGROUND_COLOR = _PALETTE["scrollbar-hover-background"]
CONTENT_BACKGROUND_COLOR = _PALETTE["content"]
CODE_BACKGROUND_COLOR = _PALETTE["code"]
QUOTE_BACKGROUND_COLOR = _PALETTE["quote"]
INPUT_QUOTE_BACKGROUND_COLOR = _PALETTE["input-quote"]
SLOP_COLOR = _PALETTE["mode-slop"]
SANE_COLOR = _PALETTE["mode-sane"]

TITLE_MD = _PALETTE["title"]
BOLD_MD = _PALETTE["bold"]
MISC_MD = _PALETTE["misc"]
DEPTH_MD = _PALETTE["depth"]
ALGAE_MD = _PALETTE["algae"]

MODE_COLORS = {"sane": SANE_COLOR, "slop": SLOP_COLOR}
