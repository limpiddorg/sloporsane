"""Exercise the composer with a simulated microphone, not the host audio device."""

from array import array
import base64
import unittest
from unittest.mock import AsyncMock, patch

from textual.widgets import OptionList

from sos_tui.app import SosApp
from sos_tui.message_input import MessageInput
from sos_tui.voice import VoiceScreen


class VoiceTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, "listen"))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(90, 28)))
        self.app.connected = True
        self.app.session_id = "s"
        self.send = self.app.client.send = AsyncMock()
        self.voice = {"version": 1, "model": "base", "name": "Whisper Base", "cloud": False, "language": "auto"}
        self.app.runtime_info["voice"] = self.voice
        self.entry = self.app.query_one("#message", MessageInput)
        self.entry.disabled = False
        self.entry.focus()
        self.device = self.enterContext(patch("miniaudio.CaptureDevice")).return_value
        self.device.backend = "test"
        self.device.start.side_effect = lambda capture: capture.send(array("h", [1024, -1024]))
        await self.pilot.pause()

    def reply(self, kind, **fields):
        request = self.send.call_args.args[0]
        self.app.handle_event({"type": kind, "requestId": request["requestId"], "info": {"voice": self.voice}, **fields})

    async def test_f8_inserts_once_at_cursor_as_one_undoable_edit(self):
        self.entry.text = "before after"
        self.entry.move_cursor((0, 6))
        await self.pilot.press("f8")
        self.assertIsInstance(self.app.screen, VoiceScreen)
        self.send.assert_not_awaited()
        await self.pilot.press("f8")
        self.device.close.assert_called_once()
        request = self.send.call_args.args[0]
        self.assertEqual(request["type"], "voice.transcribe")
        self.assertEqual(request["model"], "base")
        self.assertEqual(base64.b64decode(request["pcm"]), b"\x00\x04\x00\xfc")
        self.reply("voice.transcribed", text="my words")
        await self.pilot.pause()
        self.assertEqual(self.entry.text, "before my words after")
        self.assertIs(self.app.focused, self.entry)
        self.entry.action_undo()
        self.assertEqual(self.entry.text, "before after")
        self.send.assert_awaited_once()

    async def test_escape_discards_recording_and_aborts_only_pending_dictation(self):
        self.entry.text = "keep this"
        await self.pilot.press("f8", "escape")
        self.device.close.assert_called_once()
        self.send.assert_not_awaited()
        await self.pilot.press("f8", "f8", "escape")
        self.assertEqual([call.args[0]["type"] for call in self.send.await_args_list], ["voice.transcribe", "voice.abort"])
        self.assertEqual(self.entry.text, "keep this")
        self.assertNotIsInstance(self.app.screen, VoiceScreen)

    async def test_dictated_command_is_text_and_stale_response_is_discarded(self):
        await self.pilot.press("f8", "f8")
        self.reply("voice.transcribed", text="/new")
        await self.pilot.pause()
        self.assertEqual(self.entry.text, "/new")
        self.assertFalse(self.entry.command_text)
        self.send.assert_awaited_once()
        await self.pilot.press("f8", "f8")
        self.app.session_id = "different"
        self.reply("voice.transcribed", text="wrong session")
        await self.pilot.press("escape")
        self.assertEqual(self.entry.text, "/new")

    async def test_settings_offer_a_daemon_download_without_opening_the_mic(self):
        self.voice.update(model="", name="")
        self.entry.text = "/voice"
        await self.pilot.press("enter")
        self.assertEqual(self.send.call_args.args[0]["type"], "voice.get")
        model = {"id": "base", "name": "Whisper Base", "bytes": 147951465, "installed": False, "cloud": False}
        self.reply("voice.state", models=[model], downloading="", received=0, downloadError="")
        await self.pilot.pause()
        self.assertIsInstance(self.app.focused, OptionList)
        await self.pilot.press("enter")
        request = self.send.call_args.args[0]
        self.assertEqual((request["type"], request["model"]), ("voice.download", "base"))
        self.reply("voice.state", models=[model], downloading="base", received=120, downloadError="")
        await self.pilot.press("escape")
        self.device.start.assert_not_called()
        self.assertEqual(self.entry.text, "")
