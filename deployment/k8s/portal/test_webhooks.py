import asyncio
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager, closing
import hmac
import json
import logging
from pathlib import Path
import sqlite3
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock, patch
import uuid

from fastapi.testclient import TestClient

from app import NATIVE_ISSUER, PASSWORDS, create_app
from hook_inbox import Inbox
from workloads import Workloads


URL = 'https://portal.example.test'
PUBLIC = 'opaque-public-route-01'
SLACK = {'kind': 'slack', 'name': 'support', 'secret': 's' * 32, 'team': 'T1', 'app': 'A1',
         'channels': ['C1'], 'senders': ['U1'], 'botUser': 'UBOT'}
GENERIC = {'kind': 'json', 'name': 'builds', 'secret': 'j' * 32, 'conversations': ['release'], 'senders': ['ci']}
HOOK = {'publicId': PUBLIC, 'crewmateId': 'review', 'sources': [SLACK, GENERIC]}
ACCOUNT = {'method': 'password', 'subject': 'alice', 'workerKey': 'c' * 64, 'hooks': [HOOK]}
EVENT = {'type': 'event_callback', 'team_id': 'T1', 'api_app_id': 'A1', 'event_id': 'Ev1', 'token': 'discard-me',
         'event': {'type': 'app_mention', 'user': 'U1', 'channel': 'C1', 'ts': '123.001', 'text': 'café'}}
JOB = {'eventId': 'Ev1', 'conversationId': 'release', 'sender': 'ci', 'text': 'done'}


def signed(event, source=SLACK, *, age=0, secret=None):
    stamp = str(int(time.time()) - age)
    raw = json.dumps(event, indent=1, ensure_ascii=False).encode()
    slack = source['kind'] == 'slack'
    version = 'v0' if slack else 'v1'
    digest = hmac.new((secret or source['secret']).encode(), f'{version}:{stamp}:'.encode() + raw, 'sha256').hexdigest()
    headers = {'Content-Type': 'application/json; charset=utf-8',
               'X-Slack-Request-Timestamp' if slack else 'X-SOS-Timestamp': stamp,
               'X-Slack-Signature' if slack else 'X-SOS-Signature': version + '=' + digest}
    return {'headers': headers, 'content': raw}


