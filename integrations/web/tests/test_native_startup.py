"""Native relay startup shares the TUI lock and never replaces an occupied path."""

import asyncio
import json
import os
from pathlib import Path
import tempfile
import unittest
import uuid

from aiohttp import ClientSession, WSServerHandshakeError, web
from aiohttp.test_utils import TestServer
from native_transport import NativeWebServer, ROOT


class NativeStartupTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory(prefix='ns-', dir=ROOT / 'build-ai')))
        # Leave room for the absolute worktree path in sockaddr_un.sun_path.
        self.sock = self.work / 's'
        self.env = dict(os.environ, HOME=str(self.work), XDG_STATE_HOME=str(self.work / 'state'),
                        XDG_DATA_HOME=str(self.work / 'data'), XDG_CONFIG_HOME=str(self.work / 'config'),
                        XDG_CACHE_HOME=str(self.work / 'cache'))
        self.http = ClientSession()
        self.addAsyncCleanup(self.http.close)

    async def server(self, name):
        server = NativeWebServer(self.work / name, self.sock, self.work, daemon=ROOT / 'build-ai/bin/sosd', env=self.env)
        self.addAsyncCleanup(server.cleanup)
        await server.start()
        return server

    async def connect(self, server):
        socket = await self.http.ws_connect(server.public_url + '/sos?client=' + str(uuid.uuid4()),
                                            headers={'Origin': server.public_url})
        self.assertEqual((await socket.receive_json(timeout=15))['type'], 'daemon.ready')
        return socket

    async def test_concurrent_relays_start_one_shared_daemon(self):
        first, second = await asyncio.gather(self.server('first'), self.server('second'))
        self.assertFalse(self.sock.exists())
        left, right = await asyncio.gather(self.connect(first), self.connect(second))
        try:
            self.assertEqual((self.work / 'state/sos/sosd.log').read_text().count('[sosd] Listening on'), 1)
            await left.send_json({'type': 'integration.close'})
            await left.receive(timeout=5)
            await right.send_json({'type': 'session.list', 'requestId': 'remaining'})
            self.assertEqual((await right.receive_json(timeout=5))['type'], 'session.listed')
            await right.send_json({'type': 'integration.close'})
            await right.receive(timeout=5)
            async with asyncio.timeout(10):
                while self.sock.exists():
                    await asyncio.sleep(.05)
        finally:
            await left.close()
            await right.close()

    async def test_new_conversation_reaches_every_open_web_client(self):
        async def until(tab, kind):
            while (event := await tab.receive_json())['type'] != kind:
                self.assertNotEqual(event['type'], 'request.failed', event)
            return event

        async def generate(request):
            return web.json_response({'choices': [{'message': {'content': 'Shared conversation'}, 'finish_reason': 'stop'}]})

        app = web.Application()
        app.router.add_post('/chat/completions', generate)
        provider = TestServer(app)
        await provider.start_server()
        self.addAsyncCleanup(provider.close)
        config = self.work / 'config/sos/config.json'
        config.parent.mkdir(parents=True)
        config.write_text(json.dumps({'provider': 'custom-test', 'model': 'mock', 'reasoning': 'none',
            'custom_providers': {'custom-test': {'name': 'Mock', 'base_url': str(provider.make_url('/')).rstrip('/')}}}))
        config.chmod(0o600)
        server = await self.server('web')
        tabs = [await self.connect(server) for _ in range(3)]
        try:
            await tabs[0].send_json({'type': 'message.send', 'text': 'Hello', 'requestId': 'first'})
            async with asyncio.timeout(10):
                created = await until(tabs[0], 'session.created')
                session_id = created['session']['id']
                for tab in tabs[1:]:
                    while (event := await tab.receive_json()).get('catalogChanged') is not True:
                        self.assertEqual(event['type'], 'sessions.changed')
                    self.assertEqual(event['type'], 'sessions.changed')
                    self.assertEqual([item['id'] for item in event['sessions']], [session_id])
                    self.assertEqual(event['activity'][session_id]['openedBy'], 'web')
                    await tab.send_json({'type': 'session.attach', 'sessionId': session_id, 'requestId': 'join'})
                await until(tabs[0], 'execution.completed')
                for tab in tabs[1:]:
                    attached = await until(tab, 'session.attached')
                    self.assertGreater(attached['info']['send_wait_ms'], 0)
                await tabs[0].send_json({'type': 'message.send', 'text': 'Follow up', 'requestId': 'next'})
                for tab in tabs[1:]:
                    accepted = await until(tab, 'message.accepted')
                    self.assertEqual(accepted['turnRequestId'], 'next')
                    self.assertNotIn('requestId', accepted)
                    await until(tab, 'execution.completed')
                await tabs[1].send_json({'type': 'message.send', 'text': 'Not yet', 'requestId': 'next'})
                self.assertEqual((await until(tabs[1], 'request.failed'))['code'], 'send_cooldown')
        finally:
            for tab in tabs:
                await tab.send_json({'type': 'integration.close'})
                await tab.close()

    async def test_regular_socket_path_is_never_deleted_or_overwritten(self):
        self.sock.write_text('Preserve this file')
        server = await self.server('occupied')
        with self.assertRaises(WSServerHandshakeError) as error:
            await self.connect(server)
        self.assertEqual(error.exception.status, 503)
        self.assertEqual(self.sock.read_text(), 'Preserve this file')
        self.assertFalse((self.work / 'state/sos/sosd.log').exists())
