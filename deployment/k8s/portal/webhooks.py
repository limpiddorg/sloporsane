"""Authenticated external events. Neither the URL nor the caller selects a worker command."""

import asyncio
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass
import hashlib
import hmac
import json
import logging
from pathlib import Path
import re
import sqlite3
import time
from typing import Annotated, Literal
import uuid

from fastapi import HTTPException, Request, Response
from pydantic import BaseModel, ConfigDict, Field, SecretStr, TypeAdapter
from websockets.exceptions import WebSocketException

from hook_inbox import Inbox


LOGGER = logging.getLogger(__name__)
MAX_BODY = 64 * 1024
ID = Annotated[str, Field(pattern=r'^[A-Za-z0-9_-]{1,128}$')]
EVENT_ID = TypeAdapter(ID)
Allowlist = Annotated[list[ID], Field(min_length=1)]


def unique_fields(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError
    return obj


class StrictModel(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True, hide_input_in_errors=True)


class Message(StrictModel):
    eventId: ID
    conversationId: ID
    sender: ID
    text: str


class Source(StrictModel):
    name: ID
    secret: SecretStr = Field(min_length=32, max_length=256)
    senders: Allowlist


class Generic(Source):
    kind: Literal['json']
    conversations: Allowlist

    def parse(self, payload):
        message = Message.model_validate(payload)
        if message.sender not in self.senders or message.conversationId not in self.conversations:
            raise HTTPException(403, 'Event not allowed.')
        return {'eventId': message.eventId, 'conversation': [message.conversationId],
                'sender': message.sender, 'text': message.text}


class Slack(Source):
    kind: Literal['slack']
    app: ID
    team: ID
    channels: Allowlist
    botUser: ID

    def parse(self, payload):
        if payload['type'] == 'url_verification':
            # Slack can omit both app and team for the signed handshake.
            if payload.get('api_app_id', self.app) != self.app or payload.get('team_id', self.team) != self.team:
                raise HTTPException(403, 'Event not allowed.')
            challenge = payload['challenge']
            if not isinstance(challenge, str) or not 1 <= len(challenge) <= 1024:
                raise ValueError
            return Response(challenge, media_type='text/plain')
        if payload['type'] != 'event_callback' or payload['api_app_id'] != self.app or payload['team_id'] != self.team:
            raise HTTPException(403, 'Event not allowed.')
        event = payload['event']
        if not isinstance(event, dict):
            raise ValueError
        # Acknowledge ignored deliveries so Slack doesn't retry edits, bots or echoes.
        if (event['type'] not in ('app_mention', 'message') or event.get('hidden')
                or any(key in event for key in ('subtype', 'bot_id', 'bot_profile', 'app_id'))
                or event.get('user') == self.botUser):
            return Response()
        if (event.get('team', self.team) != self.team or event['channel'] not in self.channels
                or event['user'] not in self.senders):
            raise HTTPException(403, 'Event not allowed.')
        root = event.get('thread_ts', event['ts'])
        if not re.fullmatch(r'[0-9]{1,16}\.[0-9]{1,12}', root):
            raise ValueError
        return {'eventId': EVENT_ID.validate_python(payload['event_id']),
                'conversation': [self.team, event['channel'], root], 'sender': event['user'], 'text': event['text']}


class Hook(StrictModel):
    publicId: str = Field(pattern=r'^[A-Za-z0-9_-]{22,128}$')
    crewmateId: ID
    sources: list[Slack | Generic] = Field(min_length=1)


class Identity(StrictModel):
    method: Literal['password', 'oidc']
    subject: str = Field(min_length=1)
    email: str | None = None


class Account(Identity):
    workerKey: SecretStr
    hooks: list[Hook] = Field(min_length=1)


@dataclass
class Route:
    scope: str
    policy: str
    host: str
    key: SecretStr
    source: Source
    managed: bool = False
    replies: bool = False


def authenticate(headers, raw, routes):
    slack = 'x-slack-signature' in headers
    if slack == ('x-sos-signature' in headers):
        raise HTTPException(401, 'Invalid webhook signature.')
    stamp, signature, version, kind = (('x-slack-request-timestamp', 'x-slack-signature', 'v0', 'slack') if slack
                                        else ('x-sos-timestamp', 'x-sos-signature', 'v1', 'json'))
    timestamps, signatures = headers.getlist(stamp), headers.getlist(signature)
    if (len(timestamps) != 1 or len(signatures) != 1 or not re.fullmatch('[0-9]{1,12}', timestamps[0])
            or abs(int(time.time()) - int(timestamps[0])) > 300 or not signatures[0].isascii()):
        raise HTTPException(401, 'Invalid webhook signature.')
    signed = f'{version}:{timestamps[0]}:'.encode() + raw
    for route in routes:
        if route.source.kind == kind:
            digest = hmac.new(route.source.secret.get_secret_value().encode(), signed, 'sha256').hexdigest()
            if hmac.compare_digest(signatures[0], f'{version}={digest}'):
                return route
    raise HTTPException(401, 'Invalid webhook signature.')


async def json_body(request):
    types = request.headers.getlist('content-type')
    if len(types) != 1 or types[0].partition(';')[0].strip().lower() != 'application/json':
        raise HTTPException(415, 'Expected JSON.')
    raw = bytearray()
    async for chunk in request.stream():
        if len(raw) + len(chunk) > MAX_BODY:
            raise HTTPException(413, 'Request too large.')
        raw.extend(chunk)
    return raw


class Webhooks:
    def __init__(self, path, session_path, managed_web, worker_for):
        if not managed_web or not session_path or session_path == ':memory:':
            raise ValueError('Webhooks require managed web and persistent portal storage')
        self.web = managed_web
        self.hooks = {}
        self.routes = {}
        try:
            config = json.loads(Path(path).read_text(), object_pairs_hook=unique_fields) if path else []
            workers, targets, secrets = set(), set(), set()
            for account in TypeAdapter(list[Account]).validate_python(config):
                worker = worker_for(account)
                key = account.workerKey.get_secret_value()
                if worker.name in workers or key in secrets or not re.fullmatch('[a-f0-9]{64}', key):
                    raise ValueError
                workers.add(worker.name)
                secrets.add(key)
                for hook in account.hooks:
                    target = (worker.name, hook.crewmateId)
                    if target in targets or hook.publicId in self.hooks:
                        raise ValueError
                    targets.add(target)
                    self.hooks[hook.publicId] = []
                    for source in hook.sources:
                        scope = json.dumps([*target, source.name])
                        secret = source.secret.get_secret_value()
                        # Signing keys cannot be shared: Slack signatures don't bind the URL.
                        if scope in self.routes or secret in secrets:
                            raise ValueError
                        secrets.add(secret)
                        rules = hook.publicId + ':' + source.model_dump_json(exclude={'secret'})
                        route = Route(scope, hashlib.sha256(rules.encode()).hexdigest(), worker.web_host,
                                      account.workerKey, source)
                        self.hooks[hook.publicId].append(route)
                        self.routes[scope] = route
        except (ValueError, RecursionError, TypeError):
            raise ValueError('Invalid webhook configuration or duplicate binding') from None
        self.inbox = Inbox(Path(session_path).with_name('webhooks.sqlite'))

    async def receive(self, public_id: str, request: Request):
        if public_id not in self.hooks or request.query_params:
            raise HTTPException(404, 'Unknown webhook.')
        # The trusted ingress terminates TLS and must overwrite X-Forwarded-Proto.
        if (request.headers.getlist('x-forwarded-proto') or [request.url.scheme]) != ['https']:
            raise HTTPException(400, 'HTTPS required.')
        raw = await json_body(request)
        route = authenticate(request.headers, raw, self.hooks.get(public_id, []))
        try:
            payload = json.loads(raw.decode(), object_pairs_hook=unique_fields)
            message = route.source.parse(payload)
        except (KeyError, ValueError, TypeError, RecursionError):
            raise HTTPException(400, 'Invalid webhook event.') from None
        return await self.enqueue(route, message)

    async def enqueue(self, route, message):
        try:
            if isinstance(message, Response):
                return message
            text = message['text']
            if not isinstance(text, str) or not text.strip() or '\0' in text or len(text.encode()) > 8000:
                raise ValueError
            for value in (text, message['eventId']):
                if (route.source.secret.get_secret_value() in value or route.key.get_secret_value() in value
                        or re.search(r'\bxox[baprs]-[A-Za-z0-9-]+', value)):
                    raise ValueError
        except (KeyError, ValueError, TypeError, RecursionError):
            raise HTTPException(400, 'Invalid webhook event.') from None
        try:
            await asyncio.to_thread(self.inbox.enqueue, route.scope, route.policy, message)
        except (sqlite3.Error, OverflowError):
            raise HTTPException(503, 'Webhook inbox unavailable.') from None
        self.inbox.ready.set()
        return Response()

    @asynccontextmanager
    async def connection(self, host):
        async with self.web.worker_connection(host, str(uuid.uuid4())) as socket:
            try:
                ready = json.loads(await socket.recv())
                if ready['type'] != 'daemon.ready' or ready['protocolVersion'] != 7:
                    raise ValueError
                yield socket
            finally:
                # This is not a reloadable browser tab. Release even after a timeout
                # or invalid reply instead of occupying a slot for the reload grace.
                with suppress(OSError, WebSocketException):
                    await asyncio.wait_for(socket.send('{"type":"integration.close"}'), 1)

    @staticmethod
    async def command(socket, **data):
        request_id = str(uuid.uuid4())
        await socket.send(json.dumps(dict(data, requestId=request_id)))
        while True:
            reply = json.loads(await socket.recv())
            if reply.get('requestId') == request_id:
                return reply

    async def deliver(self, scope, policy, message):
        route = self.routes.get(scope)
        if not route or route.policy != policy:
            LOGGER.warning('Discarding webhook after route or allowlist change')
            return True
        account, crewmate, source = json.loads(scope)
        try:
            if route.managed and isinstance(route.source, Slack):
                if not await self.slack.allowed(route, message['sender']):
                    return True
            async with asyncio.timeout(12), self.connection(route.host) as socket:
                # The profile may have been revoked during the handshake.
                if self.routes.get(scope) != route:
                    return True
                if route.managed:
                    message = dict(message, managed=True)
                    if route.replies:
                        message['replyToken'] = self.slack.token(route, message)
                body = json.dumps({'account': account, 'crewmateId': crewmate, 'source': source, **message,
                                   'timestamp': int(time.time())}, separators=(',', ':'), ensure_ascii=False)
                signature = hmac.new(route.key.get_secret_value().encode(), body.encode(), 'sha256').hexdigest()
                reply = await self.command(socket, type='crewmate.ingest', body=body, signature=signature)
            if route.managed and reply.get('type') == 'crewmate.webhookMissing':
                target = account, crewmate
                async with self.lock(target):
                    # A late response cannot retire a different enrollment.
                    current = self.profiles.get(target)
                    if current and current.key == route.key.get_secret_value():
                        self.retire(target)
                return True
            return reply.get('type') == 'crewmate.ingested' and reply.get('status') in ('accepted', 'duplicate')
        except (OSError, WebSocketException, HTTPException, sqlite3.Error, ValueError, KeyError, TypeError,
                AttributeError, RecursionError):
            return False
