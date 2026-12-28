"""Local dictation without access to the host microphone, models or credentials."""

from array import array
import asyncio
import hashlib
from io import BytesIO
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

from textual.widgets import OptionList

from sos_tui.app import SosApp
from sos_tui.message_input import MessageInput
from sos_tui.voice import VoiceScreen, catalog, model_file, preferences
from sos_tui.worktree_delete_screen import DeleteScreen
from dialog_fixture import row_text


class VoiceTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.dict('os.environ', XDG_CONFIG_HOME=str(root), XDG_DATA_HOME=str(root)))
        self.model = dict(catalog()['models'][0], bytes=3, sha256=hashlib.sha256(b'abc').hexdigest())
        self.enterContext(patch('sos_tui.voice.catalog', return_value={'models': [self.model], 'source': 'https://huggingface.co/'}))
        self.path = model_file(self.model)
        self.path.parent.mkdir(parents=True)
        self.path.write_bytes(b'abc')
        preferences().write_text(json.dumps({'model': 'base'}))
        self.app = SosApp()
        self.enterContext(patch.object(self.app, 'listen'))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(90, 28)))
        self.app.connected = True
        self.app.session_id = 's'
        self.send = self.app.client.send = AsyncMock()
        self.entry = self.app.query_one('#message', MessageInput)
        self.entry.disabled = False
        self.entry.focus()
        self.device = self.enterContext(patch('miniaudio.CaptureDevice')).return_value
        self.device.backend = 'test'
        self.device.start.side_effect = lambda capture: capture.send(array('h', [1024, -1024]))
        self.whisper = self.enterContext(patch('sos_tui.voice.whisper'))
        self.process = self.whisper.return_value.__aenter__.return_value
        self.transcribe = self.enterContext(patch('sos_tui.voice.transcribe', return_value='my words'))
        await self.pilot.pause()

    async def test_voice_picker_shows_current_settings_and_confirms_removal(self):
        self.entry.text = '/voice'
        await self.pilot.press('enter')
        screen = self.app.screen
        self.assertIsInstance(screen, VoiceScreen)
        listing = screen.query_one('.popup-picker > .popup-list', OptionList)
        self.assertTrue(row_text(listing.get_option('base').prompt).endswith('Current'))
        await self.pilot.press('delete')
        self.assertIs(self.app.screen, screen)
        await self.pilot.press('down', 'enter')
        self.assertTrue(row_text(listing.get_option('language').prompt).endswith('French'))
        self.assertEqual(json.loads(preferences().read_text())['language'], 'fr')
        await self.pilot.press('down', 'enter', 'up', 'up')
        self.assertTrue(row_text(listing.get_option('base').prompt).endswith('Installed'))
        self.assertIn('Del Delete', str(screen.query_one('#voice-help').content))
        await self.pilot.press('delete')
        self.assertIsInstance(self.app.screen, DeleteScreen)
        await self.pilot.press('enter')
        self.assertTrue(self.path.exists())
        await self.pilot.press('delete', 'right', 'enter')
        self.assertFalse(self.path.exists())
        self.assertIn('Enter Download', str(screen.query_one('#voice-help').content))
        self.device.start.assert_not_called()
        self.send.assert_not_awaited()

    async def test_f8_inserts_once_at_cursor_as_one_undoable_edit(self):
        self.entry.text = 'before after'
        self.entry.move_cursor((0, 6))
        await self.pilot.press('f8')
        self.assertIsInstance(self.app.screen, VoiceScreen)
        self.assertIn('F8 Stop', str(self.app.screen.query_one('#voice-help').content))
        await self.pilot.press('f8')
        self.device.close.assert_called_once()
        self.whisper.assert_called_once_with(self.model, 'auto')
        self.transcribe.assert_awaited_once_with(self.process, b'\x00\x04\x00\xfc')
        self.assertEqual(self.entry.text, 'before my words after')
        self.assertIs(self.app.focused, self.entry)
        self.entry.action_undo()
        self.assertEqual(self.entry.text, 'before after')
        self.send.assert_not_awaited()

    async def test_listens_past_one_minute_and_finalizes_full_recording_once(self):
        clock = self.enterContext(patch('sos_tui.voice.monotonic', return_value=10))
        self.transcribe.side_effect = ['live words', 'complete dictation', 'new words']
        await self.pilot.press('f8')
        screen = self.app.screen
        capture = self.device.start.call_args.args[0]
        capture.send(array('h', [0]) * (61 * 16000 - 3) + array('h', [2304]))
        clock.return_value += 61
        screen.tick()
        await self.pilot.pause()
        self.device.close.assert_not_called()
        self.assertEqual(str(screen.query_one('#voice-notice').content), 'Listening…   ▮▮▮·········')
        self.assertEqual(str(screen.query_one('#voice-help').content), 'F8 Stop · Esc Discard')
        self.assertEqual(str(screen.query_one('#voice-preview Static').content), 'live words')
        self.assertEqual(self.entry.text, '')
        self.assertEqual(self.transcribe.await_args.kwargs, {'preview': True})
        preview = self.transcribe.await_args.args[1]
        self.assertLess(len(preview), len(screen.microphone.data))
        self.assertEqual(preview[-2:], b'\x00\x09')

        capture.send(array('h', [0]) * (239 * 16000 - 1) + array('h', [123, 456]))
        clock.return_value += 239
        screen.tick()
        screen.action_finish()
        screen.tick()
        self.assertEqual(str(screen.query_one('#voice-notice').content), 'Transcribing locally…')
        await self.pilot.pause()
        self.device.close.assert_called_once()
        self.assertEqual(self.transcribe.await_count, 2)
        final = self.transcribe.await_args.args[1]
        self.assertEqual(len(final), 4_800_000 * 2)
        self.assertEqual(final[61 * 32000 - 2:61 * 32000], b'\x00\x09')
        self.assertEqual(final[-2:], b'\x7b\x00')
        self.assertEqual(self.entry.text, 'complete dictation')
        await self.pilot.press('f8', 'f8')
        self.assertEqual(self.entry.text, 'complete dictation new words')
        self.send.assert_not_awaited()

    async def test_deadline_finishes_even_if_microphone_stalls(self):
        clock = self.enterContext(patch('sos_tui.voice.monotonic', return_value=0))
        await self.pilot.press('f8')
        screen = self.app.screen
        clock.return_value = 299.9
        screen.tick()
        self.device.close.assert_not_called()
        clock.return_value = 300
        screen.tick()
        await self.pilot.pause()
        self.device.close.assert_called_once()
        self.assertEqual(self.entry.text, 'my words')
        self.send.assert_not_awaited()

    async def test_stop_during_preview_keeps_tail_and_discards_provisional_words(self):
        ready = asyncio.Event()
        async def decode(_, data, *, preview=False):
            if preview:
                await ready.wait()
                return 'partial'
            return 'final words'
        self.transcribe.side_effect = decode
        await self.pilot.press('f8')
        capture = self.device.start.call_args.args[0]
        capture.send(array('h', [1]) * 32000)
        self.app.screen.tick()
        await self.pilot.pause()
        self.transcribe.assert_awaited_once()
        capture.send(array('h', [42]))
        await self.pilot.press('f8')
        ready.set()
        await self.pilot.pause()
        self.assertEqual(self.transcribe.await_count, 2)
        self.assertEqual(self.transcribe.await_args.args[1][-2:], b'\x2a\x00')
        self.assertEqual(self.entry.text, 'final words')
        self.send.assert_not_awaited()

    async def test_escape_discards_live_preview_without_inserting_it(self):
        self.entry.text = 'original'
        await self.pilot.press('f8')
        self.device.start.call_args.args[0].send(array('h', [1]) * 32000)
        self.app.screen.tick()
        await self.pilot.pause()
        self.assertEqual(str(self.app.screen.query_one('#voice-preview Static').content), 'my words')
        await self.pilot.press('escape')
        self.assertEqual(self.entry.text, 'original')
        self.transcribe.assert_awaited_once()
        self.device.close.assert_called_once()
        self.send.assert_not_awaited()

    async def test_preview_failure_closes_microphone_and_preserves_draft(self):
        self.entry.text = 'original'
        self.transcribe.side_effect = ValueError('Could not run Whisper.')
        await self.pilot.press('f8')
        self.device.start.call_args.args[0].send(array('h', [1]) * 32000)
        self.app.screen.tick()
        await self.pilot.pause()
        self.assertEqual(str(self.app.screen.query_one('#voice-notice').content), 'Could not run Whisper.')
        self.assertEqual(str(self.app.screen.query_one('#voice-help').content), 'Esc Close')
        await self.pilot.press('f8', 'escape')
        self.device.close.assert_called_once()
        self.assertEqual(self.entry.text, 'original')
        self.send.assert_not_awaited()

    async def test_escape_discards_recording_and_cancels_local_inference(self):
        self.entry.text = 'keep this'
        await self.pilot.press('f8', 'escape')
        self.device.close.assert_called_once()
        self.transcribe.assert_not_awaited()
        self.transcribe.side_effect = self.wait_for_cancel
        await self.pilot.press('f8', 'f8')
        self.assertEqual(str(self.app.screen.query_one('#voice-help').content), 'Esc Cancel')
        await self.pilot.press('escape')
        self.assertEqual(self.entry.text, 'keep this')
        self.assertNotIsInstance(self.app.screen, VoiceScreen)
        self.send.assert_not_awaited()

    async def wait_for_cancel(self, *_):
        await asyncio.Event().wait()

    async def test_dictated_command_is_text_and_stale_response_is_discarded(self):
        self.transcribe.return_value = '/new'
        await self.pilot.press('f8', 'f8')
        self.assertEqual(self.entry.text, '/new')
        self.assertFalse(self.entry.command_text)
        async def change_session(*_):
            self.app.session_id = 'different'
            return 'wrong session'
        self.transcribe.side_effect = change_session
        await self.pilot.press('f8', 'f8', 'escape')
        self.assertEqual(self.entry.text, '/new')
        self.send.assert_not_awaited()

    async def test_missing_model_requires_explicit_verified_download_before_recording(self):
        self.path.unlink()
        with patch('sos_tui.voice.urlopen', side_effect=[BytesIO(b'bad'), BytesIO(b'abc')]) as fetch:
            await self.pilot.press('f8')
            self.assertIsInstance(self.app.focused, OptionList)
            fetch.assert_not_called()
            await self.pilot.press('enter')
            await self.app.workers.wait_for_complete()
            self.assertFalse(self.path.exists())
            await self.pilot.press('enter')
            await self.app.workers.wait_for_complete()
            self.assertEqual(self.path.read_bytes(), b'abc')
            self.assertEqual(self.app.screen.model, self.model)
        self.device.start.assert_not_called()
        self.send.assert_not_awaited()
