"""Inline quote colors in the composer and loaded user messages."""

import unittest
from unittest.mock import patch

from rich.style import Style
from rich.text import Text
from textual.widgets import Static

from sos_tui.app import SosApp
from sos_tui.config import INPUT_QUOTE_BACKGROUND_COLOR, TITLE_MD
from sos_tui.history_viewport import HistoryViewport
from sos_tui.inline_quotes import highlight_inline_quotes
from sos_tui.message_input import MessageInput
from sos_tui.user_message import UserMessage


def sand_spans(text):
    return [text.plain[span.start:span.end] for span in text.spans if span.style == TITLE_MD]


class InlineQuoteTest(unittest.TestCase):
    def test_matching_delimiters_and_apostrophes_in_words(self):
        text = Text(r'''L'utilisateur dit "say \"hi\"" puis 'c'est prêt' et “oui” ou ‘d’accord’.''')
        highlight_inline_quotes(text)
        self.assertEqual(sand_spans(text), [r'"say \"hi\""', "'c'est prêt'", '“oui”', '‘d’accord’'])

    def test_unclosed_quotes_are_only_colored_in_the_draft(self):
        source = "don't \\" + '"escaped then "draft\nnot quoted'
        text = Text(source)
        highlight_inline_quotes(text)
        self.assertEqual(sand_spans(text), [])
        highlight_inline_quotes(text, unfinished=True)
        self.assertEqual(sand_spans(text), ['"draft'])
        self.assertEqual(text.plain, source)

    def test_an_image_label_cannot_start_a_quote(self):
        label = "[Image • 'file.png]"
        rendered = UserMessage(f"{label} then 'note'", "slop", [{"origin": "'file.png"}]).display_text()
        self.assertCountEqual(sand_spans(rendered), [label, "'note'"])


class InlineQuoteRenderTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, "listen"))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(80, 30)))
        self.app.connected = True

    async def test_typing_colors_before_closing_and_stops_after_closing(self):
        entry = self.app.query_one(MessageInput)
        entry.disabled = False
        entry.focus()
        await self.pilot.press("quotation_mark", "a")
        self.assertEqual(sand_spans(entry.get_line(0)), ['"a'])
        await self.pilot.press("quotation_mark", "space", "b", "space", "apostrophe", "c")
        self.assertEqual(sand_spans(entry.get_line(0)), ['"a"', "'c"])
        self.assertEqual(entry.text, '"a" b \'c')

    async def test_wrapped_blockquote_keeps_its_background_with_sand_text(self):
        entry = self.app.query_one(MessageInput)
        quoted = '"' + 'words ' * 14 + 'end"'
        entry.load_text(f'> {quoted}')
        entry.blur()
        await self.pilot.pause()
        self.assertGreater(entry.wrapped_document.height, 1)
        sand = Style(color=TITLE_MD, bgcolor=INPUT_QUOTE_BACKGROUND_COLOR)
        for row in range(entry.wrapped_document.height):
            self.assertTrue(any(segment.style and segment.style.color == sand.color
                                and segment.style.bgcolor == sand.bgcolor
                                for segment in entry.render_line(row)))

    async def test_loaded_user_message_has_sand_spans_in_both_block_types(self):
        source = 'L’utilisateur dit "oui".\n> Puis \'non\'.'
        await self.app.query_one(HistoryViewport).replace({
            'session': {'id': 'resumed', 'mode': 'sane'},
            'page': {'first': 'user-1', 'last': 'user-1', 'total': 1},
            'messages': [{
                'id': 'user-1', 'role': 'user',
                'content': [{'type': 'text', 'text': source}],
            }],
        })
        message = self.app.query_one(UserMessage)
        rendered = [widget.content for widget in message.query('Static.user-text').results(Static)]
        self.assertEqual(message.text, source)
        self.assertEqual([sand_spans(block) for block in rendered], [['"oui"'], ["'non'"]])
