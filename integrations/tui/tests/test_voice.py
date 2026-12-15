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
        self.transcribe.assert_awaited_once_with(self.model, 'auto', b'\x00\x04\x00\xfc')
        self.assertEqual(self.entry.text, 'before my words after')
        self.assertIs(self.app.focused, self.entry)
        self.entry.action_undo()
        self.assertEqual(self.entry.text, 'before after')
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
