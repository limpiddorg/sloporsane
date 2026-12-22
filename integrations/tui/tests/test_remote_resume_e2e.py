"""Real Textual + WebSocket daemon, with a loopback model and no provider account."""

import asyncio
from contextlib import closing
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
import sqlite3
import subprocess
import tempfile
from threading import Event, Thread
import unittest
from unittest.mock import patch

from textual.events import Key
from textual.widgets import Button, OptionList
from websockets.asyncio.client import connect

from sos_tui.app import SosApp
from sos_tui.client import DaemonClient
from sos_tui.daemon_targets import DaemonTargets
from sos_tui.history_viewport import HistoryActivity
from sos_tui.message_input import MessageInput
from sos_tui.response_markdown import ResponseMarkdown

DAEMON = Path(__file__).resolve().parents[3] / "build-ai/bin/sosd"
TOKEN = "a" * 64  # Only valid in the disposable loopback daemon.


@unittest.skipUnless(DAEMON.exists(), "Build build-ai/bin/sosd for the remote resume test")
class RemoteResumeE2ETest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        build = DAEMON.parents[1]
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory(prefix="resume-e2e-", dir=build))).resolve()
        self.enterContext(patch.dict(os.environ, {
            f"XDG_{name.upper()}_HOME": str(self.root / name) for name in ("data", "config", "state", "cache")
        } | {"NO_PROXY": "127.0.0.1"}))
        workspace = self.root / "workspace"
        workspace.mkdir()
        subprocess.run(["git", "init", "--quiet", "--template="], cwd=workspace, check=True, timeout=5)
        self.socket = self.root / "daemon.sock"
        self.target = workspace / "only-once.txt"
        self.second_target = workspace / "other.txt"
        self.fail_generation = False
        self.delay_generation = False
        self.provider_entered = Event()
        self.release_provider = Event()
        self.follow_up_entered = Event()
        self.release_follow_up = Event()
        test = self

        class Provider(BaseHTTPRequestHandler):
            def do_POST(self):
                request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                messages = request["messages"]
                prompt = next((item["content"] for item in reversed(messages) if item["role"] == "user"), "")
                if isinstance(prompt, list):
                    prompt = "\n".join(part["text"] for part in prompt if part["type"] == "text")
                status, finish = 200, "stop"
                if not request.get("tools"):
                    message = {"content": "Remote resume test"}
                elif "Follow up\nwhile away" in prompt:
                    test.follow_up_entered.set()
                    test.release_follow_up.wait(15)
                    message = {"content": "Follow-up done"}
                elif test.fail_generation or test.delay_generation:
                    test.provider_entered.set()
                    test.release_provider.wait(30)
                    if test.fail_generation:
                        status, message = 400, {"error": {"code": "invalid_request_error"}}
                    else:
                        message = {"content": "Finished in the background"}
                elif any(item["role"] == "tool" for item in messages):
                    message = {"content": "Finished after reconnect"}
                elif prompt == "Request a batch edit":
                    finish, message = "tool_calls", {"tool_calls": [{
                        "id": "edit-once", "type": "function", "function": {"name": "edit",
                            "arguments": json.dumps({"edits": "[only-once.txt]\nADD\n+approved once\n[other.txt]\nADD"})}
                    }]}
                elif prompt in ("Request a write", "Request another write"):
                    target = test.target if prompt == "Request a write" else test.second_target
                    finish, message = "tool_calls", {"tool_calls": [{
                        "id": "write-once", "type": "function", "function": {"name": "write",
                            "arguments": json.dumps({"filePath": str(target), "content": "approved once"})}
                    }]}
                else:
                    message = {"content": "Saved reply"}
                body = json.dumps(message if status != 200 else {
                    "choices": [{"message": message, "finish_reason": finish}]
                }).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_):
                pass

        provider = self.enterContext(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        provider_thread = Thread(target=provider.serve_forever, kwargs={"poll_interval": .02}, daemon=True)
        provider_thread.start()
        self.addCleanup(provider_thread.join, 2)
        self.addCleanup(provider.shutdown)
        config = self.root / "config/sos/config.json"
        config.parent.mkdir(parents=True)
        config.write_text(json.dumps({"provider": "custom-e2e", "model": "mock-model", "reasoning": "none",
            "custom_providers": {"custom-e2e": {"name": "Mock provider", "base_url": f"http://127.0.0.1:{provider.server_port}"}}}))
        config.chmod(0o600)
        digests = self.root / "data/sos/daemon-token-digests"
        digests.parent.mkdir(parents=True)
        digests.touch(mode=0o600)
        digests.write_text(hashlib.sha256(TOKEN.encode()).hexdigest() + "\n")
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
        DaemonTargets(str(self.socket)).save(True, f"wss://127.0.0.1:{port}/sos", TOKEN)
        # Skip only TLS termination; the daemon, WebSocket frames and bearer check are real.
        def loopback_websocket(uri, *, ssl, **kwargs):
            return connect(uri.replace("wss://127.0.0.1:", "ws://127.0.0.1:", 1), **kwargs)

        self.enterContext(patch("sos_tui.client.DirectWebSocket", new=loopback_websocket))
        # A relative Unix socket keeps its address below sun_path's length limit in worktrees.
        self.daemon = subprocess.Popen([str(DAEMON), "--remote-port", str(port), "--workspace", str(workspace),
                                        self.socket.name, "sessions"], cwd=self.root, stderr=subprocess.PIPE, text=True)
        self.addAsyncCleanup(self.stop_daemon)
        await self.until(lambda: self.socket.exists() or self.daemon.poll() is not None, "daemon startup")
        if self.daemon.poll() is not None:
            self.fail(self.daemon.stderr.read())

    async def stop_daemon(self):
        self.release_follow_up.set()
        self.release_provider.set()
        if self.daemon.poll() is None:
            self.daemon.terminate()
        try:
            await asyncio.to_thread(self.daemon.wait, 5)
        except subprocess.TimeoutExpired:
            self.daemon.kill()
            await asyncio.to_thread(self.daemon.wait)
        self.daemon.stderr.close()

    async def until(self, condition, description):
        for _ in range(250):
            if condition():
                return
            await asyncio.sleep(.025)
        self.fail(f"Timed out waiting for {description}")

    async def submit(self, app, text):
        entry = app.query_one(MessageInput)
        await self.until(lambda: not entry.disabled, "composer ready")
        entry.text = text
        # Submit through the composer without racing a permission card for keyboard focus.
        entry.action_submit()

    async def resume(self, app, pilot, session_id):
        await self.submit(app, "/resume")
        await self.until(lambda: app.resume_screen is not None and app.resume_screen.selected_id is not None, "session list")
        options = app.resume_screen.query_one(OptionList)
        options.highlighted = options.get_option_index(session_id)
        await self.until(lambda: app.resume_screen is not None and app.resume_screen.selected_id == session_id, "resume picker")
        await pilot.press("enter")
        await self.until(lambda: app.session_id == session_id and app.resume_screen is None and not app.history_loads,
                         "session restore")

    async def save_other_session(self, app):
        await self.until(lambda: app.connected, "remote connection")
        await self.submit(app, "Save a conversation")
        await self.until(lambda: app.session_id is not None and not app.busy, "saved conversation")
        saved = app.session_id
        await self.submit(app, "/new")
        await self.until(lambda: app.session_id is None and app.new_request is None, "new conversation")
        return saved

    def journal_messages(self, session_id):
        database = self.root / "sessions" / session_id / "session.sqlite"
        with closing(sqlite3.connect(database)) as journal:
            return [json.loads(body) for (body,) in journal.execute("SELECT body FROM messages ORDER BY position")]

    async def test_shared_turn_survives_sender_disconnect_and_unlocks_the_other_composer(self):
        app = SosApp(str(self.socket))
        async with app.run_test(size=(120, 45)) as pilot:
            await self.until(lambda: app.connected, "remote connection")
            other = DaemonClient(str(self.socket), endpoint=app.client.endpoint, token=TOKEN)
            await other.connect()
            self.addAsyncCleanup(other.close)
            await other.send({"type": "message.send", "text": "Shared conversation", "requestId": "first"})
            async with asyncio.timeout(5):
                created = await other.receive()
                session_id = created["session"]["id"]
                while (await other.receive())["type"] != "execution.completed":
                    pass
            await self.resume(app, pilot, session_id)
            notice = app.active_info_bar().query_one("#confirmation-bar")
            self.assertTrue(notice.display)
            self.delay_generation = True
            await other.send({"type": "message.send", "text": "Second turn", "requestId": "second"})
            await self.until(lambda: app.busy and app.turn_request_id == "second", "shared turn")
            await self.submit(app, "My own draft")
            await pilot.pause()
            await other.send({"type": "message.queue", "requestId": "next", "sessionId": session_id,
                              "afterRequestId": "second", "text": "Their follow-up"})
            await self.until(lambda: app.queued_message and app.queued_message.queue_id == "next", "shared queue")
            await other.send({"type": "message.unqueue", "requestId": "recall", "sessionId": session_id,
                              "previousQueueId": "next"})
            await self.until(lambda: not app.queued_message, "queue recall")
            await other.close()
            self.release_provider.set()
            await self.until(lambda: not app.busy, "shared completion")
            self.assertTrue(notice.display)
            self.assertEqual(app.query_one(MessageInput).text, "My own draft")
            await self.until(lambda: any("Finished in the background" in view._markdown for view in app.query(ResponseMarkdown)),
                             "live answer")
            async with asyncio.timeout(12):
                while notice.display:
                    await asyncio.sleep(.05)
            app.query_one(MessageInput).action_submit()
            await self.until(lambda: not app.busy and not app.query_one(MessageInput).text, "send after unlock")
            users = [m for m in self.journal_messages(session_id) if m["role"] == "user"]
            self.assertEqual([m["content"][0]["text"] for m in users], ["Shared conversation", "Second turn", "My own draft"])

    async def test_open_picker_tracks_another_clients_pending_approval(self):
        app = SosApp(str(self.socket))
        async with app.run_test(size=(120, 45)) as pilot:
            saved = await self.save_other_session(app)
            await self.submit(app, "/resume")
            await self.until(lambda: app.resume_screen and app.resume_screen.selected_id == saved, "session list")
            other = DaemonClient(str(self.socket), endpoint=app.client.endpoint, token=TOKEN)
            await other.connect()
            self.addAsyncCleanup(other.close)
            await other.send({"type": "message.send", "text": "Request a write", "mode": "slop"})
            options = app.resume_screen.query_one(OptionList)
            await self.until(lambda: options.option_count == 2 and "Approval needed" in options.render_line(0).text,
                             "live approval in the picker")
            self.assertEqual(app.resume_screen.selected_id, saved)
            await other.send({"type": "execution.cancel"})
            await self.until(lambda: "Open elsewhere" in options.render_line(0).text, "idle attached session")
            with patch.object(app.client, "send", wraps=app.client.send) as send:
                await pilot.press("escape")
                send.assert_any_await({"type": "session.unwatch"})

    async def test_double_ctrl_c_and_resume_update_the_existing_batch_edit(self):
        first = SosApp(str(self.socket))
        reconnect = self.enterContext(patch.object(first, "reconnect_remote", wraps=first.reconnect_remote))
        exit_app = self.enterContext(patch.object(first, "exit", wraps=first.exit))
        async with first.run_test(size=(120, 45)):
            await self.until(lambda: first.connected, "remote connection")
            first.set_mode("slop")
            await self.submit(first, "Request a batch edit")
            await self.until(lambda: first.permission_card is not None, "edit approval")
            await self.until(lambda: len(first.pending_tools["edit-once"].file_views) == 2, "live edit rows")
            session_id = first.session_id
            permission_id = first.permission_card.permission_id
            # Pilot.press waits for animation between keys, which can exhaust the quit deadline.
            first.post_message(Key("ctrl+c", None))
            first.post_message(Key("ctrl+c", None))
            await self.until(lambda: first.client.websocket is None and exit_app.called, "remote detach")

        reconnect.assert_not_awaited()
        self.assertFalse(self.target.exists())
        self.assertFalse(self.second_target.exists())
        resumed = SosApp(str(self.socket))
        async with resumed.run_test(size=(120, 45)) as pilot:
            with patch.object(resumed, "handle_event", wraps=resumed.handle_event) as events:
                await self.until(lambda: resumed.connected, "remote connection")
                self.assertIsNone(resumed.session_id)
                await self.resume(resumed, pilot, session_id)
                self.assertTrue(resumed.busy)
                self.assertEqual(resumed.permission_card.permission_id, permission_id)
                drawer = resumed.query_one(HistoryActivity)
                self.assertIs(resumed.running_activity, drawer)
                attached = next(call.args[0] for call in events.call_args_list if call.args[0]["type"] == "session.attached")
                self.assertGreater(attached["live"]["elapsed_ms"], 0)
                self.assertEqual(drawer.toggle.started_at, resumed.request_started_at)
                tool = resumed.pending_tools["edit-once"]
                self.assertEqual(tool.tool, "edit")
                self.assertIsNone(tool.result)
                await self.until(lambda: len(tool.file_views) == 2, "restored edit rows")
                rows = list(tool.file_views)
                self.assertEqual([row.display_path() for row in rows], ["only-once.txt", "other.txt"])

                resumed.permission_card.query_one("#permission-yes", Button).press()
                await self.until(lambda: not resumed.busy, "approved turn completion")
                self.assertIs(resumed.query_one(HistoryActivity), drawer)
                self.assertEqual(drawer.toggle.step_count, 1)
                self.assertIsNone(drawer.toggle.started_at)
                self.assertFalse(tool.result["isError"])
                self.assertEqual(tool.result["metadata"]["permissions"][0]["id"], permission_id)
                self.assertEqual(tool.file_views, rows)
                drawer.toggle.action_toggle()
                rows[0].collapsed = False
                await self.until(lambda: rows[0].rendered, "recorded edit diff")
                self.assertEqual(len(rows[0].query(".tool-patch-diff")), 1)
                self.assertTrue(rows[1].collapsed)
                await self.until(lambda: any("Finished after reconnect" in reply._markdown
                                            for reply in resumed.query(ResponseMarkdown)), "rendered reconnect reply")
                self.assertIn("Finished after reconnect", resumed.query_one(ResponseMarkdown)._markdown)
                self.assertEqual(self.target.read_text(), "approved once\n")
                self.assertEqual(self.second_target.read_text(), "")
                results = [part for message in self.journal_messages(session_id) for part in message["content"]
                           if part["type"] == "tool_result" and part["callId"] == "edit-once"]
                self.assertEqual(len(results), 1)

    async def test_resume_switches_between_live_turns_without_reconnecting(self):
        app = SosApp(str(self.socket))
        events = self.enterContext(patch.object(app, "handle_event", wraps=app.handle_event))
        async with app.run_test(size=(120, 45)) as pilot:
            saved = await self.save_other_session(app)
            websocket = app.client.websocket
            app.set_mode("slop")
            await self.submit(app, "Request a write")
            await self.until(lambda: app.permission_card is not None, "first approval")
            original = app.session_id
            permission_id = app.permission_card.permission_id
            started_at = app.request_started_at

            await app.client.send({"type": "session.attach", "sessionId": "0" * 32, "requestId": "missing-session"})
            self.assertEqual((await self.reply_to(events, "missing-session"))["type"], "request.failed")
            self.assertTrue(app.busy)
            self.assertEqual(app.session_id, original)
            self.assertEqual(app.permission_card.permission_id, permission_id)
            await self.submit(app, "Unsent follow-up in the original session")
            await self.until(lambda: app.queued_message is not None, "queued follow-up")

            await self.resume(app, pilot, saved)
            self.assertIs(app.client.websocket, websocket)
            self.assertFalse(app.busy)
            self.assertIsNone(app.permission_card)
            self.assertIsNone(app.queued_message)
            self.assertFalse(self.target.exists())
            self.assertIn("Saved reply", app.query_one(ResponseMarkdown)._markdown)

            app.set_mode("slop")
            await self.submit(app, "Request another write")
            await self.until(lambda: app.permission_card is not None, "second approval")
            second_id = app.permission_card.permission_id
            await self.resume(app, pilot, original)
            self.assertIs(app.client.websocket, websocket)
            self.assertTrue(app.busy)
            self.assertEqual(app.permission_card.permission_id, permission_id)
            self.assertAlmostEqual(app.request_started_at, started_at, delta=1)
            self.assertEqual(app.queued_message.text, "Unsent follow-up in the original session")
            drawer = app.query_one(HistoryActivity)
            tool = app.pending_tools["write-once"]

            # A late decision from the former attachment must not approve this one.
            await app.client.send({"type": "permission.reply", "permissionId": second_id,
                                   "decision": "yes", "requestId": "old-permission"})
            self.assertEqual((await self.reply_to(events, "old-permission"))["type"], "request.failed")
            self.assertFalse(self.target.exists())
            self.assertFalse(self.second_target.exists())

            app.permission_card.query_one("#permission-yes", Button).press()
            await self.until(lambda: not app.busy, "approved original turn completion")
            self.assertEqual(len([m for m in self.journal_messages(original) if m["role"] == "user"]), 2)
            self.assertIs(app.query_one(HistoryActivity), drawer)
            self.assertFalse(tool.result["isError"])
            self.assertEqual(self.target.read_text(), "approved once")
            self.assertFalse(any("turn_outcome" in message for message in self.journal_messages(saved)))

            # The internally created, now detached context is still managed at daemon shutdown.
            self.daemon.terminate()
            self.assertEqual(await asyncio.to_thread(self.daemon.wait, 5), 0)
            self.assertTrue(any(message.get("turn_outcome", {}).get("status") == "cancelled"
                                for message in self.journal_messages(saved)))
            self.assertFalse(self.second_target.exists())

    async def reply_to(self, events, request_id):
        def find():
            return next((call.args[0] for call in events.call_args_list if call.args[0].get("requestId") == request_id), None)

        await self.until(find, f"reply to {request_id}")
        return find()

    async def test_background_completion_is_unseen_until_resume(self):
        def unseen(session_id):
            info = self.root / "sessions" / session_id / "info.json"
            return json.loads(info.read_text()).get("unseenCompletion", False)

        app = SosApp(str(self.socket))
        async with app.run_test(size=(120, 45)) as pilot:
            saved = await self.save_other_session(app)
            self.assertFalse(unseen(saved))
            self.delay_generation = True
            await self.submit(app, "Finish after switching away")
            await self.until(lambda: app.session_id and self.provider_entered.is_set(), "accepted turn")
            running = app.session_id
            await self.submit(app, "Follow up")
            await self.until(lambda: app.queued_message is not None, "pending message")
            await self.submit(app, "while away")
            await self.until(lambda: app.queued_message.text.endswith("while away"), "combined message")
            await self.resume(app, pilot, saved)
            self.assertFalse(unseen(running))
            self.release_provider.set()
            await self.until(self.follow_up_entered.is_set, "detached follow-up")
            self.assertFalse(unseen(running))
            self.assertFalse(app.busy)
            self.assertIsNone(app.queued_message)
            self.assertEqual(len([m for m in self.journal_messages(saved) if m["role"] == "user"]), 1)
            self.release_follow_up.set()
            await self.until(lambda: unseen(running), "unseen background completion")
            await self.resume(app, pilot, running)
            await self.until(lambda: not unseen(running), "completion acknowledged")
            self.assertEqual(len([m for m in self.journal_messages(running) if m["role"] == "user"]), 2)
            self.assertIsNone(app.queued_message)

    async def test_failure_after_switching_away_is_restored_only_in_its_session(self):
        app = SosApp(str(self.socket))
        async with app.run_test(size=(120, 45)) as pilot:
            saved = await self.save_other_session(app)
            self.fail_generation = True
            await self.submit(app, "Fail after switching away")
            await self.until(lambda: app.session_id is not None and self.provider_entered.is_set(), "accepted turn")
            running = app.session_id
            await self.submit(app, "Recover this")
            await self.until(lambda: app.queued_message is not None, "pending message")
            await self.resume(app, pilot, saved)
            self.assertFalse(any("turn_outcome" in message for message in self.journal_messages(running)))
            self.release_provider.set()
            await self.until(lambda: any(message.get("turn_outcome", {}).get("status") == "failed"
                                         for message in self.journal_messages(running)), "journaled background failure")
            self.assertFalse(app.query(".generation-error"))
            await self.resume(app, pilot, running)
            self.assertFalse(app.busy)
            self.assertEqual(app.query_one(MessageInput).text, "Recover this")
            notice = app.query_one(".generation-error")
            self.assertIn("Execution error", str(notice.render()))
            self.assertIn("API error: invalid_request_error", str(notice.render()))
