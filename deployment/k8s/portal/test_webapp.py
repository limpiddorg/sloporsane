import asyncio
from contextlib import asynccontextmanager
import time
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch
import uuid

from webapp import ManagedWeb


class ManagedWebTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        with patch('webapp.ssl.create_default_context'):
            self.web = ManagedWeb()
        self.key = self.web.sign_in(time.time() + 3600)
        self.tab, self.page = str(uuid.uuid4()), str(uuid.uuid4())
        self.worker = SimpleNamespace(web_host='worker.test')
        self.connections = []
        self.closing = asyncio.Event()
        self.allow_close = asyncio.Event()
        self.addCleanup(self.allow_close.set)
        self.enterContext(patch('webapp.connect', self.upstream))

    @asynccontextmanager
    async def upstream(self, url, **kwargs):
        async def frames():
            yield 'ready'
            await asyncio.Event().wait()

        stream = AsyncMock()
        stream.__aiter__.side_effect = frames
        self.connections.append((url, stream))
        try:
            yield stream
        finally:
            self.closing.set()
            await self.allow_close.wait()

    def connect(self, attempt, *, tab=None, page=None):
        socket = AsyncMock()
        socket.inbox = asyncio.Queue()
        socket.receive.side_effect = socket.inbox.get
        ready = asyncio.Event()
        socket.send_text.side_effect = lambda text: ready.set()
        socket.ready = ready
        socket.task = asyncio.create_task(self.web.open(socket, self.key, tab or self.tab, self.worker,
                                                        page if page is not None else self.page, attempt))
        return socket

    async def test_only_newer_attempt_from_same_page_can_replace_even_at_capacity(self):
        self.enterContext(patch('webapp.MAX_CONNECTIONS', 1))
        logs = self.enterContext(self.assertLogs('uvicorn.error', 'INFO'))
        async with asyncio.timeout(3):
            old = self.connect(2)
            await old.ready.wait()
            identity, previous = next(iter(self.web.tabs[self.key].items()))
            for denied in [self.connect(1), self.connect(2), self.connect(3, page=str(uuid.uuid4())),
                           self.connect(0, page=''), self.connect(1, tab=str(uuid.uuid4()))]:
                await denied.task
                denied.accept.assert_not_awaited()
                denied.close.assert_awaited_once_with(code=1013)
            self.assertFalse(old.task.done())
            new = self.connect(3)
            await self.closing.wait()
            self.assertEqual(len(self.connections), 1)
            concurrent = self.connect(4)
            await concurrent.task
            concurrent.accept.assert_not_awaited()
            self.allow_close.set()
            await new.ready.wait()
            await old.task
            self.assertEqual(old.close.await_args.kwargs['code'], 1000)
            self.assertEqual(self.connections[0][0], self.connections[1][0])
            self.connections[0][1].send.assert_not_awaited()
            self.web.forget(self.key, identity, previous)
            self.assertIsNot(self.web.tabs[self.key][identity], previous)
            self.assertEqual(self.web.active, 1)
            await new.inbox.put({'type': 'websocket.disconnect', 'code': 1006})
            await new.task
            self.assertEqual(self.web.active, 0)
        output = '\n'.join(logs.output)
        self.assertIn('replaced by reconnect', output)
        self.assertIn('browser close code=1006', output)
        for value in (self.key, self.page, self.tab, identity):
            self.assertNotIn(value, output)

    async def test_replacement_does_not_wait_for_unresponsive_browser(self):
        async with asyncio.timeout(3):
            old = self.connect(1)
            await old.ready.wait()
            browser_closed = asyncio.Event()

            async def block_close(**kwargs):
                await browser_closed.wait()

            old.close.side_effect = block_close
            self.allow_close.set()
            new = self.connect(2)
            await new.ready.wait()
            self.assertFalse(old.task.done())
            browser_closed.set()
            await old.task
            self.assertEqual(self.web.active, 1)
            await new.inbox.put({'type': 'websocket.disconnect', 'code': 1000})
            await new.task

    async def test_logout_during_handoff_cannot_reopen_worker(self):
        async with asyncio.timeout(3):
            old = self.connect(1)
            await old.ready.wait()
            new = self.connect(2)
            await self.closing.wait()
            with patch('webapp.httpx.AsyncClient') as client:
                await self.web.revoke(self.key)
                client.return_value.__aenter__.return_value.post.assert_awaited_once()
            self.allow_close.set()
            await asyncio.gather(old.task, new.task)
            self.assertEqual(old.close.await_args.kwargs['code'], 4401)
            new.accept.assert_not_awaited()
            self.assertEqual(len(self.connections), 1)
            self.assertNotIn(self.key, self.web.tabs)
            self.assertEqual(self.web.active, 0)
