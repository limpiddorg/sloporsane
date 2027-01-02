"""Portal-owned Slack installation, shared Events API and per-event reply MCP."""

import asyncio
from dataclasses import dataclass
from html import escape
import json
from pathlib import Path
import re
import secrets
import time
from types import SimpleNamespace
from typing import ClassVar, Literal
from urllib.parse import urlencode

from cryptography.fernet import InvalidToken
from fastapi import HTTPException, Request, Response
from fastapi.responses import PlainTextResponse, RedirectResponse
from httpx import AsyncClient, HTTPError
from pydantic import Field, SecretStr

import webhooks


SCOPES = 'app_mentions:read,channels:read,groups:read,users:read,chat:write'
PROTOCOL = '2025-11-25'
TOOL = {'name': 'slack_reply', 'description': 'Reply once in the original Slack thread.',
        'inputSchema': {'type': 'object', 'properties': {'text': {'type': 'string'}},
                        'required': ['text'], 'additionalProperties': False}}


class SlackApp(webhooks.StrictModel):
    kind: ClassVar[str] = 'slack'
    appId: webhooks.ID
    clientId: str = Field(pattern=r'^[A-Za-z0-9._-]{1,128}$')
    clientSecret: SecretStr = Field(min_length=1, max_length=256)
    secret: SecretStr = Field(alias='signingSecret', min_length=32, max_length=256)


class Save(webhooks.StrictModel):
    action: Literal['save']
    channel: webhooks.ID
    senders: list[webhooks.ID] = Field(min_length=1, max_length=128)
    replies: bool


@dataclass
class Consent:
    account: str
    crew: str
    session: str
    expires: float
    claimed: bool = False


@dataclass
class Reply:
    scope: str
    policy: str
    event: str
    sender: str
    team: str
    channel: str
    thread: str
    expires: float
    used: bool = False


def require_https(request):
    if (request.headers.getlist('x-forwarded-proto') or [request.url.scheme]) != ['https']:
        raise HTTPException(400, 'HTTPS required.')


async def body(request):
    require_https(request)
    if request.query_params:
        raise HTTPException(400, 'Unexpected query parameters.')
    return await webhooks.json_body(request)


async def api(method, token=None, **params):
    # Fixed destinations only. Never include a token or authorization code in a URL,
    # forward credentials on redirect, or return Slack diagnostics to the caller.
    url = 'https://slack.com/api/' + method
    try:
        async with asyncio.timeout(8), AsyncClient(trust_env=False, follow_redirects=False) as client:
            if method == 'oauth.v2.access':
                auth = (params.pop('client_id'), params.pop('client_secret'))
                response = await client.post(url, data=params, auth=auth)
            else:
                headers = {'Authorization': 'Bearer ' + token}
                if method == 'chat.postMessage':
                    response = await client.post(url, headers=headers, json=params)
                else:
                    response = await client.get(url, headers=headers, params=params)
            if response.status_code == 200:
                data = response.json()
                if isinstance(data, dict) and data.get('ok') is True:
                    return data
                if (method == 'conversations.members' and isinstance(data, dict) and data.get('error') in
                        ('channel_not_found', 'not_in_channel', 'account_inactive', 'invalid_auth', 'token_revoked')):
                    raise HTTPException(403, 'Slack channel access lost.')
    except (HTTPError, TimeoutError, ValueError, RecursionError):
        pass
    raise HTTPException(502, 'Slack request failed. Check the connection and permissions.')


async def pages(method, token, field, **params):
    for _ in range(50):
        result = await api(method, token, limit=200, **params)
        if not isinstance(result.get(field), list):
            raise HTTPException(502, 'Invalid Slack response.')
        for item in result[field]:
            yield item
        cursor = result.get('response_metadata', {}).get('next_cursor')
        if not cursor:
            return
        params['cursor'] = cursor
    raise HTTPException(409, 'Slack workspace is too large to list.')


