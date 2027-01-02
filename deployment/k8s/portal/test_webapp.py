import asyncio
from contextlib import asynccontextmanager
import json
from pathlib import Path
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch
import uuid

from fastapi.testclient import TestClient
import httpx

from app import PASSWORDS, create_app
from sessions import PortalSessions
from webapp import ManagedWeb


class WebReleaseTest(unittest.TestCase):
    path = '/webapp/releases/latest'
    url = 'https://portal.example.test'

    def setUp(self):
        self.upstream = self.enterContext(patch.object(httpx.AsyncHTTPTransport, 'handle_async_request'))
        self.manager = Mock()
        directory = self.enterContext(tempfile.TemporaryDirectory())
        accounts = Path(directory) / 'accounts.json'
        accounts.write_text(json.dumps({'alice': PASSWORDS.hash('test')}))
        self.settings = {'PORTAL_URL': self.url, 'SESSION_KEY': 's' * 32, 'WEB_IMAGE': 'test',
                         'LOCAL_ACCOUNTS_FILE': str(accounts)}

    def client(self):
        with patch('webapp.ssl.create_default_context'):
            app = create_app(self.settings, self.manager)
        return self.enterContext(TestClient(app, base_url=self.url))

    def login(self, client):
        response = client.post('/api/auth/login', headers={'Origin': self.url},
                               data={'username': 'alice', 'password': 'test'})
        self.assertEqual(response.status_code, 204)

    def test_only_authenticated_users_can_read_cached_version(self):
        client = self.client()
        self.assertEqual(client.get(self.path).status_code, 401)
        self.upstream.assert_not_awaited()
        self.login(client)
        self.upstream.return_value = httpx.Response(200, json={'version': 'v1.2.3', 'url': 'ignored'})
        for _ in range(2):
            response = client.get(self.path)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.json(), {'version': 'v1.2.3'})
        self.upstream.assert_awaited_once()
        request, = self.upstream.await_args.args
        self.assertEqual(str(request.url), 'https://limpidd.com/api/releases/latest')
        self.assertNotIn('cookie', request.headers)
        self.assertFalse(self.manager.worker.return_value.mock_calls)
        client.cookies.clear()
        self.assertEqual(client.get(self.path).status_code, 401)

    def test_unavailable_or_invalid_release_is_silent(self):
        for result in (httpx.ConnectError('offline'), TimeoutError(), httpx.Response(503),
                       httpx.Response(200, content='not JSON'), httpx.Response(200, json={'version': 'v1.2.3-rc'}),
                       httpx.Response(200, json={'version': 'v1.2.3', 'padding': ' ' * 16_384})):
            with self.subTest(result=result):
                client = self.client()
                self.login(client)
                self.upstream.side_effect = [result]
                response = client.get(self.path)
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.json(), {})


class WebAssetsTest(unittest.TestCase):
    def test_video_worker_uses_the_same_session_and_host_as_web_assets(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        accounts = root / 'accounts.json'
        accounts.write_text(json.dumps({'alice': PASSWORDS.hash('test')}))
        url = 'https://portal.example.test:8443'
        settings = {'PORTAL_URL': url, 'SESSION_KEY': 's' * 32, 'LOCAL_ACCOUNTS_FILE': str(accounts), 'WEB_IMAGE': 'web'}
        manager = Mock()
        manager.worker.return_value.web_status.return_value = 'Ready'
        with patch('webapp.ssl.create_default_context'):
            app = create_app(settings, manager)
        client = self.enterContext(TestClient(app, base_url=url, follow_redirects=False))
        self.enterContext(patch('app.ASSETS', root))
        (root / 'index.html').write_text('<head></head>')
        (root / 'assets').mkdir()
        (root / 'assets/app.js').write_text('start();')
        script = root / 'sos-video.js'
        script.write_text('self.skipWaiting();')

        for path in ('/assets/app.js', '/sos-video.js'):
            self.assertEqual(client.get(path).status_code, 401)
        login = client.post('/api/auth/login', headers={'Origin': url}, data={'username': 'alice', 'password': 'test'})
        self.assertEqual(login.status_code, 204)
        self.assertIn('sos-managed', client.get('/webapp/').text)
        self.assertEqual(client.get('/assets/app.js').text, 'start();')
        response = client.get('/sos-video.js')
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.content, script.read_bytes())
        self.assertIn(response.headers['content-type'].split(';')[0], ('text/javascript', 'application/javascript'))
        self.assertEqual(client.get('/sos-video.js', headers={'Host': 'portal.example.test'}).status_code, 404)
        self.assertEqual(client.get('/index.html').status_code, 404)
        script.unlink()
        self.assertEqual(client.get('/sos-video.js').status_code, 404)
        script.symlink_to(root / 'assets/app.js')
        self.assertEqual(client.get('/sos-video.js').status_code, 404)


class ManagedWebTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.sessions = PortalSessions(':memory:')
        self.addCleanup(self.sessions.db.close)
        with patch('webapp.ssl.create_default_context'):
            self.web = ManagedWeb(self.sessions)
        self.key = self.sessions.sign_in(time.time() + 3600)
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

    async def test_private_commands_cannot_use_browser_mtls_proxy(self):
        frames = [json.dumps({'type': f'{prefix}.{name}', 'requestId': 'private', 'key': 'not-for-logs'})
                  for prefix in ('crewmate', 'navigator') for name in ('webhookProfile', 'ingest')]
        frames.extend([
            r'{"ty\u0070e":"crewmate.\u0077ebhookProfile"}',
            r'{"type":"navigator.\u0069ngest"}',
            r'{"type":"session.list","\u0074ype":"crewmate.webhookProfile"}',
            r'{"type":"crewmate.webhookProfile","type":"session.list"}',
            '\ufeff{"type":"crewmate.webhookProfile"}',
            r'{"type":"crewmate.webhookProfile\u0000"}',
            r'{"type":"crewmate.\u200bwebhookProfile"}',
            '{"type":["crewmate.webhookProfile"]}', '[]', '{}', 'not json',
        ])
        for text in frames:
            with self.subTest(text=text):
                socket, worker = AsyncMock(), AsyncMock()
                socket.receive.side_effect = [{'type': 'websocket.receive', 'text': text}]
                with self.assertRaisesRegex(ValueError, '^Invalid browser command$'):
                    await self.web.from_browser(socket, worker)
                worker.send.assert_not_awaited()

    async def test_browser_can_still_send_text_and_normal_crewmate_commands_unchanged(self):
        frames = [r'{"type":"crewmate.list","requestId":"list"}',
                  '{"type":"message.send","text":"café crewmate.webhookProfile"}',
                  r'{"type":"integration.close","reason":"unload"}']
        socket, worker = AsyncMock(), AsyncMock()
        socket.receive.side_effect = [{'type': 'websocket.receive', 'text': text} for text in frames + ['{}']]
        with self.assertRaises(ValueError):
            await self.web.from_browser(socket, worker)
        self.assertEqual([call.args[0] for call in worker.send.await_args_list], frames)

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

    async def test_renewal_moves_live_deadlines_then_inactivity_closes_both_tabs(self):
        self.allow_close.set()
        start = self.sessions.expiry(self.key) - 3600
        loop = asyncio.get_running_loop()
        async with asyncio.timeout(3):
            with patch('time.time', return_value=start) as now, patch('webapp.httpx.AsyncClient'):
                tabs = [self.connect(1), self.connect(1, tab=str(uuid.uuid4()))]
                await asyncio.gather(*(tab.ready.wait() for tab in tabs))
                now.return_value += 3599
                self.sessions.renew(self.key, 7 * 86400)
                self.sessions.reschedule(self.key)
                for timer in self.sessions.sockets[self.key]:
                    self.assertAlmostEqual(timer.when() - loop.time(), 7 * 86400, delta=1)
                now.return_value += 7 * 86400
                self.assertIsNone(self.sessions.renew(self.key, 7 * 86400))
                self.sessions.reschedule(self.key)
                await asyncio.gather(*(tab.task for tab in tabs))
                for tab in tabs:
                    self.assertEqual(tab.close.await_args.kwargs['code'], 4401)
                self.assertNotIn(self.key, self.sessions.sockets)
                self.assertNotIn(self.key, self.web.tabs)

    async def test_logout_during_handoff_cannot_reopen_worker(self):
        async with asyncio.timeout(3):
            old = self.connect(1)
            await old.ready.wait()
            new = self.connect(2)
            await self.closing.wait()
            with patch('webapp.httpx.AsyncClient') as client:
                self.sessions.revoke(self.key)
                self.sessions.reschedule(self.key)
                await self.web.release_tabs(self.key)
                client.return_value.__aenter__.return_value.post.assert_awaited_once()
            self.allow_close.set()
            await asyncio.gather(old.task, new.task)
            self.assertEqual(old.close.await_args.kwargs['code'], 4401)
            new.accept.assert_not_awaited()
            self.assertEqual(len(self.connections), 1)
            self.assertNotIn(self.key, self.web.tabs)
            self.assertEqual(self.web.active, 0)
