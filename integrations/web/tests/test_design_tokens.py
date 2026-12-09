"""Terminal compatibility and palette export; browser tests check resolved contrasts."""

import unittest

from sos_tui import config
from sos_tui.visual_tokens import PALETTE
from sos_web.design_tokens import stylesheet

# Literal baseline, intentionally independent of the token source.
TERMINAL = {
    "BACKGROUND_COLOR": "#181B1B", "TEXT_COLOR": "#E6EDF3", "MUTED_COLOR": "#71808E",
    "INPUT_BACKGROUND_COLOR": "#303A48", "SCROLLBAR_HOVER_COLOR": "#5A6672",
    "SCROLLBAR_HOVER_BACKGROUND_COLOR": "#131616", "CONTENT_BACKGROUND_COLOR": "#242A31",
    "CODE_BACKGROUND_COLOR": "#101215", "QUOTE_BACKGROUND_COLOR": "#111419",
    "INPUT_QUOTE_BACKGROUND_COLOR": "#252d38", "SLOP_COLOR": "#F51D53", "SANE_COLOR": "#05b07d",
    "TITLE_MD": "#E9C46A", "BOLD_MD": "#F4A38A", "MISC_MD": "#81D8D0",
    "DEPTH_MD": "#277be3", "ALGAE_MD": "#8AD4A1",
}


class DesignTokensTest(unittest.TestCase):
    def test_public_terminal_constants_match_literal_baseline(self):
        for name, value in TERMINAL.items():
            self.assertEqual(getattr(config, name), value, name)
        self.assertEqual(config.MODE_COLORS, {"sane": "#05b07d", "slop": "#F51D53"})

    def test_textual_css_variables_match_literal_baseline(self):
        from sos_tui.app import SosApp
        expected = {
            "background": "#181B1B", "foreground": "#E6EDF3", "muted": "#71808E",
            "input-background": "#303A48", "content-background": "#242A31",
            "code-background": "#101215", "quote-background": "#111419",
            "scrollbar-hover": "#5A6672", "scrollbar-hover-background": "#131616",
            "button-focus-text-style": "bold", "sane": "#05b07d", "slop": "#F51D53",
            "title-md": "#E9C46A", "bold-md": "#F4A38A", "misc-md": "#81D8D0",
            "depth-md": "#277be3", "algae-md": "#8AD4A1",
        }
        actual = SosApp().get_css_variables()
        self.assertEqual({name: actual[name] for name in expected}, expected)

    def test_css_adapter_exports_only_the_shared_palette(self):
        css = stylesheet()
        declarations = dict(line.strip().rstrip(";").split(": ", 1)
                            for line in css.splitlines() if line.strip().startswith("--"))
        self.assertEqual(declarations, {f"--palette-{name}": value for name, value in PALETTE.items()})
        self.assertEqual(declarations["--palette-mode-sane"], config.SANE_COLOR)
        self.assertEqual(declarations["--palette-mode-slop"], config.SLOP_COLOR)
