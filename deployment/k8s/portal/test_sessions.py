import asyncio
from contextlib import asynccontextmanager
import json
from pathlib import Path
import re
import tempfile
import time
import unittest
from unittest.mock import AsyncMock, Mock, patch
import uuid

from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from app import PASSWORDS, SESSION_COOKIE, create_app


URL = 'https://portal.example.test'
ORIGIN = {'Origin': URL}
WEEK = 7 * 86400


class PortalSessionTest(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (root / 'index.html').write_text('<html><head></head></html>')
        self.accounts = root / 'accounts.json'
        self.accounts.write_text(json.dumps({'alice': PASSWORDS.hash('test')}))
        self.settings = {'PORTAL_URL': URL, 'SESSION_KEY': 's' * 32, 'WEB_IMAGE': 'web',
                         'LOCAL_ACCOUNTS_FILE': str(self.accounts), 'SESSION_DB_PATH': str(root / 'sessions.db')}
        self.manager = Mock()
        worker = self.manager.worker.return_value
        worker.web_host = 'worker.test'
        worker.web_status.return_value = 'Ready'
        worker.endpoint, worker.name = 'wss://worker.test', 'worker'
        worker.tokens.return_value = []
        worker.details.return_value = dict(vm_status='Ready', status='Ready', image='daemon', images=[],
                                           volume='Present', reset_pending=False, runtime=None, memory_limit=None,
                                           memory_used=None, disk_capacity=None)
        self.enterContext(patch('app.ASSETS', root))
        self.now = self.enterContext(patch('time.time', return_value=int(time.time())))

    def client(self, **overrides):
        with patch('webapp.ssl.create_default_context'):
            app = create_app(self.settings | overrides, self.manager)
        return self.enterContext(TestClient(app, base_url=URL, follow_redirects=False))

    def login(self, browser, seconds=WEEK):
        response = browser.post('/api/auth/login', headers=ORIGIN, data={'username': 'Alice', 'password': 'test'})
        self.assertEqual(response.status_code, 204)
        cookie = response.headers['set-cookie'].lower()
        for flag in ('__host-sos=', 'path=/', 'secure', 'httponly', 'samesite=lax', f'max-age={seconds};'):
            self.assertIn(flag, cookie)
        self.assertNotIn('domain=', cookie)
        return self.cookie(browser)

    def cookie(self, browser):
        return {'Cookie': f'{SESSION_COOKIE}={browser.cookies[SESSION_COOKIE]}'}

    def test_password_renewal_survives_restart_then_expires_even_with_polls(self):
        browser = self.client()
        self.login(browser)
        self.now.return_value += WEEK - 1
        dashboard = browser.get('/api/daemon')
        self.assertEqual(dashboard.json()['session_duration'], WEEK)
        self.assertIn(f'Max-Age={WEEK};', dashboard.headers['set-cookie'])
        renewed = self.cookie(browser)
        self.now.return_value += WEEK - 1
        restarted = self.client()
        poll = restarted.get('/api/daemon', headers=renewed | {'X-SOS-Poll': '1'})
        self.assertEqual(poll.json()['account'], 'alice')
        self.assertNotIn('set-cookie', poll.headers)
        self.now.return_value += 1
        self.assertEqual(restarted.get('/api/daemon', headers=renewed).status_code, 401)
        self.assertEqual(restarted.get('/webapp/', headers=renewed).headers['location'], '/?open=webapp')

    def test_webapp_activity_renews_custom_window_without_dashboard(self):
        seconds = 30 * 86400
        browser = self.client(SESSION_DURATION_SECONDS=str(seconds))
        self.login(browser, seconds)
        page = browser.get('/webapp/').text
        self.assertIn('src="/session.js"', page)
        csrf = re.search('name="sos-session" content="([^"]+)"', page)[1]
        binding = re.search('name="sos-managed" content="([^"]+)"', page)[1]
        self.now.return_value += seconds - 1
        for headers in (ORIGIN, {'X-SOS-CSRF': csrf, 'Origin': 'https://other.test'}):
            self.assertEqual(browser.post('/api/auth/renew', headers=headers).status_code, 403)
        response = browser.post('/api/auth/renew', headers=ORIGIN | {'X-SOS-CSRF': csrf})
        self.assertEqual(response.status_code, 204)
        self.assertIn(f'Max-Age={seconds};', response.headers['set-cookie'])
        cookie = self.cookie(browser)
        self.now.return_value += seconds - 1
        restarted = self.client(SESSION_DURATION_SECONDS=str(seconds))
        self.assertIn(binding, restarted.get('/webapp/', headers=cookie).text)
        self.now.return_value += seconds
        stale = self.cookie(restarted)
        self.assertEqual(restarted.post('/api/auth/renew', headers=stale | ORIGIN | {'X-SOS-CSRF': csrf}).status_code, 401)

    def test_logout_revokes_all_tabs_and_old_cookies_but_not_another_login(self):
        browser = self.client()
        old = self.login(browser)
        csrf = browser.get('/api/daemon').json()['csrf']
        binding = re.search('name="sos-managed" content="([^"]+)"', browser.get('/webapp/').text)[1]
        other = self.client()
        independent = self.login(other)
        self.assertEqual(browser.post('/actions/logout', data={'csrf': 'wrong'}).status_code, 403)

        @asynccontextmanager
        async def upstream(*args, **kwargs):
            async def frames():
                yield 'ready'
                await asyncio.Event().wait()
            stream = AsyncMock()
            stream.__aiter__.side_effect = frames
            yield stream

        def connect(client):
            return client.websocket_connect(f'wss://portal.example.test/webapp/ws?client={uuid.uuid4()}&view={binding}',
                                            headers=ORIGIN)

        with self.assertRaises(WebSocketDisconnect), connect(other):
            self.fail('Accepted a view from a different login')
        with patch('webapp.connect', upstream), patch('webapp.httpx.AsyncClient') as release:
            with connect(browser) as first, connect(browser) as second:
                for tab in (first, second):
                    self.assertEqual(tab.receive_text(), 'ready')
                self.now.return_value += WEEK - 1
                self.assertEqual(browser.post('/api/auth/renew', headers=ORIGIN | {'X-SOS-CSRF': csrf}).status_code, 204)
                fresh = self.cookie(browser)
                self.assertEqual(browser.post('/actions/logout', data={'csrf': csrf}).status_code, 204)
                self.assertNotIn(SESSION_COOKIE, browser.cookies)
                for tab in (first, second):
                    self.assertEqual(tab.receive()['code'], 4401)
                self.assertEqual(release.return_value.__aenter__.return_value.post.await_count, 2)
        restarted = self.client()
        for cookie in (old, fresh):
            self.assertEqual(restarted.get('/api/daemon', headers=cookie).status_code, 401)
        self.assertEqual(restarted.get('/api/daemon', headers=independent).status_code, 200)

    def test_without_managed_web_checks_accounts_and_revokes_after_restart(self):
        browser = self.client(WEB_IMAGE='', SESSION_DURATION_SECONDS='60')
        cookie = self.login(browser, 60)
        csrf = browser.get('/api/daemon').json()['csrf']
        self.accounts.write_text(json.dumps({'bob': PASSWORDS.hash('other')}))
        self.assertEqual(self.client(WEB_IMAGE='').get('/api/daemon', headers=cookie).status_code, 401)
        self.assertEqual(browser.post('/actions/logout', data={'csrf': csrf}).status_code, 204)
        self.accounts.write_text(json.dumps({'alice': PASSWORDS.hash('test')}))
        self.assertEqual(self.client(WEB_IMAGE='').get('/api/daemon', headers=cookie).status_code, 401)

    def test_oidc_stays_fixed_at_one_hour(self):
        issuer = 'https://identity.test'
        with patch('app.OAuth') as oauth:
            oauth.return_value.register.return_value.authorize_access_token = AsyncMock(return_value={'userinfo': {
                'iss': issuer, 'email_verified': True, 'email': 'alice@example.test', 'sub': 'subject'}})
            browser = self.client(OIDC_ISSUER=issuer, OIDC_CLIENT_ID='test', OIDC_CLIENT_SECRET='test',
                                  ALLOWED_EMAILS='alice@example.test')
        response = browser.get('/oidc/callback')
        self.assertEqual(response.status_code, 303)
        self.assertIn('Max-Age=3600;', response.headers['set-cookie'])
        self.now.return_value += 3599
        self.assertNotIn('sos-session', browser.get('/webapp/').text)
        self.assertIsNone(browser.get('/api/daemon').json()['session_duration'])
        self.now.return_value += 1
        self.assertEqual(browser.get('/api/daemon').status_code, 401)

    def test_invalid_configuration_fails_at_startup(self):
        for value in ('0', '-1', '1d', '', '34560001'):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, 'SESSION_DURATION_SECONDS'):
                self.client(SESSION_DURATION_SECONDS=value)
