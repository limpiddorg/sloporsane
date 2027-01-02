import asyncio
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
import hmac
import json
from pathlib import Path
import re
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit
import uuid

from fastapi import HTTPException
from fastapi.testclient import TestClient

from app import NATIVE_ISSUER, PASSWORDS, create_app
from test_slack_profile import APP, CHANNEL, INSTALL, MENTION, PEOPLE, SAVE, TOKEN
from test_webhooks import ACCOUNT, GENERIC, JOB, PUBLIC, URL, signed
from workloads import Worker, Workloads


PATH = '/webapp/crewmates/review/hooks'
ADD = {'action': 'add', 'name': 'builds', 'sender': 'ci', 'conversation': 'release'}


class ManagedProfilesTest(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        password = PASSWORDS.hash('test')
        (root / 'accounts').write_text(json.dumps({'alice': password, 'bob': password}))
        (root / 'index.html').write_text('<head></head>')
        self.enterContext(patch('app.ASSETS', root))
        self.enterContext(patch.object(Worker, 'web_status', return_value='Ready'))
        self.enterContext(patch('webapp.ssl.create_default_context'))
        self.transport = self.enterContext(patch('webapp.connect', side_effect=self.worker))
        self.settings = {'PORTAL_URL': URL, 'SESSION_KEY': 'k' * 32, 'LOCAL_ACCOUNTS_FILE': str(root / 'accounts'),
                         'RELEASE_NAME': 'test', 'POD_NAMESPACE': 'sos', 'DAEMON_DOMAIN': 'workers.test',
                         'KUBEVIRT_CONFIG': '{}', 'CLUSTER_DOMAIN': 'cluster.local', 'WEB_IMAGE': 'web',
                         'SESSION_DB_PATH': str(root / 'sessions.sqlite')}
        self.manager = Workloads(self.settings, Mock(), Mock())
        self.account = self.manager.worker(NATIVE_ISSUER, 'alice')
        self.commands = []
        self.missing = set()
        self.failed = {'missing'}
        self.root = root

    @asynccontextmanager
    async def worker(self, url, **kwargs):
        frames = [{'type': 'daemon.ready', 'protocolVersion': 7}, {'type': 'sessions.changed'}]

        async def send(payload):
            command = json.loads(payload)
            if command['type'] == 'integration.close':
                return
            self.commands.append(command)
            response = 'crewmate.webhookConfigured'
            data = command
            if command['type'] == 'crewmate.ingest':
                response = 'crewmate.ingested'
                data = json.loads(command['body'])
            if data['crewmateId'] in self.missing:
                frames.append({'type': 'crewmate.webhookMissing', 'requestId': command['requestId']})
                return
            if data['crewmateId'] in self.failed:
                response = 'request.failed'
            frames.append({'type': response, 'requestId': command['requestId'], 'status': 'accepted',
                           'error': 'sensitive worker diagnostic'})

        async def recv():
            await asyncio.sleep(0)
            return json.dumps(frames.pop(0))

        yield Mock(send=send, recv=recv)

    def start(self):
        app = create_app(self.settings, self.manager)
        # Leave the dispatcher stopped to inspect and manually retry durable items.
        self.client = TestClient(app, base_url=URL)
        self.addCleanup(self.client.close)
        self.hooks = next(route.endpoint.__self__ for route in app.routes if route.path.startswith('/hooks/'))
        self.addCleanup(self.hooks.web.sessions.db.close)

    def login(self, username='alice'):
        response = self.client.post('/api/auth/login', headers={'Origin': URL},
                                    data={'username': username, 'password': 'test'})
        self.assertEqual(response.status_code, 204)
        page = self.client.get('/webapp/').text
        self.headers = {'Origin': URL, 'X-SOS-Managed': re.search('sos-managed" content="([a-f0-9]+)"', page)[1]}

    def post(self, data, status=200, path=PATH):
        response = self.client.post(path, headers=self.headers, json=data)
        self.assertEqual(response.status_code, status, response.text)
        self.assertEqual(response.headers['cache-control'], 'no-store')
        return response.json()

    def test_requires_persistent_managed_web_current_session_and_exact_request(self):
        for key in ('WEB_IMAGE', 'SESSION_DB_PATH'):
            app = create_app(dict(self.settings, **{key: '' if key == 'WEB_IMAGE' else ':memory:'}), self.manager)
            with TestClient(app, base_url=URL) as client:
                self.assertEqual(client.post(PATH, json=ADD).status_code, 404)
        self.start()
        self.assertEqual(self.client.post(PATH, json=ADD).status_code, 401)
        self.login()
        stale = self.headers
        self.login('bob')
        for headers in [stale, {}, {**self.headers, 'Origin': URL + '/'}, [*self.headers.items(), ('Origin', URL)]]:
            self.assertEqual(self.client.post(PATH, headers=headers, json=ADD).status_code, 403)
        for data in [dict(ADD, sender='*'), dict(ADD, account='alice'), dict(ADD, sender=1), {}, [],
                     {'action': 'get', 'name': 'secret'}, {'action': 'options', 'channel': None},
                     {'action': 'save', 'channel': 'C1', 'senders': ['U1'], 'replies': 'false'}]:
            self.post(data, 400)
        duplicate = self.client.post(PATH, headers={**self.headers, 'Content-Type': 'application/json'},
                                     content='{"action":"get","action":"get"}')
        self.assertEqual(duplicate.status_code, 400)
        self.assertFalse(self.commands)
        denied = self.post(ADD, 409, PATH.replace('review', 'missing'))
        self.assertNotIn('sensitive', json.dumps(denied))
        self.assertNotIn('secret', denied)

    def test_custom_source_restart_encryption_and_signed_worker_contract(self):
        self.start()
        self.login()
        empty = self.post({'action': 'get'})
        self.assertEqual(empty['slack'], {'available': False})
        self.assertRegex(empty['url'], rf'^{URL}/hooks/[a-zA-Z0-9_-]{{32}}$')
        self.assertEqual(self.commands[-1]['sources'], [])
        result = self.post(ADD)
        secret = result.pop('secret')
        self.assertEqual(result['url'], empty['url'])
        self.assertEqual(result['custom'], [{'name': 'builds', 'sender': 'ci', 'conversation': 'release'}])
        provision = self.commands[-1]
        key = provision['key']
        self.assertRegex(key, '^[a-f0-9]{64}$')
        self.assertNotEqual(key, secret)
        self.assertEqual(uuid.UUID(provision['requestId']).version, 4)
        source = provision['sources'][0]['source']
        self.assertRegex(source, '^managed-')
        self.assertEqual(provision, {'type': 'crewmate.webhookProfile', 'requestId': provision['requestId'],
                                     'account': self.account.name, 'crewmateId': 'review', 'portal': URL,
                                     'key': key, 'sources': [{'source': source, 'scope': [], 'senders': ['ci'],
                                                              'replies': False}]})
        db = self.root / 'webhooks.sqlite'
        self.assertEqual(db.stat().st_mode & 0o777, 0o600)
        for value in (key, secret):
            self.assertNotIn(value.encode(), db.read_bytes())
            self.assertNotIn(value, json.dumps(result))
        self.start()
        self.login()
        self.assertEqual(self.post({'action': 'get'}), result)
        self.assertEqual(self.commands[-1]['key'], key)
        self.post(ADD, 409)
        for event, code in ((dict(JOB, conversationId='other'), 403), (dict(JOB, sender='bob'), 403), (JOB, 200)):
            response = self.client.post(result['url'], **signed(event, GENERIC, secret=secret))
            self.assertEqual(response.status_code, code)
        _, scope, policy, message, *_ = self.hooks.inbox.next_event()
        self.assertTrue(asyncio.run(self.hooks.deliver(scope, policy, json.loads(message))))
        command = self.commands[-1]
        self.assertEqual(command['type'], 'crewmate.ingest')
        self.assertEqual(command['signature'], hmac.digest(key.encode(), command['body'].encode(), 'sha256').hex())
        body = json.loads(command['body'])
        self.assertEqual(body['source'], source)
        self.assertTrue(body['managed'])
        self.assertNotIn('replyToken', body)
        self.assertEqual(self.transport.call_args.kwargs['host'], self.account.web_host)
        self.login('bob')
        other = self.post({'action': 'get'})
        self.assertEqual(other['custom'], [])
        self.assertNotEqual(other['url'], result['url'])
        self.assertNotEqual(self.commands[-1]['key'], key)
        self.assertEqual(self.client.post(other['url'], **signed(JOB, GENERIC, secret=secret)).status_code, 401)
        (self.root / 'accounts').write_text(json.dumps({'bob': PASSWORDS.hash('test')}))
        self.start()
        self.assertEqual(self.client.post(result['url'], **signed(JOB, GENERIC, secret=secret)).status_code, 404)

    def test_static_coexistence_and_revocation_during_outage(self):
        config = self.root / 'hooks.json'
        config.write_text(json.dumps([ACCOUNT]))
        self.settings.update(WEBHOOKS_FILE=str(config))
        self.start()
        self.login()
        result = self.post(ADD)
        url = result['url']
        self.assertEqual(url, URL + '/hooks/' + PUBLIC)
        params = signed(JOB, GENERIC, secret=result['secret'])
        self.assertEqual(self.client.post(url, **params).status_code, 200)
        _, scope, policy, message, *_ = self.hooks.inbox.next_event()
        self.transport.side_effect = OSError('private worker failure')
        response = self.post({'action': 'remove', 'name': ADD['name']}, 503)
        self.assertNotIn('private worker failure', str(response))
        self.start()
        self.login()
        self.assertEqual(self.client.post(url, **params).status_code, 401)
        self.assertEqual(self.client.post(url, **signed(JOB, GENERIC)).status_code, 200)
        self.transport.side_effect = self.worker
        self.post(ADD)
        self.assertNotEqual(json.loads(scope)[2], self.commands[-1]['sources'][0]['source'])
        with self.assertLogs('webhooks', 'WARNING'):
            self.assertTrue(asyncio.run(self.hooks.deliver(scope, policy, json.loads(message))))
        self.assertEqual(self.commands[-1]['type'], 'crewmate.webhookProfile')
        rotated = dict(ACCOUNT['hooks'][0], publicId='new-' + PUBLIC)
        config.write_text(json.dumps([dict(ACCOUNT, hooks=[rotated])]))
        self.start()
        self.login()
        self.assertEqual(self.post({'action': 'get'})['url'], URL + '/hooks/' + rotated['publicId'])
        self.assertEqual(self.client.post(url, **signed(JOB, GENERIC)).status_code, 404)
        self.missing.add('review')
        self.post({'action': 'get'}, 404)
        self.assertFalse(self.hooks.profiles)
        self.assertEqual(self.client.post('/hooks/' + rotated['publicId'], **signed(JOB, GENERIC)).status_code, 200)

    def test_retire_managed_routes_only_on_confirmed_missing_owner(self):
        self.start()
        self.login()
        result = self.post(ADD)
        self.post(dict(ADD, name='another'))
        params = signed(JOB, GENERIC, secret=result['secret'])
        self.assertEqual(self.client.post(result['url'], **params).status_code, 200)
        _, scope, policy, message, *_ = self.hooks.inbox.next_event()
        self.failed.add('review')
        self.post({'action': 'get'}, 409)
        self.assertFalse(asyncio.run(self.hooks.deliver(scope, policy, json.loads(message))))
        self.assertEqual(len(self.hooks.routes), 2)
        self.missing.add('review')
        self.assertTrue(asyncio.run(self.hooks.deliver(scope, policy, json.loads(message))))
        self.assertFalse(self.hooks.routes)
        self.assertFalse(self.hooks.profiles)
        self.start()
        self.assertFalse(self.hooks.profiles)
        self.assertEqual(self.client.post(result['url'], **params).status_code, 404)

    def test_missed_consent_cannot_commit_after_worker_check(self):
        self.start()
        self.login()
        self.post({'action': 'get'})
        target = self.account.name, 'review'

        def expired():
            self.assertTrue(self.hooks.lock(target).locked())
            return False

        with self.assertRaises(HTTPException):
            asyncio.run(self.hooks.connected(*target, {'workspace': 'expired'}, expired))
        self.assertFalse(self.hooks.profiles[target].slack)

    def test_concurrent_requests_only_issue_one_secret(self):
        self.start()
        self.login()
        # TestClient's lifespan context uses a single event loop like the portal.
        with self.client, ThreadPoolExecutor(4) as threads:
            responses = list(threads.map(lambda _: self.client.post(PATH, headers=self.headers, json=ADD), range(4)))
        self.assertCountEqual([r.status_code for r in responses], [200, 409, 409, 409])
        self.assertEqual(sum('secret' in r.json() for r in responses), 1)

    def test_slack_oauth_shared_channel_and_reply_revocation(self):
        config = self.root / 'slack.json'
        config.write_text(json.dumps(APP))
        self.settings.update(SLACK_APP_FILE=str(config))
        self.enterContext(patch('slack_profile.api', return_value=INSTALL))
        self.enterContext(patch('slack_profile.choices', return_value={'channels': [CHANNEL], 'people': PEOPLE}))
        self.start()

        def connect(account, path=PATH, *, allowed=True):
            self.login(account)
            consent = self.post({'action': 'connect'}, path=path)
            nonce = parse_qs(urlsplit(consent['authorize']).query)['state'][0]
            response = self.client.get('/slack/callback', params={'state': nonce, 'code': 'code'})
            self.assertEqual(response.url.path, '/slack/connected' if allowed else '/slack/failed')
            if allowed:
                self.assertEqual(self.post({'action': 'options'}, path=path)['channels'], [CHANNEL])

        connect('alice')
        saved = self.post(SAVE)
        source, = self.commands[-1]['sources']
        self.assertTrue(source['replies'])
        self.assertEqual(source['scope'], ['T1', 'C1'])
        self.assertNotIn(TOKEN, str(saved))
        self.assertNotIn(TOKEN.encode(), (self.root / 'webhooks.sqlite').read_bytes())
        self.start()
        connect('bob', allowed=False)
        other = PATH.replace('review', 'second')
        connect('alice', other)
        self.post(SAVE, 409, other)
        self.assertEqual(self.commands[-1]['crewmateId'], 'review')
        self.assertEqual(self.client.post('/slack/events', **signed(MENTION)).status_code, 200)
        _, scope, policy, message, *_ = self.hooks.inbox.next_event()
        allowed = self.enterContext(patch.object(self.hooks.slack, 'allowed', return_value=True))
        count = len(self.commands)
        allowed.side_effect = [HTTPException(503), False, True]
        self.assertFalse(asyncio.run(self.hooks.deliver(scope, policy, json.loads(message))))
        self.assertTrue(asyncio.run(self.hooks.deliver(scope, policy, json.loads(message))))
        self.assertEqual(len(self.commands), count)
        self.assertTrue(asyncio.run(self.hooks.deliver(scope, policy, json.loads(message))))
        allowed.assert_awaited_with(self.hooks.lookup('T1', 'C1'), MENTION['event']['user'])
        body = json.loads(self.commands[-1]['body'])
        self.assertEqual(body['account'], self.account.name)
        self.assertEqual(body['source'], source['source'])
        self.assertRegex(body['replyToken'], '^[a-f0-9]{64}$')
        self.assertNotIn(TOKEN, str(body))
        self.post(dict(SAVE, replies=False))
        self.post(SAVE)
        headers = {'Authorization': 'Bearer ' + body['replyToken']}
        self.assertEqual(self.client.post('/slack/mcp', headers=headers, json={}).status_code, 403)
        self.missing.add('review')
        self.post(SAVE, path=other)
        self.assertNotIn((self.account.name, 'review'), self.hooks.profiles)
        self.assertEqual(json.loads(self.hooks.lookup('T1', 'C1').scope)[1], 'second')
        self.post({'action': 'disconnect'}, path=other)
        self.assertIsNone(self.hooks.lookup('T1', 'C1'))
        self.assertEqual(self.commands[-1]['sources'], [])
