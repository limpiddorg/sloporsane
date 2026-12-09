import asyncio
import json
from pathlib import Path
import stat
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

from sos_tui.app import SosApp
from sos_tui.implementation_workspace import ImplementationWorkspace
from sos_tui.permission_card import PermissionCard
from sos_tui.session_events import SessionEvents
from async_fixture import wait_until
from test_implementation_workspace import state as implementation_state


class SessionEventsTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        # Relative paths keep the real Unix sockets below the OS address length limit.
        root = Path(self.enterContext(tempfile.TemporaryDirectory(dir="build-ai"))).resolve().relative_to(Path.cwd())
        # Preferences and credentials must not create the private runtime directory.
        self.directory = root / "runtime"
        self.enterContext(patch("sos_tui.session_events.events_directory", return_value=self.directory))
        self.enterContext(patch.dict("os.environ", XDG_STATE_HOME=str(root.resolve()), XDG_DATA_HOME=str(root.resolve())))

    async def connect(self, path):
        reader, writer = await asyncio.wait_for(asyncio.open_unix_connection(path), 3)

        async def disconnect():
            writer.close()
            await writer.wait_closed()

        self.addAsyncCleanup(disconnect)
        return reader, writer

    async def expect(self, reader, session):
        wire = await asyncio.wait_for(reader.readline(), 3)
        self.assertTrue(wire, "TUI status stream closed unexpectedly")
        self.assertEqual(json.loads(wire), {"type": "session.status", "version": 1, "session": session})

    async def tui_socket(self, pilot):
        # Textual may hand back the pilot while the asynchronous mount is still running.
        await wait_until(pilot, lambda: any(self.directory.glob("tui-*.sock")), "TUI status socket", timeout=5)
        (path,) = self.directory.glob("tui-*.sock")
        return path

    @staticmethod
    def status(session_id, **fields):
        return dict({"sessionId": session_id, "discussionId": session_id, "busy": False,
                     "permissionPending": False, "question": None, "validationStep": None}, **fields)

    @staticmethod
    def permission(session_id):
        return {"type": "permission.requested", "sessionId": session_id, "permissionId": "p", "callId": "tool-call",
                "permission": "bash", "tool": "bash", "details": {"command": "private command", "diff": "private diff"}}

    async def test_local_tui_publishes_pending_status_without_delegating_control(self):
        app = SosApp()
        app.client.send = AsyncMock()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                path = await self.tui_socket(pilot)
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
                self.assertEqual(stat.S_IMODE(self.directory.stat().st_mode), 0o700)
                early, _ = await self.connect(path)
                await self.expect(early, None)

                app.busy = True
                app.handle_event({"type": "session.created", "session": {"id": "s", "title": "Private title"}})
                working = self.status("s", busy=True)
                await self.expect(early, working)
                app.handle_event(self.permission("s"))
                pending = dict(working, permissionPending=True)
                await self.expect(early, pending)
                late, writer = await self.connect(path)
                await self.expect(late, pending)
                writer.write(b'{"type":"permission.reply","permissionId":"p","decision":"yes"}\n')
                await writer.drain()
                self.assertEqual(await asyncio.wait_for(late.read(), 3), b"")
                app.client.send.assert_not_awaited()

                await app.on_permission_card_decided(PermissionCard.Decided("p", "yes"))
                app.client.send.assert_awaited_once_with({"type": "permission.reply", "permissionId": "p",
                                                         "requestId": app.permission_reply_id, "decision": "yes"})
                resolution = {"type": "permission.resolved", "sessionId": "s", "callId": "tool-call"}
                app.handle_event(dict(resolution, permissionId="different"))
                app.handle_event(dict(resolution, permissionId="p"))
                await self.expect(early, working)

                app.handle_event({"type": "bash_prompt.requested", "sessionId": "s", "questionId": "q",
                                  "command": "private command", "workdir": "/private", "fields": {"SECRET": True}})
                await self.expect(early, dict(working, question="bash_prompt"))
                await pilot.press("escape")
                await self.expect(early, working)
                app.handle_event({"type": "execution.cancelled", "sessionId": "s"})
                await self.expect(early, self.status("s"))
                app.new_request = "reset"
                app.handle_event({"type": "session.reset", "requestId": "reset", "info": {}})
                await self.expect(early, None)
        self.assertFalse(path.exists())
        self.assertEqual(await asyncio.wait_for(early.read(), 3), b"")

    async def test_remote_disconnect_clears_the_feed_until_the_session_is_reattached(self):
        app = SosApp()
        endpoint = "wss://server.example/sos"
        app.daemon_targets.save(True, endpoint, "a" * 64)
        incoming, sent = asyncio.Queue(), asyncio.Queue()

        async def receive():
            frame = await incoming.get()
            if frame is None:
                raise ConnectionError("Remote daemon disconnected")
            return frame

        async def prepare(client, remote, mode):
            self.assertTrue(remote)
            self.assertEqual(client.endpoint, endpoint)
            client.info = {"workspace": "/remote"}
            client.receive = receive
            client.send = sent.put
            return {}

        session = {"id": "s", "title": "Private remote session", "workspace": "/remote"}
        with patch.object(app, "prepare_daemon", side_effect=prepare):
            async with app.run_test() as pilot:
                path = await self.tui_socket(pilot)
                reader, _ = await self.connect(path)
                await self.expect(reader, None)
                incoming.put_nowait({"type": "message.accepted", "session": session})
                await self.expect(reader, self.status("s"))
                incoming.put_nowait(self.permission("s"))
                await self.expect(reader, self.status("s", permissionPending=True))
                self.assertTrue(sent.empty())  # Opening a local feed never talks to the remote daemon.
                incoming.put_nowait(None)
                await self.expect(reader, None)
                attach = await asyncio.wait_for(sent.get(), 3)
                self.assertEqual((attach["type"], attach["sessionId"]), ("session.attach", "s"))
                common = {"requestId": attach["requestId"], "sessionId": "s", "messageCount": 0}
                incoming.put_nowait(dict(common, type="session.attach_started", session=session))
                incoming.put_nowait(dict(common, type="session.attached", live={"executing": True, "permission": self.permission("s")}))
                await self.expect(reader, self.status("s", busy=True, permissionPending=True))
                incoming.put_nowait({"type": "permission.dismissed", "sessionId": "s", "permissionId": "p"})
                await self.expect(reader, self.status("s", busy=True))

    async def test_implementation_replaces_the_session_and_only_exposes_live_validation(self):
        app = SosApp()
        app.client.send = AsyncMock()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                path = await self.tui_socket(pilot)
                reader, _ = await self.connect(path)
                await self.expect(reader, None)
                app.handle_event({"type": "session.created", "session": {"id": "discussion", "title": "Discussion"}})
                await self.expect(reader, self.status("discussion"))

                app.runtime_info.update(implementation_view=True, implementation_execution=True,
                                        discussion_id="discussion", active_implementation_id="branch")
                await app.render_restored_session({"session": {"id": "branch", "title": "Plan", "workspace": "/workspace",
                                                               "discussion_id": "discussion"},
                                                   "messages": [], "page": {}, "info": app.runtime_info})
                branch = self.status("branch", discussionId="discussion")
                await self.expect(reader, branch)
                workspace = app.query_one(ImplementationWorkspace)
                self.assertEqual(workspace.session_id, "branch")
                value = implementation_state()
                app.handle_event({"type": "implementation.updated", "sessionId": "branch", "implementation": value})
                await self.expect(reader, dict(branch, validationStep=0))
                value = implementation_state()
                value["steps"][0]["whole"]["reviewed"] = True
                app.handle_event({"type": "implementation.updated", "sessionId": "branch", "implementation": value})
                await self.expect(reader, branch)

    async def test_switch_daemon_keeps_the_socket_but_replaces_the_session(self):
        app = SosApp()
        endpoint = "wss://server.example/sos"
        with patch.object(app, "listen"), patch.object(app, "prepare_daemon", new=AsyncMock(return_value={})):
            async with app.run_test() as pilot:
                app.connected = True
                path = await self.tui_socket(pilot)
                reader, _ = await self.connect(path)
                await self.expect(reader, None)
                app.handle_event({"type": "session.created", "session": {"id": "local", "title": "Local"}})
                await self.expect(reader, self.status("local"))
                await pilot.press("f2")
                worker = app.switch_daemon(app.daemon_screen, endpoint, "a" * 64, "Remote")
                await worker.wait()
                await self.expect(reader, None)
                self.assertEqual(app.client.endpoint, endpoint)
                app.connected = True
                app.handle_event({"type": "session.created", "session": {"id": "remote", "title": "Remote"}})
                await self.expect(reader, self.status("remote"))
                self.assertEqual(list(self.directory.glob("tui-*.sock")), [path])

    async def test_instances_have_separate_sockets_and_shutdown_independently(self):
        first, second = SessionEvents(), SessionEvents()
        for relay in (first, second):
            await relay.start()
            self.addAsyncCleanup(relay.close)
        self.assertNotEqual(first.path, second.path)
        primary, _ = await self.connect(first.path)
        other, _ = await self.connect(second.path)
        await self.expect(primary, None)
        await self.expect(other, None)
        first.publish(self.status("first"))
        second.publish(self.status("second"))
        await self.expect(primary, self.status("first"))
        await self.expect(other, self.status("second"))
        await first.close()
        self.assertEqual(await asyncio.wait_for(primary.read(), 3), b"")
        second.publish(None)
        await self.expect(other, None)

    async def test_slow_subscriber_can_reconnect_for_the_latest_state(self):
        relay = SessionEvents()
        await relay.start()
        self.addAsyncCleanup(relay.close)
        slow, _ = await self.connect(relay.path)
        await self.expect(slow, None)
        for i in range(4096):
            relay.publish(self.status(f"session-{i}"))
        await asyncio.wait_for(slow.read(), 3)
        latest, _ = await self.connect(relay.path)
        await self.expect(latest, self.status("session-4095"))

    async def test_public_runtime_directory_is_rejected(self):
        self.directory.mkdir()
        self.directory.chmod(0o755)
        relay = SessionEvents()
        with self.assertRaises(PermissionError):
            await relay.start()
        self.assertEqual(list(self.directory.iterdir()), [])
