"""Exact terminal compatibility and the browser's supported contrast pairings."""

import unittest

from sos_tui import config
from sos_tui.visual_tokens import WEB_TOKENS
from sos_web.design_tokens import css_variables, stylesheet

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


def contrast(first, second):
    def luminance(color):
        rgb = [int(color[index:index + 2], 16) / 255 for index in (1, 3, 5)]
        linear = [c / 12.92 if c <= .04045 else ((c + .055) / 1.055) ** 2.4 for c in rgb]
        return sum(c * weight for c, weight in zip(linear, (.2126, .7152, .0722)))
    dark, light = sorted((luminance(first), luminance(second)))
    return (light + .05) / (dark + .05)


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

    def test_css_adapter_has_all_roles_and_preserves_identity(self):
        css = stylesheet()
        self.assertEqual(len(css_variables()), len(WEB_TOKENS))
        for name, value in css_variables().items():
            self.assertIn(f"  {name}: {value};", css)
        self.assertEqual(css_variables()["--sos-mode-sane"], config.SANE_COLOR)
        self.assertEqual(css_variables()["--sos-mode-slop"], config.SLOP_COLOR)
        self.assertNotEqual(WEB_TOKENS["text-secondary"], config.MUTED_COLOR)
        self.assertEqual(WEB_TOKENS["sessions-heading-text"], config.BACKGROUND_COLOR)

    def test_supported_text_and_control_pairings_are_accessible(self):
        pairs = []
        surfaces = ("surface", "surface-content", "surface-input", "surface-hover", "surface-code")
        for foreground in ("text", "text-secondary"):
            pairs.extend((foreground, background, 4.5) for background in surfaces)
        for foreground in ("link", "status-info", "status-success", "status-attention", "status-error"):
            pairs.extend((foreground, background, 4.5) for background in ("surface", "surface-content", "surface-input"))
        pairs.extend(("mode-sane-text", background, 4.5) for background in ("surface", "surface-hover"))
        pairs.extend((foreground, "surface-selected", 4.5) for foreground in ("status-info", "status-attention"))
        pairs.extend(("text", background, 4.5) for background in ("action", "surface-selected"))
        pairs.extend(("text-on-accent", background, 4.5) for background in ("mode-sane", "mode-slop"))
        pairs.extend((foreground, background, 3) for foreground in ("focus", "border-control")
                     for background in (*surfaces, "surface-selected", "action"))
        pairs.extend((("sessions-heading-text", "sessions-heading", 4.5),
                      ("diff-added-text", "diff-added-surface", 4.5),
                      ("diff-removed-text", "diff-removed-surface", 4.5)))
        for foreground, background, minimum in pairs:
            with self.subTest(foreground=foreground, background=background):
                self.assertGreaterEqual(contrast(WEB_TOKENS[foreground], WEB_TOKENS[background]), minimum)
