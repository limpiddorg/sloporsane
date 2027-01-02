import asyncio
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch
from urllib.parse import parse_qs, urlsplit

from cryptography.fernet import Fernet
from fastapi import FastAPI, HTTPException, Request
import httpx
from pydantic import SecretStr
from starlette.middleware.sessions import SessionMiddleware

from slack_profile import PROTOCOL, SCOPES, SlackProfile
from test_webhooks import EVENT, SLACK, URL, signed
from webhooks import Route, Webhooks


APP = {'appId': 'A1', 'clientId': '123.456', 'clientSecret': 'test-client-secret', 'signingSecret': SLACK['secret']}
TOKEN = 'xoxb-fake-for-testing'
INSTALL = {'ok': True, 'access_token': TOKEN, 'token_type': 'bot', 'app_id': 'A1', 'scope': SCOPES,
           'bot_user_id': 'UBOT', 'team': {'id': 'T1', 'name': 'Example'}, 'authed_user': {'id': 'U1'}}
SAVE = {'action': 'save', 'channel': 'C1', 'senders': ['U2'], 'replies': True}
CHANNEL = {'id': 'C1', 'name': 'test'}
PEOPLE = [{'id': 'U1', 'name': 'Alice'}, {'id': 'U2', 'name': 'Bob'}]
MENTION = dict(EVENT, event=dict(EVENT['event'], thread_ts='101.002', user='U2'))


class SlackProfileTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.path = root / 'app.json'
        self.path.write_text(json.dumps(APP))
        self.settings = {'SLACK_APP_FILE': str(self.path)}
        self.cipher = Fernet(Fernet.generate_key())
        self.slack = SlackProfile(self.settings, URL, self.cipher)
        def connected(account, crew, state, valid):
            if not valid():
                raise HTTPException(409, 'Consent cancelled.')
            self.state = state

        self.profiles = Mock(connected=AsyncMock(side_effect=connected), inbox=Mock(), profiles={})
        self.profiles.enqueue = Webhooks.enqueue.__get__(self.profiles)
        self.state = {}
        self.posts = []
        self.members = ['U1', 'U2', 'UBOT', 'U3', 'U4', 'U5']
        self.members_error = None
        self.install = INSTALL
        self.post_response = httpx.Response(200, json={'ok': True, 'ts': '201.101'})
        app = FastAPI()
        app.add_middleware(SessionMiddleware, secret_key='test', https_only=True)

        @app.get('/login/{sid}')
        async def login(sid: str, request: Request):
            request.session.update(sid=sid)

        self.worker = Mock(return_value=SimpleNamespace(name='alice'))
        self.slack.install(app, self.worker, self.profiles)
        client = httpx.AsyncClient
        self.portal = await self.enterAsyncContext(client(transport=httpx.ASGITransport(app=app), base_url=URL))
        await self.portal.get('/login/session')
        transport = httpx.MockTransport(self.upstream)
        self.requests = self.enterContext(patch('slack_profile.AsyncClient',
                                              side_effect=lambda **kw: client(transport=transport, **kw)))

    def upstream(self, request):
        self.assertEqual(request.url.host, 'slack.com')
        method = request.url.path.removeprefix('/api/')
        if method == 'oauth.v2.access':
            self.assertTrue(request.headers['authorization'].startswith('Basic '))
            self.assertEqual(parse_qs(request.content.decode()),
                             {'code': ['test-code'], 'redirect_uri': [URL + '/slack/callback']})
            return httpx.Response(200, json=self.install)
        self.assertEqual(request.headers['authorization'], 'Bearer ' + TOKEN)
        if method == 'chat.postMessage':
            self.posts.append(json.loads(request.content))
            return self.post_response
        if method == 'users.conversations':
            channels = [CHANNEL, {'id': 'C2', 'name': 'secret'}, {'id': 'C3', 'name': 'archived', 'is_archived': True}]
            return httpx.Response(200, json={'ok': True, 'channels': channels})
        if method == 'conversations.members':
            if self.members_error:
                return httpx.Response(200, json={'ok': False, 'error': self.members_error})
            if request.url.params['channel'] == 'C2':
                return httpx.Response(200, json={'ok': True, 'members': ['UBOT', 'U2']})
            if not request.url.params.get('cursor'):
                return httpx.Response(200, json={'ok': True, 'members': [], 'response_metadata': {'next_cursor': 'p2'}})
            self.assertEqual(request.url.params['cursor'], 'p2')
            return httpx.Response(200, json={'ok': True, 'members': self.members})
        self.assertEqual(method, 'users.list')
        people = [dict(p, team_id='T1') for p in PEOPLE] + [
            {'id': 'U3', 'team_id': 'T1', 'is_bot': True}, {'id': 'U4', 'team_id': 'T2'},
            {'id': 'U5', 'team_id': 'T1', 'deleted': True}, {'id': 'U6', 'team_id': 'T1'}]
        return httpx.Response(200, json={'ok': True, 'members': people})

    async def action(self, data, account='alice', crew='review'):
        req = SimpleNamespace(session={'sid': 'session'})
        return await self.slack.action(req, account, crew, self.state, data)

    async def start(self):
        result = await self.action({'action': 'connect'})
        url = urlsplit(result['authorize'])
        self.assertEqual((url.scheme, url.netloc, url.path), ('https', 'slack.com', '/oauth/v2/authorize'))
        params = parse_qs(url.query)
        self.assertEqual(params['scope'], [SCOPES])
        self.assertEqual(params['redirect_uri'], [URL + '/slack/callback'])
        self.assertNotIn(APP['clientSecret'], url.query)
        self.assertNotIn('session', url.query)
        return params['state'][0]

    async def callback(self, nonce, success=False, **extra):
        response = await self.portal.get('/slack/callback', params={'state': nonce, 'code': 'test-code', **extra})
        self.assertEqual(response.status_code, 303)
        self.assertNotIn('set-cookie', response.headers)
        self.assertEqual(response.headers['location'], '/slack/connected' if success else '/slack/failed')
        self.assertIn('return to the Crewmate Profile', (await self.portal.get(response.headers['location'])).text)

    async def connect(self):
        nonce = await self.start()
        await self.callback(nonce, True)
        account, crew, state, valid = self.profiles.connected.await_args.args
        self.assertIs(self.state, state)
        self.assertFalse(valid())
        self.assertEqual((account, crew), ('alice', 'review'))
        self.assertNotIn(TOKEN, json.dumps(self.state))
        self.assertIsNone(self.slack.source(self.state))
        self.assertEqual(self.slack.view(self.state), {'available': True, 'workspace': 'Example', 'replies': False})
        await self.callback(nonce)
        self.profiles.connected.assert_awaited_once()

    async def configure(self):
        await self.connect()
        await self.action(SAVE)
        source = self.slack.source(self.state)
        self.route = Route(json.dumps(['alice', 'review', source.name]), 'policy', 'host', SecretStr('c' * 64),
                           source, managed=True, replies=True)
        self.profiles.lookup.side_effect = lambda t, c: self.route if (t, c) == ('T1', 'C1') else None
        self.profiles.slack_state.return_value = self.state
        self.message = source.parse(MENTION)

    async def test_optional_secret_and_invalid_configuration(self):
        unavailable = SlackProfile({}, URL, self.cipher)
        self.assertEqual(unavailable.view({}), {'available': False})
        self.assertIsNone(unavailable.source({}))
        with self.assertRaises(HTTPException):
            await unavailable.action(None, 'alice', 'crew', {}, {'action': 'connect'})
        self.path.write_text(json.dumps(dict(APP, extra=TOKEN)))
        with self.assertRaisesRegex(ValueError, '^Invalid Slack app configuration$'):
            SlackProfile(self.settings, URL, self.cipher)

    async def test_consent_session_owner_expiry_cancellation_and_denial(self):
        nonce = await self.start()
        await self.portal.get('/login/other')
        await self.callback(nonce)
        await self.portal.get('/login/session')
        self.worker.return_value.name = 'bob'
        await self.callback(nonce)
        self.worker.return_value.name = 'alice'
        self.slack.pending[nonce].expires = 0
        await self.callback(nonce)
        nonce = await self.start()
        await self.action({'action': 'disconnect'})
        await self.callback(nonce)
        nonce = await self.start()
        await self.callback(nonce, error='access_denied')
        await self.callback(nonce)
        self.requests.assert_not_called()
        self.install = dict(INSTALL, app_id='OTHER')
        await self.callback(await self.start())
        self.profiles.connected.assert_not_awaited()

    async def test_disconnect_while_callback_waits_for_profile_lock(self):
        nonce = await self.start()
        connected = self.profiles.connected.side_effect
        lock = asyncio.Lock()
        waiting = asyncio.Event()

        async def locked(*args):
            waiting.set()
            async with lock:
                connected(*args)

        self.profiles.connected.side_effect = locked
        async with lock:
            callback = asyncio.create_task(self.callback(nonce))
            await asyncio.wait_for(waiting.wait(), 2)
            await self.action({'action': 'disconnect'})
        await callback
        self.assertEqual(self.state, {})
        await self.callback(nonce)
        self.profiles.connected.assert_awaited_once()

    async def test_workspace_installation_belongs_to_one_portal_account(self):
        self.profiles.profiles['bob', 'review'] = SimpleNamespace(account='bob', slack={'team': 'T1'})
        await self.callback(await self.start())
        self.profiles.connected.assert_not_awaited()
        self.profiles.profiles.clear()
        await self.connect()

    async def test_private_options_and_membership_rechecked_on_save(self):
        await self.connect()
        for account, crew in [('bob', 'review'), ('alice', 'other')]:
            with self.assertRaises(HTTPException):
                await self.action({'action': 'options'}, account, crew)
        self.requests.assert_called_once()
        self.assertEqual(await self.action({'action': 'options'}), {'channels': [CHANNEL]})
        self.assertEqual(await self.action({'action': 'options', 'channel': 'C1'}),
                         {'channels': [CHANNEL], 'people': PEOPLE})
        for selection in [dict(SAVE, channel='C2'), dict(SAVE, senders=[]), dict(SAVE, senders=['U3']),
                          dict(SAVE, senders=['U6']), dict(SAVE, token='other'), dict(SAVE, replies=1)]:
            with self.assertRaises(HTTPException):
                await self.action(selection)
        for uid in ('U1', 'U2', 'UBOT'):
            self.members.remove(uid)
            with self.assertRaises(HTTPException):
                await self.action(SAVE)
            self.members.append(uid)
        self.assertIsNone(self.slack.source(self.state))
        await self.action(SAVE)
        source = self.slack.source(self.state)
        self.assertEqual(self.slack.view(self.state), {'available': True, 'workspace': 'Example', 'channel': CHANNEL,
                                                      'people': [PEOPLE[1]], 'replies': True})
        await self.action(dict(SAVE, replies=False))
        self.assertEqual(self.slack.source(self.state).name, source.name)
        await self.action({'action': 'disconnect'})
        self.assertEqual(self.state, {})

    async def test_reduce_permissions_offline_without_allowing_a_new_destination(self):
        await self.connect()
        await self.action(dict(SAVE, senders=['U1', 'U2']))
        self.members_error = 'ratelimited'
        self.requests.reset_mock()
        await self.action(dict(SAVE, replies=False))
        self.requests.assert_not_called()
        self.assertFalse(self.state['replies'])
        self.assertEqual(self.state['people'], [PEOPLE[1]])
        for data in [SAVE, dict(SAVE, replies=False, channel='C2'), dict(SAVE, replies=False, senders=['U1'])]:
            with self.assertRaises(HTTPException):
                await self.action(data)
        self.assertFalse(self.state['replies'])
        self.assertEqual(self.state['people'], [PEOPLE[1]])

    async def test_live_membership_for_delivery_and_reply(self):
        await self.configure()
        self.assertTrue(await self.slack.allowed(self.route, 'U2'))
        self.assertFalse(await self.slack.allowed(self.route, 'U1'))
        for uid in ('U1', 'U2', 'UBOT'):
            token = self.slack.token(self.route, dict(self.message, eventId='lost' + uid))
            self.members.remove(uid)
            self.assertFalse(await self.slack.allowed(self.route, 'U2'))
            self.assertIn('error', (await self.rpc(token)).json())
            self.members.append(uid)
            self.assertEqual((await self.rpc(token)).status_code, 401)
        self.members_error = 'channel_not_found'
        self.assertFalse(await self.slack.allowed(self.route, 'U2'))
        self.members_error = 'ratelimited'
        with self.assertRaises(HTTPException) as failure:
            await self.slack.allowed(self.route, 'U2')
        self.assertEqual(failure.exception.status_code, 502)
        self.assertFalse(self.posts)

    async def test_route_revoked_during_live_membership_check(self):
        await self.configure()
        token = self.slack.token(self.route, self.message)
        self.profiles.slack_state.side_effect = [self.state, self.state, None]
        self.assertIn('error', (await self.rpc(token)).json())
        self.assertFalse(self.posts)

    async def test_signed_challenge_and_allowlisted_mentions(self):
        async def post(payload, **opts):
            return await self.portal.post('/slack/events', **signed(payload, **opts))

        challenge = {'type': 'url_verification', 'challenge': 'answer'}
        self.assertEqual((await post(challenge, secret='invalid')).status_code, 401)
        self.assertEqual((await post(challenge)).text, 'answer')
        await self.configure()
        self.requests.reset_mock()
        self.assertEqual((await post(MENTION, age=301)).status_code, 401)
        self.assertEqual((await post(dict(MENTION, padding='x' * 65536))).status_code, 413)
        self.assertEqual((await post(EVENT)).status_code, 403)
        self.assertEqual((await post(dict(MENTION, api_app_id='A2'))).status_code, 403)
        for change in [{'bot_id': 'B1'}, {'user': 'UBOT'}, {'subtype': 'edited'}, {'type': 'message'}, {'channel': 'C2'}]:
            self.assertEqual((await post(dict(MENTION, event=dict(MENTION['event'], **change)))).status_code, 200)
        for text in [TOKEN, 'é' * 4001]:
            self.assertEqual((await post(dict(MENTION, event=dict(MENTION['event'], text=text)))).status_code, 400)
        self.profiles.inbox.enqueue.assert_not_called()
        self.assertEqual((await post(MENTION)).status_code, 200)
        self.profiles.inbox.enqueue.assert_called_once_with(self.route.scope, 'policy', self.message)
        self.requests.assert_not_called()

    async def rpc(self, token, method='tools/call', params=None, **headers):
        data = {'jsonrpc': '2.0', 'method': method}
        if not method.startswith('notifications/'):
            data['id'] = 1
        if method != 'initialize':
            headers['MCP-Protocol-Version'] = PROTOCOL
        data['params'] = params if params is not None else {'name': 'slack_reply', 'arguments': {'text': '<!here> & <@U1>'}}
        return await self.portal.post('/slack/mcp', json=data, headers={'Authorization': 'Bearer ' + token, **headers})

    async def test_mcp_handshake_and_single_reply_to_original_thread(self):
        await self.configure()
        token = self.slack.token(self.route, self.message)
        self.assertRegex(token, '^[a-f0-9]{64}$')
        self.assertEqual(self.slack.token(self.route, self.message), token)
        init = (await self.rpc(token, 'initialize', {'protocolVersion': PROTOCOL})).json()['result']
        self.assertEqual(init['capabilities'], {'tools': {}})
        self.assertEqual(init['protocolVersion'], '2025-11-25')
        self.assertEqual((await self.rpc(token, 'notifications/initialized', {})).status_code, 202)
        tools = (await self.rpc(token, 'tools/list', {})).json()['result']['tools']
        self.assertEqual([tool['name'] for tool in tools], ['slack_reply'])
        self.assertEqual(tools[0]['inputSchema']['required'], ['text'])
        self.assertIn('error', (await self.rpc(token, 'resources/list', {})).json())
        results = await asyncio.gather(self.rpc(token), self.rpc(token))
        self.assertEqual(sorted(r.status_code for r in results), [200, 401])
        self.assertEqual(self.posts, [{'text': '&lt;!here&gt; &amp; &lt;@U1&gt;', 'channel': 'C1', 'thread_ts': '101.002',
                                       'mrkdwn': False, 'parse': 'none', 'link_names': False,
                                       'unfurl_links': False, 'unfurl_media': False}])
        self.assertEqual((await self.rpc(self.slack.token(self.route, self.message))).status_code, 401)

    async def test_mcp_credential_revocation_scope_expiry_and_failure(self):
        await self.configure()
        token = self.slack.token(self.route, self.message)
        self.assertEqual((await self.rpc(token, origin=URL)).status_code, 401)
        self.assertEqual((await self.rpc('a' * 64)).status_code, 401)
        self.state['replies'] = False
        self.assertEqual((await self.rpc(token)).status_code, 403)
        self.state['replies'] = True
        self.route.policy = 'changed'
        self.assertEqual((await self.rpc(token)).status_code, 403)
        self.route.policy = 'policy'
        self.slack.grants[token].expires = 0
        self.assertEqual((await self.rpc(token)).status_code, 401)
        for i, args in enumerate([{'text': 'test', 'channel': 'C2'}, {'text': TOKEN}, {'text': 'é' * 4001}]):
            token = self.slack.token(self.route, dict(self.message, eventId=f'bad{i}'))
            result = await self.rpc(token, params={'name': 'slack_reply', 'arguments': args})
            self.assertIn('error', result.json())
            self.assertEqual((await self.rpc(token)).status_code, 401)
        self.assertFalse(self.posts)
        token = self.slack.token(self.route, dict(self.message, eventId='error'))
        self.post_response = httpx.Response(307, headers={'Location': 'https://other.invalid/'}, text=TOKEN)
        result = await self.rpc(token)
        self.assertIn('error', result.json())
        self.assertNotIn(TOKEN, result.text)
        self.assertEqual((await self.rpc(token)).status_code, 401)
        self.assertEqual(len(self.posts), 1)