async def choices(token, state, selected):
    # A bot installation may see private channels the installer cannot see.
    # Intersect memberships before exposing even the channel names. Recompute on save.
    channels, members = [], set()
    async for channel in pages('users.conversations', token, 'channels', types='public_channel,private_channel',
                               exclude_archived='true'):
        if channel.get('is_archived') or channel.get('is_ext_shared') or channel.get('is_mpim'):
            continue
        cid = webhooks.EVENT_ID.validate_python(channel['id'])
        ids = {uid async for uid in pages('conversations.members', token, 'members', channel=cid)}
        if not {state['installer'], state['botUser']} <= ids:
            continue
        channels.append({'id': cid, 'name': channel['name']})
        if cid == selected:
            members = ids
    if not selected:
        return {'channels': channels}
    if not members:
        raise HTTPException(403, 'Invite the bot to a channel you belong to.')
    people = []
    async for user in pages('users.list', token, 'members'):
        uid = user['id']
        if (uid not in members or uid in (state['botUser'], 'USLACKBOT') or user.get('deleted')
                or user.get('is_bot') or user.get('is_app_user') or user.get('team_id') != state['team']):
            continue
        name = user.get('profile', {}).get('display_name') or user.get('real_name') or user['name']
        people.append({'id': webhooks.EVENT_ID.validate_python(uid), 'name': name})
    if not any(person['id'] == state['installer'] for person in people):
        raise HTTPException(403, 'The Slack installer is not an active channel member.')
    return {'channels': channels, 'people': people}


