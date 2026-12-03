"""Native relay startup shares the TUI lock and never replaces an occupied path."""

import asyncio
import os
from pathlib import Path
import tempfile
import unittest
import uuid

from aiohttp import ClientSession, WSServerHandshakeError
from native_transport import NativeWebServer, ROOT


class NativeStartupTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory(prefix='ns-', dir=ROOT / 'build-ai')))
        self.sock = self.work / 's.sock'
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

    async def test_regular_socket_path_is_never_deleted_or_overwritten(self):
        self.sock.write_text('Preserve this file')
        server = await self.server('occupied')
        with self.assertRaises(WSServerHandshakeError) as error:
            await self.connect(server)
        self.assertEqual(error.exception.status, 503)
        self.assertEqual(self.sock.read_text(), 'Preserve this file')
        self.assertFalse((self.work / 'state/sos/sosd.log').exists())
