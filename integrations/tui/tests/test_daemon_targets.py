import asyncio
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

from textual.widgets import Input, OptionList, Static

from sos_tui.app import SosApp
from sos_tui.client import RemoteDaemonConfigurationError
from sos_tui.daemon_targets import DaemonTargets
from sos_tui.message_input import MessageInput


class DaemonTargetTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory(dir=Path.cwd() / "build-ai"))
        self.enterContext(patch.dict("os.environ", XDG_STATE_HOME=directory, XDG_DATA_HOME=directory))
        self.endpoint = "wss://server.example/sos"
        self.token = "a" * 64

    async def test_remote_new_and_first_message_do_not_prompt_for_workspace(self):
        app = SosApp()
        app.daemon_targets.save(True, self.endpoint, self.token)
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.starting = False
                app.launch_workspace = "/unrelated-client-directory"
                app.client.send = AsyncMock()
                await app.on_message_input_submitted(MessageInput.Submitted("/new"))
                request = app.client.send.call_args.args[0]
                self.assertEqual(request["type"], "session.new")
                self.assertNotIn("workspace", request)
                app.handle_event({"type": "session.reset", "requestId": request["requestId"],
                                  "workspace": "/server/project", "info": {}})
                await app.workers.wait_for_complete()
                await pilot.pause()
                self.assertEqual(app.workspace, "/server/project")
                self.assertEqual(app.query_one("#workspace", Static).render().plain, "Remote - /server/project")
                await app.on_message_input_submitted(MessageInput.Submitted("Hello server"))
                request = app.client.send.call_args.args[0]
                self.assertEqual(request["type"], "message.send")
                self.assertNotIn("workspace", request)

    async def test_failed_switch_keeps_the_current_connection(self):
        app = SosApp()
        self.assertFalse(app.daemon_targets.remote)
        original = app.client
        with patch.object(app, "listen"), patch.object(app, "prepare_daemon", new=AsyncMock(side_effect=ConnectionError("Connection failed"))):
            async with app.run_test() as pilot:
                app.connected = True
                await pilot.press("f2")
                screen = app.daemon_screen
                await pilot.press("down", "enter")
                screen.query_one("#daemon-url", Input).value = self.endpoint
                token = screen.query_one("#daemon-token", Input)
                self.assertTrue(token.password)
                token.value = self.token
                await pilot.press("tab", "enter")
                await app.workers.wait_for_complete()
                self.assertIs(app.client, original)
                self.assertTrue(app.connected)
                self.assertFalse(app.daemon_targets.state.exists())
                self.assertEqual(token.value, "")
                self.assertTrue(screen.query_one("#daemon-form").display)
                self.assertEqual(str(screen.query_one("#daemon-status", Static).render()), "Connection failed")

    async def test_daemon_picker_opens_remote_form_and_escape_returns_to_picker(self):
        app = SosApp()
        app.daemon_targets.save(True, self.endpoint, self.token)
        with patch.object(app, "listen"), patch.object(app, "switch_daemon") as switch:
            async with app.run_test() as pilot:
                app.connected = True
                await pilot.press("f2")
                screen = app.daemon_screen
                modes = screen.query_one(OptionList)
                self.assertIs(screen.focused, modes)
                self.assertEqual(modes.highlighted, 1)
                self.assertFalse(screen.query_one("#daemon-form").display)
                await pilot.press("enter")
                url = screen.query_one("#daemon-url", Input)
                token = screen.query_one("#daemon-token", Input)
                self.assertIs(screen.focused, url)
                self.assertEqual(url.value, self.endpoint)
                self.assertEqual(token.value, "")
                self.assertFalse(screen.query_one("#daemon-picker").display)
                mode = app.mode
                await pilot.press("tab")
                self.assertIs(screen.focused, token)
                await pilot.press("shift+tab")
                self.assertIs(screen.focused, url)
                self.assertEqual(app.mode, mode)
                token.value = self.token
                await pilot.press("escape")
                self.assertIs(screen.focused, modes)
                self.assertFalse(screen.query_one("#daemon-form").display)
                self.assertEqual(token.value, "")
                switch.assert_not_called()
                await pilot.press("up", "enter")
                switch.assert_called_once_with(screen, "daemon-local", self.endpoint, "")

    async def test_long_remote_url_follows_cursor_without_a_scrollbar(self):
        app = SosApp()
        endpoint = "wss://u-0123456789abcdef01234567.workers.sos.test:18443/sos"
        with patch.object(app, "listen"):
            async with app.run_test(size=(58, 24)) as pilot:
                app.connected = True
                await pilot.press("f2", "down", "enter")
                url = app.daemon_screen.query_one("#daemon-url", Input)
                url.value = endpoint
                await pilot.press("home", "end", "x")
                self.assertEqual(url.value, endpoint + "x")
                self.assertGreater(url.scroll_x, 0)
                self.assertEqual(url.size.height, 1)
                self.assertFalse(url.show_horizontal_scrollbar)
                await pilot.press("backspace", "home")
                self.assertEqual(url.value, endpoint)
                self.assertEqual(url.scroll_x, 0)

    async def test_successful_switch_clears_old_session_and_saves_remote(self):
        app = SosApp()
        original = app.client
        with patch.object(app, "listen") as listen, patch.object(app, "prepare_daemon", new=AsyncMock(return_value={})), \
                patch.object(original, "close", new=AsyncMock()) as close:
            async with app.run_test() as pilot:
                app.session_id = "local-session"
                app.connected = True
                await pilot.press("f2")
                screen = app.daemon_screen
                await pilot.press("down", "enter")
                screen.query_one("#daemon-url", Input).value = self.endpoint
                screen.query_one("#daemon-token", Input).value = self.token
                await pilot.press("enter")
                await app.workers.wait_for_complete()
                self.assertIsNot(app.client, original)
                self.assertEqual(app.client.endpoint, self.endpoint)
                self.assertIsNone(app.session_id)
                self.assertEqual(app.workspace, "")
                close.assert_awaited_once()
                listen.assert_called_with({})
                restarted = DaemonTargets("/tmp/sosd.sock")
                restarted.load()
                self.assertTrue(restarted.remote)
                self.assertEqual(restarted.token(restarted.endpoint), self.token)
                self.assertNotIn("sessions", json.loads(restarted.state.read_text()))

    async def test_remote_startup_and_retry_ignore_session_saved_by_older_client(self):
        targets = DaemonTargets("/tmp/sosd.sock")
        targets.save(True, self.endpoint, self.token)
        state = json.loads(targets.state.read_text())
        state["sessions"] = {self.endpoint: "remembered"}
        targets.state.write_text(json.dumps(state))
        self.assertNotIn(self.token, targets.state.read_text())
        self.assertEqual(targets.token_path(self.endpoint).stat().st_mode & 0o777, 0o600)
        app = SosApp()
        first_attempt = asyncio.Event()
        sent = []
        parked = asyncio.Event()

        async def send(request):
            sent.append(request)

        async def receive():
            parked.set()
            await asyncio.Future()

        async def prepare(client, remote, mode):
            self.assertTrue(remote)
            self.assertEqual(client.endpoint, self.endpoint)
            if not first_attempt.is_set():
                first_attempt.set()
                raise ConnectionError("Remote unavailable")
            client.send = send
            client.receive = receive
            client.info = {"workspace": "/server/project"}
            return {}

        with patch.object(app, "prepare_daemon", side_effect=prepare), patch("sos_tui.client.connect_or_start", new=AsyncMock()) as local:
            async with app.run_test() as pilot:
                await first_attempt.wait()
                await pilot.pause()
                self.assertTrue(app.daemon_targets.remote)
                self.assertFalse(app.connected)
                self.assertIsNone(app.session_id)
                await pilot.press("f2")
                self.assertEqual(app.daemon_screen.query_one(OptionList).option_count, 2)
                await pilot.press("enter", "enter")
                await asyncio.wait_for(parked.wait(), 3)
                await pilot.pause()
                self.assertTrue(app.connected)
                self.assertIsNone(app.session_id)
                self.assertEqual(app.query_one("#workspace", Static).render().plain, "Remote - /server/project")
                self.assertEqual(sent, [])
                local.assert_not_awaited()

    async def test_remote_disconnect_counts_down_then_reattaches_without_resending_draft(self):
        app = SosApp()
        app.daemon_targets.save(True, self.endpoint, self.token)
        disconnect, waiting, retry = asyncio.Event(), asyncio.Event(), asyncio.Event()
        incoming = asyncio.Queue()
        send = AsyncMock()

        async def receive_before_disconnect():
            await disconnect.wait()
            raise ConnectionError("Remote daemon disconnected")

        async def retry_sleep(seconds):
            self.assertEqual(seconds, 1)
            waiting.set()
            await retry.wait()

        async def prepare(client, remote, mode):
            self.assertTrue(remote)
            self.assertEqual(client.endpoint, self.endpoint)
            if prepare_mock.await_count == 2:
                raise ConnectionError("Remote unavailable")
            client.info = {"workspace": "/server/project"}
            client.send = send
            client.receive = receive_before_disconnect if prepare_mock.await_count == 1 else incoming.get
            return {}

        with patch.object(app, "prepare_daemon", side_effect=prepare) as prepare_mock, \
                patch("sos_tui.app.sleep", side_effect=retry_sleep):
            async with app.run_test() as pilot:
                await pilot.pause()
                self.assertTrue(app.connected)
                app.session_id = "active-session"
                entry = app.query_one(MessageInput)
                entry.text = "Unsent draft"
                disconnect.set()
                await asyncio.wait_for(waiting.wait(), 3)
                await pilot.pause()
                self.assertFalse(app.connected)
                self.assertEqual(len(app.query(".remote-retry")), 1)
                self.assertIn("Disconnected · Retry 2/10 · Retrying in 2s",
                              str(app.query_one(".remote-retry", Static).render()))
                await app.on_message_input_submitted(MessageInput.Submitted(entry.text))
                send.assert_not_awaited()

                retry.set()
                await pilot.pause()
                self.assertTrue(app.connected)
                self.assertTrue(entry.disabled)
                attach = send.call_args.args[0]
                self.assertEqual((attach["type"], attach["sessionId"]), ("session.attach", "active-session"))
                common = {"requestId": attach["requestId"], "sessionId": "active-session", "messageCount": 0}
                incoming.put_nowait(dict(common, type="session.attach_started", session={
                    "id": "active-session", "title": "Remote session", "workspace": "/server/project"}))
                incoming.put_nowait(dict(common, type="session.attached"))
                await pilot.pause()
                self.assertFalse(entry.disabled)
                self.assertEqual(entry.text, "Unsent draft")
                self.assertFalse(app.query(".remote-retry"))
                self.assertFalse(app.query("#remote-retry-button"))
                self.assertFalse(any(call.args[0]["type"] == "message.send" for call in send.await_args_list))

    async def test_remote_disconnect_stops_after_ten_retries_with_one_error(self):
        await self.check_remote_retry_failure(ConnectionError("Remote unavailable"), 10, "after 10 retries")

    async def test_remote_disconnect_stops_on_configuration_error(self):
        await self.check_remote_retry_failure(RemoteDaemonConfigurationError("Check the bearer token"),
                                              1, "Check the bearer token")

    async def check_remote_retry_failure(self, failure, retries, expected):
        app = SosApp()
        app.daemon_targets.save(True, self.endpoint, self.token)
        disconnect = asyncio.Event()

        async def receive():
            await disconnect.wait()
            raise ConnectionError("Remote daemon disconnected")

        async def prepare(client, remote, mode):
            if prepare_mock.await_count > 1:
                raise failure
            client.receive = receive
            return {}

        with patch.object(app, "prepare_daemon", side_effect=prepare) as prepare_mock, \
                patch("sos_tui.app.REMOTE_RETRY_DELAYS", (0,) * 10):
            async with app.run_test() as pilot:
                await pilot.pause()
                self.assertTrue(app.connected)
                disconnect.set()
                await pilot.pause()
                self.assertEqual(prepare_mock.await_count, 1 + retries)
                self.assertFalse(app.connected)
                exhausted = retries == 10
                self.assertEqual(bool(app.query("#remote-retry-button")), exhausted)
                errors = [str(widget.render()) for widget in app.query(Static)
                          if "Connection error" in str(widget.render())]
                self.assertEqual(len(errors), 1)
                self.assertIn(expected, errors[0])
                if exhausted:
                    button = app.query_one("#remote-retry-button")
                    self.assertEqual(button.region.height, 1)
                    self.assertEqual(str(button.label), "Retry")
                    self.assertEqual(button.region.y, app.query_one(".remote-retry").region.bottom)
                    await pilot.click(button)
                    await pilot.pause()
                    self.assertEqual(prepare_mock.await_count, 1 + 2 * retries)
                    self.assertIsNot(app.query_one("#remote-retry-button"), button)
                    self.assertEqual(len(app.query(".remote-retry")), 1)
                else:
                    self.assertIn("/daemon or F2 to configure", app.query_one(MessageInput).placeholder)
