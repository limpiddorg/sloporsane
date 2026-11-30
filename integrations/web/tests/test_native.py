"""Real aiohttp lifecycle/validation checks for the headless browser protocol."""

import asyncio
import json
from pathlib import Path
import unittest
from unittest.mock import patch

from aiohttp import web, WSMsgType, WSServerHandshakeError
from aiohttp.test_utils import TestClient, TestServer

from sos_web.native import install_native_routes
from sos_web.protocol import decode_request, parse_request, MAX_REQUEST_BYTES


def action(number, name, **data):
    return {"v": 1, "id": number, "type": "action", "action": name, "data": data}


class ProtocolTest(unittest.TestCase):
    def test_envelopes_reject_extra_fields_and_non_navigation_content(self):
        self.assertEqual(parse_request(action(1, "select_item", step=1)).action, "select_item")
        invalid = [None, [], {}, dict(action(1, "new_session"), v=True), action(True, "new_session"),
                   action(1, "send", text="private"), action(1, "new_session", files=["private"]),
                   dict(action(1, "new_session"), token="secret"), action(1, "set_review", open=1),
                   action(1, "select_version", version=False), action(1, "select_item", step=1.0),
                   {"v": 1, "id": 1, "type": "directory", "snapshot": "s", "path": "../src", "show_all": False},
                   {"v": 1, "id": 1, "type": "directory", "snapshot": "s", "path": "/src", "show_all": False}]
        for request in invalid:
            with self.subTest(request=request), self.assertRaises(ValueError):
                parse_request(request)
        for text in ('{"id":1,"id":2}', '{"value":NaN}', "x" * (MAX_REQUEST_BYTES + 1), "é" * MAX_REQUEST_BYTES):
            with self.assertRaises(ValueError):
                decode_request(text)


class NativeTransportTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = web.Application()
        self.host = install_native_routes(self.app, "http://127.0.0.1:1")
        self.client = TestClient(TestServer(self.app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.host.origin = str(self.client.make_url("/")).rstrip("/")
        self.guards = []
        for name in ("subprocess.Popen", "os.system", "asyncio.create_subprocess_exec", "asyncio.create_subprocess_shell",
                     "sos_web.server.PreviewService.start", "sos_tui.app.SosApp.__init__", "sos_web.client.PreviewClient.send"):
            self.guards.append(self.enterContext(patch(name, side_effect=AssertionError("No live host or execution"))))
        for name in ("read_text", "read_bytes", "iterdir"):
            self.guards.append(self.enterContext(patch.object(Path, name, side_effect=AssertionError("No checkout reads"))))

    async def asyncTearDown(self):
        for guard in self.guards:
            guard.assert_not_called()

    async def connect(self):
        socket = await self.client.ws_connect("/native/ws", headers={"Origin": self.host.origin})
        self.addAsyncCleanup(socket.close)
        initial = await socket.receive_json(timeout=2)
        self.assertEqual((initial["type"], initial["v"], initial["id"], initial["revision"]), ("state", 1, None, 0))
        self.assertEqual(len(initial["state"]["sessions"]), 12)
        return socket, initial

    async def reply(self, socket, envelope):
        await socket.send_json(envelope)
        return await socket.receive_json(timeout=2)

    async def drained(self):
        async with asyncio.timeout(2):
            while self.host.connections:
                await asyncio.sleep(.01)

    async def test_correlated_navigation_lazy_details_and_directories(self):
        socket, initial = await self.connect()
        activity = next(item for item in initial["state"]["messages"] if item["role"] == "activity")
        self.assertNotIn("Start with the existing behavior", json.dumps(initial))
        detail = await self.reply(socket, {"v": 1, "id": 1, "type": "detail", "detail": activity["detail"]["id"]})
        self.assertEqual((detail["type"], detail["id"], detail["revision"]), ("detail", 1, 0))
        self.assertIn("Start with the existing behavior", json.dumps(detail))
        changed = await self.reply(socket, action(2, "navigate", fragment="#session=sane-corrections&tab=implement&version=1&step=1&substep=1&diff=2"))
        self.assertEqual((changed["id"], changed["revision"]), (2, 1))
        self.assertTrue(changed["state"]["implementation"]["archive"])
        snapshot = changed["state"]["implementation"]["changes"]["snapshot"]
        directory = await self.reply(socket, {"v": 1, "id": 3, "type": "directory", "snapshot": snapshot, "path": "src", "show_all": False})
        self.assertEqual((directory["type"], directory["id"], directory["revision"]), ("directory", 3, 1))
        self.assertEqual(directory["directory"]["entries"][0]["name"], "search.py")
        unavailable = await self.reply(socket, action(4, "unavailable", action="validate"))
        self.assertEqual(unavailable["state"], changed["state"])
        self.assertEqual(unavailable["revision"], 1)
        self.assertIn("Preview only", unavailable["feedback"])

    async def test_invalid_and_repeated_requests_do_not_mutate_or_echo_drafts(self):
        socket, initial = await self.connect()
        controller = next(iter(self.host.connections.values()))
        invalid = [action(1, "navigate", fragment="#session=unknown"), action(2, "new_session", draft="private sentinel"),
                   action(3, "select_version", version=True), {"v": 1, "id": 4, "type": "detail", "detail": "other-session"}]
        for request in invalid:
            response = await self.reply(socket, request)
            self.assertEqual(response["type"], "error")
            self.assertEqual(response["id"], request["id"])
            self.assertNotIn("private sentinel", json.dumps(response))
            self.assertEqual(controller.snapshot(), initial["state"])
        new = await self.reply(socket, action(5, "new_session"))
        repeated = await self.reply(socket, action(5, "new_session"))
        self.assertEqual(repeated["type"], "error")
        self.assertEqual(controller.snapshot(), new["state"])
        await socket.send_str('{"id":6,"id":7}')
        self.assertEqual((await socket.receive_json(timeout=2))["type"], "error")
        self.assertEqual(controller.snapshot(), new["state"])

    async def test_connections_are_isolated_and_clear_on_disconnect(self):
        first, _ = await self.connect()
        first_controller = next(iter(self.host.connections.values()))
        second, initial = await self.connect()
        await self.reply(first, action(1, "new_session"))
        current = await self.reply(second, action(1, "select_session", session="overview"))
        self.assertEqual(current["state"], initial["state"])
        self.assertEqual(len(self.host.connections), 2)
        await first.close()
        await second.close()
        await self.drained()
        self.assertFalse(first_controller.sessions)
        self.assertFalse(first_controller.views)
        self.assertFalse(first_controller.details)
        fresh, hello = await self.connect()
        self.assertEqual(hello["state"], initial["state"])
        await fresh.close()

    async def test_foreign_missing_null_origins_query_and_capacity_are_rejected(self):
        for origin in (None, "null", "https://example.com", "http://127.0.0.1:1"):
            with self.assertRaises(WSServerHandshakeError) as error:
                await self.client.ws_connect("/native/ws", headers={"Origin": origin} if origin else {})
            self.assertEqual(error.exception.status, 403)
        with self.assertRaises(WSServerHandshakeError) as error:
            await self.client.ws_connect("/native/ws?command=run", headers={"Origin": self.host.origin})
        self.assertEqual(error.exception.status, 400)
        with patch("sos_web.native.MAX_CONNECTIONS", 0), self.assertRaises(WSServerHandshakeError) as error:
            await self.client.ws_connect("/native/ws", headers={"Origin": self.host.origin})
        self.assertEqual(error.exception.status, 503)
        self.assertFalse(self.host.connections)

    async def test_binary_and_oversized_frames_close_the_connection(self):
        socket, _ = await self.connect()
        await socket.send_bytes(b"attachment bytes are forbidden")
        self.assertEqual((await socket.receive(timeout=2)).type, WSMsgType.CLOSE)
        self.assertEqual(socket.close_code, 1003)
        await self.drained()
        socket, _ = await self.connect()
        await socket.send_str("x" * (MAX_REQUEST_BYTES + 1))
        await socket.receive(timeout=2)
        self.assertEqual(socket.close_code, 1009)
        await self.drained()

    async def test_server_shutdown_closes_connections_and_releases_state(self):
        socket, _ = await self.connect()
        controller = next(iter(self.host.connections.values()))
        shutdown = asyncio.create_task(self.host.shutdown(self.app))
        self.assertEqual((await socket.receive(timeout=2)).type, WSMsgType.CLOSE)
        await asyncio.wait_for(shutdown, 2)
        await self.drained()
        self.assertFalse(controller.sessions)

    async def test_deferred_syntax_is_correlated_and_snapshot_scoped(self):
        socket, _ = await self.connect()
        current = await self.reply(socket, action(1, 'select_session', session='sane-corrections'))
        diff = current['state']['implementation']['diff']
        key = diff['syntax']
        syntax = await self.reply(socket, {'v': 1, 'id': 2, 'type': 'syntax', 'syntax': key})
        self.assertEqual((syntax['type'], syntax['id'], syntax['revision']), ('syntax', 2, 1))
        self.assertEqual([''.join(span['text'] for span in line) for line in syntax['lines']], [row['text'] for row in diff['rows']])
        await self.reply(socket, action(3, 'select_version', version=1))
        stale = await self.reply(socket, {'v': 1, 'id': 4, 'type': 'syntax', 'syntax': key})
        self.assertEqual(stale['type'], 'error')
        controller = next(iter(self.host.connections.values()))
        await socket.close()
        await self.drained()
        self.assertFalse(controller.syntax_sources)

    async def test_native_page_without_build_has_explicit_feedback(self):
        response = await self.client.get("/native/")
        self.assertEqual(response.status, 503)
        self.assertIn("Build the native development entry", await response.text())