class WebhooksTest(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (root / 'accounts').write_text(json.dumps({'alice': '$argon2id$unused', 'bob': '$argon2id$unused'}))
        self.db = root / 'webhooks.sqlite'
        self.path = '/hooks/' + PUBLIC
        self.config = root / 'hooks.json'
        self.settings = {'PORTAL_URL': URL, 'SESSION_KEY': 'k' * 32, 'LOCAL_ACCOUNTS_FILE': str(root / 'accounts'),
                         'RELEASE_NAME': 'test', 'POD_NAMESPACE': 'sos', 'DAEMON_DOMAIN': 'workers.test',
                         'KUBEVIRT_CONFIG': '{}', 'CLUSTER_DOMAIN': 'cluster.local', 'WEB_IMAGE': 'web',
                         'WEBHOOKS_FILE': str(self.config), 'SESSION_DB_PATH': str(root / 'sessions.sqlite')}
        self.manager = Workloads(self.settings, Mock(), Mock())
        self.worker = self.manager.worker(NATIVE_ISSUER, 'alice')
        self.tls = self.enterContext(patch('webapp.ssl.create_default_context')).return_value
        self.transport = self.enterContext(patch('webapp.connect', side_effect=OSError))

    def app(self, accounts=None):
        self.config.write_text(json.dumps(accounts or [ACCOUNT]))
        return create_app(self.settings, self.manager)

    def records(self):
        with closing(sqlite3.connect(self.db)) as db:
            return db.execute('SELECT scope, message, attempts FROM inbox ORDER BY rowid').fetchall()

    def test_optional_secret_and_configuration_isolation(self):
        path = self.settings.pop('WEBHOOKS_FILE')
        with TestClient(self.app(), base_url=URL) as client:
            self.assertEqual(client.post(self.path, **signed(EVENT)).status_code, 404)
        self.settings['WEBHOOKS_FILE'] = path
        for invalid in [dict(ACCOUNT, subject='unknown'), dict(ACCOUNT, workerKey='x' * 64),
                        dict(ACCOUNT, hooks=[HOOK, dict(HOOK, publicId='x' * 22)]),
                        dict(ACCOUNT, hooks=[dict(HOOK, sources=[SLACK, dict(GENERIC, secret=SLACK['secret'])])]),
                        dict(ACCOUNT, hooks=[dict(HOOK, sources=[SLACK, dict(GENERIC, name=SLACK['name'])])]),
                        dict(ACCOUNT, hooks=[dict(HOOK, sources=[dict(SLACK, senders=[])])])]:
            with self.assertRaisesRegex(ValueError, '^Invalid webhook configuration or duplicate binding$'):
                self.app([invalid])
        bob = dict(ACCOUNT, subject='bob', hooks=[dict(HOOK, publicId='b' * 22,
                   sources=[dict(GENERIC, secret='b' * 32)])])
        with self.assertRaises(ValueError):
            self.app([ACCOUNT, bob])
        with TestClient(self.app([ACCOUNT, dict(bob, workerKey='d' * 64)]), base_url=URL) as client:
            self.assertEqual(client.post('/hooks/' + 'b' * 22, **signed(JOB, GENERIC)).status_code, 401)
            self.assertEqual(client.post(self.path, **signed(JOB, GENERIC, secret='b' * 32)).status_code, 401)

    def test_https_ingress_without_login_uses_oidc_subject_not_browser_or_email(self):
        issuer = 'https://issuer.example.test'
        self.settings.update(OIDC_ISSUER=issuer + '/', ALLOWED_EMAILS='test@example.test',
                             OIDC_CLIENT_ID='portal', OIDC_CLIENT_SECRET='unused')
        account = dict(ACCOUNT, method='oidc', email='test@example.test')
        with self.assertRaises(ValueError):
            self.app([dict(account, email='not-allowed@example.test')])
        worker = self.manager.worker(issuer, account['subject'])
        self.assertNotEqual(worker.name, self.worker.name)
        Path(self.settings['LOCAL_ACCOUNTS_FILE']).write_text(json.dumps({'alice': PASSWORDS.hash('test')}))
        with TestClient(self.app([account]), base_url=URL) as client:
            self.assertEqual(client.get('/api/daemon').status_code, 401)
            params = signed(JOB, GENERIC)
            params['headers']['X-Forwarded-Proto'] = 'https'
            self.assertEqual(client.post('http://wrong.example.test' + self.path, **params).status_code, 400)
            response = client.post('http://portal.example.test' + self.path, **params)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.headers['cache-control'], 'no-store')
            self.assertNotIn('set-cookie', response.headers)
            self.assertEqual(client.get('/api/daemon').status_code, 401)
            # A local portal login with exactly the same subject confers no webhook rights.
            login = client.post('/api/auth/login', headers={'Origin': URL}, data={'username': 'alice', 'password': 'test'})
            self.assertEqual(login.status_code, 204)
            self.assertEqual(client.post(self.path, json=EVENT).status_code, 401)
            self.assertEqual(client.post(self.path, **signed(EVENT)).status_code, 200)
            self.assertEqual([json.loads(scope)[0] for scope, _, _ in self.records()], [worker.name, worker.name])
        self.assertFalse(self.manager.apps.mock_calls)
        self.assertFalse(self.manager.core.mock_calls)

    def test_slack_challenge_integrity_and_filters(self):
        challenge = {'type': 'url_verification', 'challenge': 'answer'}
        with TestClient(self.app(), base_url=URL) as client:
            self.assertEqual(client.get(self.path).status_code, 405)
            self.assertEqual(client.post(self.path + '?account=bob', **signed(EVENT)).status_code, 404)
            self.assertEqual(client.post('http://portal.example.test' + self.path, **signed(EVENT)).status_code, 400)
            self.assertEqual(client.post(self.path, **signed(challenge)).text, 'answer')
            tampered = signed(challenge)
            tampered['content'] += b' '
            for params in [tampered, signed(challenge, secret='wrong'), signed(EVENT, age=301), signed(EVENT, age=-310)]:
                self.assertEqual(client.post(self.path, **params).status_code, 401)
            for change in [{'bot_id': 'B1'}, {'user': 'UBOT'}, {'subtype': 'message_changed'}, {'type': 'reaction_added'}]:
                ignored = dict(EVENT, event=dict(EVENT['event'], **change))
                self.assertEqual(client.post(self.path, **signed(ignored)).status_code, 200)
            for event in [dict(EVENT, team_id='T2'), dict(EVENT, api_app_id='A2'),
                          dict(EVENT, event=dict(EVENT['event'], user='U2')),
                          dict(EVENT, event=dict(EVENT['event'], channel='C2'))]:
                self.assertEqual(client.post(self.path, **signed(event)).status_code, 403)
            self.assertEqual(self.records(), [])
            self.transport.assert_not_called()

    def test_generic_limits_and_inbox_capacity(self):
        with TestClient(self.app(), base_url=URL) as client, patch('hook_inbox.MAX_EVENTS', 1):
            for event, code in [(dict(JOB, account='bob'), 400), (dict(JOB, sender='other'), 403),
                                (dict(JOB, conversationId='unlisted'), 403), (dict(JOB, text='é' * 4001), 400),
                                (dict(JOB, text='x' * 65536), 413), (dict(JOB, text=GENERIC['secret']), 400)]:
                self.assertEqual(client.post(self.path, **signed(event, GENERIC)).status_code, code)
            for _ in range(2):
                self.assertEqual(client.post(self.path, **signed(JOB, GENERIC)).status_code, 200)
            self.assertEqual(client.post(self.path, **signed(EVENT)).status_code, 503)
            self.assertEqual(len(self.records()), 1)

    def test_durable_fast_ack_and_concurrent_retries(self):
        started = threading.Event()

        @asynccontextmanager
        async def unresponsive(*args, **kwargs):
            started.set()
            await asyncio.Event().wait()
            yield

        self.transport.side_effect = unresponsive
        with TestClient(self.app(), base_url=URL) as client, ThreadPoolExecutor(4) as threads:
            def post(_):
                return client.post(self.path, **signed(EVENT)).status_code
            self.assertEqual(list(threads.map(post, range(8))), [200] * 8)
            self.assertTrue(started.wait(1))
            self.assertEqual(client.post(self.path, **signed(JOB, GENERIC)).status_code, 200)
            self.assertEqual(len(self.records()), 2)
            self.transport.assert_called_once()
        for secret in [SLACK['secret'], GENERIC['secret'], ACCOUNT['workerKey'], EVENT['token']]:
            self.assertNotIn(secret.encode(), self.db.read_bytes())
        self.assertFalse(self.manager.apps.mock_calls)
        self.assertFalse(self.manager.core.mock_calls)

    def test_restart_mtls_signature_busy_then_duplicate(self):
        event = dict(EVENT, event=dict(EVENT['event'], type='message', thread_ts='120.100'))
        # No lifespan: enqueue before the dispatcher starts, as after an abrupt shutdown.
        client = TestClient(self.app(), base_url=URL)
        self.assertEqual(client.post(self.path, **signed(event)).status_code, 200)
        commands = []
        releases = []
        delivered = threading.Event()
        statuses = iter(['busy', 'duplicate', 'accepted'])

        @asynccontextmanager
        async def upstream(url, **kwargs):
            status = next(statuses)
            info = {'workspace': '/data/workspace', 'crewmates': True, 'mode': 'sane'}
            frames = [{'type': 'daemon.ready', 'protocolVersion': 7, 'session': None,
                       'info': info, 'live': {}, 'fileKey': 'discard-me'}, {'type': 'sessions.changed'}]

            async def recv():
                return json.dumps(frames.pop(0))

            async def send(frame):
                command = json.loads(frame)
                if command['type'] == 'integration.close':
                    releases.append(command)
                    if status == 'accepted':
                        delivered.set()
                    return
                commands.append(command)
                frames.append({'type': 'crewmate.ingested', 'requestId': command['requestId'], 'status': status,
                               'info': info})

            yield Mock(recv=recv, send=send)

        finish = Inbox.finish
        retries = []

        def finish_quickly(inbox, row, retry):
            if retry:
                retries.append(retry)
            finish(inbox, row, 0.01 if retry else 0)

        self.enterContext(patch.object(Inbox, 'finish', finish_quickly))
        self.transport.side_effect = upstream
        with TestClient(self.app(), base_url=URL) as client:
            self.assertEqual(client.post(self.path, **signed(EVENT)).status_code, 200)
            reply = dict(event, event_id='Ev2')
            self.assertEqual(client.post(self.path, **signed(reply)).status_code, 200)
            self.assertTrue(delivered.wait(5))
        self.assertEqual(retries, [2])
        self.assertEqual(len(commands), 3)
        self.assertEqual(len({cmd['requestId'] for cmd in commands}), 3)
        self.assertEqual(releases, [{'type': 'integration.close'}] * 3)
        self.assertEqual(len({call.args[0] for call in self.transport.call_args_list}), 3)
        for call, command, event_id in zip(self.transport.call_args_list, commands, ('Ev1', 'Ev1', 'Ev2'), strict=True):
            identity = call.args[0].removeprefix(f'wss://{self.worker.web_host}:8444/sos?client=')
            self.assertEqual(str(uuid.UUID(identity)), identity)
            self.assertEqual(call.kwargs['origin'], 'http://127.0.0.1:8000')
            self.assertEqual(call.kwargs['host'], self.worker.web_host)
            self.assertFalse(call.kwargs['logger'].isEnabledFor(logging.DEBUG))
            self.assertNotIn('additional_headers', call.kwargs)
            self.assertIs(call.kwargs['ssl'], self.tls)
            self.assertIsNone(call.kwargs['proxy'])
            self.assertEqual(command['type'], 'crewmate.ingest')
            self.assertEqual(set(command), {'type', 'requestId', 'signature', 'body'})
            self.assertEqual(uuid.UUID(command['requestId']).version, 4)
            digest = hmac.new(ACCOUNT['workerKey'].encode(), command['body'].encode(), 'sha256').hexdigest()
            self.assertEqual(command['signature'], digest)
            body = json.loads(command['body'])
            self.assertLess(abs(body.pop('timestamp') - time.time()), 10)
            self.assertEqual(body, {'account': self.worker.name, 'crewmateId': 'review', 'source': 'support',
                                    'eventId': event_id, 'conversation': ['T1', 'C1', '120.100'],
                                    'sender': 'U1', 'text': 'café'})

    def test_worker_timeout_releases_integration_without_logging_private_data(self):
        signed_request = signed(EVENT)
        frames = []

        @asynccontextmanager
        async def unresponsive(url, **kwargs):
            async def recv():
                if frames:
                    raise TimeoutError(ACCOUNT['workerKey'])
                return '{"type":"daemon.ready","protocolVersion":7}'

            async def send(frame):
                frames.append(json.loads(frame))

            yield Mock(recv=recv, send=send)

        self.transport.side_effect = unresponsive
        app = self.app()
        hooks = next(route.endpoint.__self__ for route in app.routes if route.path.startswith('/hooks/'))
        with self.assertLogs(level='DEBUG') as captured:
            client = TestClient(app, base_url=URL)
            self.assertEqual(client.post(self.path, **signed_request).status_code, 200)
            _, scope, policy, message, *_ = hooks.inbox.next_event()
            self.assertFalse(asyncio.run(hooks.deliver(scope, policy, json.loads(message))))
        self.assertEqual(frames[1:], [{'type': 'integration.close'}])
        for secret in (ACCOUNT['workerKey'], SLACK['secret'], EVENT['token'], EVENT['event']['text'],
                       signed_request['headers']['X-Slack-Signature'], frames[0]['signature']):
            self.assertNotIn(secret, '\n'.join(captured.output))

    def test_inbox_rechecks_configuration_after_restart(self):
        client = TestClient(self.app(), base_url=URL)
        self.assertEqual(client.post(self.path, **signed(JOB, GENERIC)).status_code, 200)
        row, scope, policy, message, _, _ = Inbox(self.db).next_event()
        self.assertEqual(json.loads(message)['conversation'], ['release'])
        restricted = dict(HOOK, sources=[dict(GENERIC, senders=['other'])])
        changed = self.app([dict(ACCOUNT, hooks=[restricted])])
        hooks = next(route.endpoint.__self__ for route in changed.routes if route.path.startswith('/hooks/'))
        with self.assertLogs('webhooks', 'WARNING'):
            self.assertTrue(asyncio.run(hooks.deliver(scope, policy, json.loads(message))))
        self.transport.assert_not_called()