class SlackProfile:
    def __init__(self, settings, portal_url, cipher):
        self.callback = portal_url + '/slack/callback'
        self.cipher = cipher
        self.pending = {}
        self.installing = set()
        self.grants = {}
        self.app = None
        if path := settings.get('SLACK_APP_FILE'):
            try:
                config = json.loads(Path(path).read_text(), object_pairs_hook=webhooks.unique_fields)
                self.app = SlackApp.model_validate(config)
            except (OSError, ValueError, RecursionError):
                raise ValueError('Invalid Slack app configuration') from None

    def install(self, app, web_worker, profiles):
        if not self.app:
            return
        self.profiles = profiles
        app.post('/slack/events', include_in_schema=False)(self.events)
        app.post('/slack/mcp', include_in_schema=False)(self.mcp)

        @app.get('/slack/callback', include_in_schema=False)
        async def callback(request: Request):
            try:
                require_https(request)
                await self.authorize(request, web_worker)
            except (HTTPException, ValueError, KeyError, TypeError, AttributeError):
                return RedirectResponse('/slack/failed', status_code=303)
            return RedirectResponse('/slack/connected', status_code=303)

        @app.get('/slack/connected', include_in_schema=False)
        @app.get('/slack/failed', include_in_schema=False)
        async def finish(request: Request):
            status = 'Slack connected.' if request.url.path == '/slack/connected' else 'Slack connection failed.'
            return PlainTextResponse(status + ' Close this window and return to the Crewmate Profile.')

    def cancel(self, account, crew):
        now = time.monotonic()
        self.pending = {key: p for key, p in self.pending.items()
                        if p.expires > now and (p.account, p.crew) != (account, crew)}

    async def authorize(self, request, web_worker):
        query = request.query_params
        nonce, = query.getlist('state')
        consent = self.pending.get(nonce)
        if (not consent or consent.claimed or consent.expires <= time.monotonic()
                or web_worker(request).name != consent.account or request.session['sid'] != consent.session):
            raise ValueError
        # Reject replays while the code exchange is in flight. Only commit the
        # consent under the profile lock, after any pending disconnect or sign-out.
        consent.claimed = True
        code, = query.getlist('code')
        if 'error' in query or not 1 <= len(code) <= 2048:
            raise ValueError
        data = await api('oauth.v2.access', client_id=self.app.clientId,
                         client_secret=self.app.clientSecret.get_secret_value(), code=code, redirect_uri=self.callback)
        token = data['access_token']
        if (data['app_id'] != self.app.appId or data.get('is_enterprise_install') or data['token_type'] != 'bot'
                or not re.fullmatch(r'xoxb-[A-Za-z0-9_-]+', token) or data.get('refresh_token')
                or not set(SCOPES.split(',')) <= set(data['scope'].split(','))):
            raise ValueError
        state = {'app': self.app.appId, 'source': 'slack-' + secrets.token_hex(16), 'replies': False,
                 'team': webhooks.EVENT_ID.validate_python(data['team']['id']), 'workspace': data['team']['name'],
                 'installer': webhooks.EVENT_ID.validate_python(data['authed_user']['id']),
                 'botUser': webhooks.EVENT_ID.validate_python(data['bot_user_id'])}
        bound = [consent.account, consent.crew, state, token]
        state['token'] = self.cipher.encrypt(json.dumps(bound).encode()).decode()

        def valid():
            return (self.pending.pop(nonce, None) is consent and consent.expires > time.monotonic()
                    and web_worker(request).name == consent.account and request.session['sid'] == consent.session)

        # Slack may issue the same bot installation to several installers.
        # Reserve the workspace across the asynchronous worker configuration,
        # including when consent succeeds before a channel has been selected.
        team = state['team']
        if team in self.installing or any(
                profile.account != consent.account and profile.slack.get('team') == team
                for profile in self.profiles.profiles.values()):
            raise ValueError
        self.installing.add(team)
        try:
            await self.profiles.connected(consent.account, consent.crew, state, valid)
        finally:
            self.installing.remove(team)

    def bot(self, state, account, crew):
        try:
            owner, target, binding, token = json.loads(self.cipher.decrypt(state['token']))
            if ((owner, target) == (account, crew) and binding['app'] == self.app.appId
                    and all(binding[key] == state[key] for key in ('source', 'team', 'installer', 'botUser'))):
                return token
        except (InvalidToken, KeyError, TypeError, ValueError):
            pass
        raise HTTPException(409, 'Reconnect Slack to continue.')

    def view(self, state):
        available = bool(self.app)
        if not available or not state:
            return {'available': available}
        return {'available': True, **{k: state[k] for k in ('workspace', 'channel', 'people', 'replies') if k in state}}

    def source(self, state):
        if not self.app or not state.get('channel') or state.get('app') != self.app.appId:
            return None
        return webhooks.Slack(kind='slack', name=state['source'], secret=self.app.secret, app=self.app.appId,
                              team=state['team'], channels=[state['channel']['id']], botUser=state['botUser'],
                              senders=[person['id'] for person in state['people']])

    async def action(self, request, account, crew, state, data):
        action = data.get('action')
        if action == 'disconnect' and len(data) == 1:
            self.cancel(account, crew)
            state.clear()
            return {}
        if not self.app:
            raise HTTPException(503, 'Slack is unavailable.')
        if action == 'connect' and len(data) == 1:
            self.cancel(account, crew)
            if len(self.pending) >= 512:
                raise HTTPException(503, 'Slack sign-in is busy.')
            nonce = secrets.token_hex(32)
            self.pending[nonce] = Consent(account, crew, request.session['sid'], time.monotonic() + 600)
            query = urlencode({'client_id': self.app.clientId, 'scope': SCOPES, 'state': nonce,
                               'redirect_uri': self.callback})
            return {'authorize': 'https://slack.com/oauth/v2/authorize?' + query}
        try:
            if action == 'options' and data.keys() <= {'action', 'channel'}:
                channel = webhooks.EVENT_ID.validate_python(data['channel']) if data.get('channel') else None
            else:
                save = Save.model_validate(data)
                channel = save.channel
                if len(set(save.senders)) != len(save.senders):
                    raise ValueError
                # Removing permission must not depend on Slack being reachable.
                if not save.replies and state.get('channel', {}).get('id') == channel:
                    existing = {p['id']: p for p in state['people']}
                    if set(save.senders) <= existing.keys():
                        state.update(people=[existing[uid] for uid in save.senders], replies=False)
                        return {}
        except ValueError:
            raise HTTPException(400, 'Invalid Slack selection.') from None
        token = self.bot(state, account, crew)
        try:
            async with asyncio.timeout(20):
                options = await choices(token, state, channel)
        except (TimeoutError, KeyError, TypeError, AttributeError, ValueError):
            raise HTTPException(502, 'Unable to load Slack channels and members.') from None
        if action == 'options':
            return options
        people = {person['id']: person for person in options['people']}
        if not set(save.senders) <= people.keys():
            raise HTTPException(403, 'Select people who belong to this channel.')
        state.update(channel=next(item for item in options['channels'] if item['id'] == channel),
                     people=[people[uid] for uid in save.senders], replies=save.replies)
        return {}

    async def events(self, request: Request):
        raw = await body(request)
        webhooks.authenticate(request.headers, raw, [SimpleNamespace(source=self.app)])
        try:
            payload = json.loads(raw.decode(), object_pairs_hook=webhooks.unique_fields)
            if payload.get('api_app_id', self.app.appId) != self.app.appId:
                raise HTTPException(403, 'Event not allowed.')
            if payload['type'] == 'url_verification':
                challenge = payload['challenge']
                if not isinstance(challenge, str) or not 1 <= len(challenge) <= 1024:
                    raise ValueError
                return PlainTextResponse(challenge)
            if payload['type'] != 'event_callback' or payload['event']['type'] != 'app_mention':
                return Response()
            team = webhooks.EVENT_ID.validate_python(payload['team_id'])
            channel = webhooks.EVENT_ID.validate_python(payload['event']['channel'])
            route = self.profiles.lookup(team, channel)
            if not route:
                return Response()
            message = route.source.parse(payload)
            if isinstance(message, Response):
                return message
            secret = self.app.clientSecret.get_secret_value()
            if secret in message['text'] or secret in message['eventId']:
                raise ValueError
        except (KeyError, ValueError, TypeError, AttributeError, RecursionError):
            raise HTTPException(400, 'Invalid Slack event.') from None
        return await self.profiles.enqueue(route, message)

    async def allowed(self, route, sender) -> bool:
        # Check live membership off the Events API acknowledgement path. Only
        # definitive denials drop a delivery; transient Slack failures can retry.
        state = self.profiles.slack_state(route)
        if not state or sender not in route.source.senders:
            return False
        account, crew, _ = json.loads(route.scope)
        token = self.bot(state, account, crew)
        missing = {state['installer'], state['botUser'], sender}
        try:
            async with asyncio.timeout(10):
                async for uid in pages('conversations.members', token, 'members', channel=state['channel']['id']):
                    missing.discard(uid)
                    if not missing:
                        return self.profiles.slack_state(route) == state
        except HTTPException as error:
            if error.status_code != 403:
                raise
        except (TimeoutError, KeyError, TypeError, AttributeError, ValueError):
            raise HTTPException(502, 'Unable to verify Slack membership.') from None
        return False

    def token(self, route, message):
        state = self.profiles.slack_state(route)
        if not route.replies or not state or not state.get('replies'):
            raise ValueError('Slack replies disabled')
        now = time.monotonic()
        self.grants = {key: grant for key, grant in self.grants.items() if grant.expires > now}
        # A retry of the same durable inbox entry must not mint another attempt.
        for key, grant in self.grants.items():
            if (grant.scope, grant.event) == (route.scope, message['eventId']):
                if grant.policy != route.policy:
                    raise ValueError('Slack authorization changed')
                return key
        if len(self.grants) >= 4096:
            raise ValueError('Slack replies busy')
        key = secrets.token_hex(32)
        self.grants[key] = Reply(route.scope, route.policy, message['eventId'],
                                 message['sender'], *message['conversation'], now + 900)
        return key

    async def mcp(self, request: Request):
        auth = request.headers.getlist('authorization')
        if (len(auth) != 1 or not re.fullmatch('Bearer [a-f0-9]{64}', auth[0]) or 'origin' in request.headers):
            raise HTTPException(401, 'Invalid reply authorization.')
        raw = await body(request)
        grant = self.grants.get(auth[0][7:])
        if not grant or grant.used or grant.expires <= time.monotonic():
            raise HTTPException(401, 'Reply authorization expired.')
        route = self.profiles.lookup(grant.team, grant.channel)
        if (not route or not route.replies or (route.scope, route.policy) != (grant.scope, grant.policy)
                or grant.sender not in route.source.senders):
            raise HTTPException(403, 'Reply authorization revoked.')
        state = self.profiles.slack_state(route)
        if not state or not state.get('replies'):
            raise HTTPException(403, 'Replies disabled.')
        if request.headers.getlist('mcp-protocol-version') not in ([], [PROTOCOL]):
            raise HTTPException(400, 'Unsupported MCP version.')
        try:
            rpc = json.loads(raw.decode(), object_pairs_hook=webhooks.unique_fields)
            method, params = rpc['method'], rpc.get('params', {})
            if rpc['jsonrpc'] != '2.0' or not isinstance(params, dict):
                raise ValueError
            if method == 'notifications/initialized' and 'id' not in rpc:
                return Response(status_code=202)
            if type(rpc['id']) is not int:
                raise ValueError
        except (KeyError, ValueError, TypeError, RecursionError):
            raise HTTPException(400, 'Invalid MCP request.') from None
        envelope = {'jsonrpc': '2.0', 'id': rpc['id']}
        if method == 'initialize' and params.get('protocolVersion') == PROTOCOL:
            result = {'protocolVersion': PROTOCOL, 'capabilities': {'tools': {}},
                      'serverInfo': {'name': 'sos-slack-reply', 'version': '1'}}
        elif method == 'tools/list':
            result = {'tools': [TOOL]}
        elif method == 'tools/call':
            grant.used = True
            args = params.get('arguments')
            if (set(params) != {'name', 'arguments'} or params['name'] != TOOL['name']
                    or not isinstance(args, dict) or set(args) != {'text'} or not isinstance(args['text'], str)):
                return {**envelope, 'error': {'code': -32602, 'message': 'Invalid Slack reply.'}}
            account, crew, _ = json.loads(grant.scope)
            try:
                text = args['text']
                secrets_in_scope = (auth[0][7:], route.key.get_secret_value(), self.app.secret.get_secret_value(),
                                    self.app.clientSecret.get_secret_value())
                if (not text.strip() or '\0' in text or len(text.encode()) > 8000
                        or re.search(r'\bxox[baprs]-[A-Za-z0-9-]+', text) or any(s in text for s in secrets_in_scope)):
                    raise ValueError
                if (not await self.allowed(route, grant.sender) or grant.expires <= time.monotonic()
                        or not state.get('replies') or route.policy != grant.policy):
                    raise ValueError
                await api('chat.postMessage', self.bot(state, account, crew), channel=grant.channel,
                          thread_ts=grant.thread, text=escape(text, quote=False), mrkdwn=False, parse='none',
                          link_names=False, unfurl_links=False, unfurl_media=False)
            except (HTTPException, ValueError):
                return {**envelope, 'error': {'code': -32603, 'message': 'Slack reply not confirmed.'}}
            result = {'content': [{'type': 'text', 'text': 'Sent.'}]}
        else:
            return {**envelope, 'error': {'code': -32601, 'message': 'Unsupported method.'}}
        return {**envelope, 'result': result}
