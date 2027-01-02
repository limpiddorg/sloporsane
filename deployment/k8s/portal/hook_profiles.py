"""Private, per-Crewmate managed routes alongside operator-provisioned hooks."""

import asyncio
import base64
import hashlib
import hmac
import json
import secrets
import sqlite3
from typing import Literal
from weakref import WeakValueDictionary

from cryptography.fernet import Fernet, InvalidToken
from fastapi import HTTPException, Request
from pydantic import Field, SecretStr, TypeAdapter
from websockets.exceptions import WebSocketException

from slack_profile import Save, SlackProfile
from webhooks import (EVENT_ID, ID, Generic, Identity, Route, Slack, StrictModel, Webhooks,
                      json_body, unique_fields)


class Action(StrictModel):
    action: Literal['get', 'connect', 'disconnect', 'options']


class Add(StrictModel):
    action: Literal['add']
    name: ID
    sender: ID
    conversation: ID


class Remove(StrictModel):
    action: Literal['remove']
    name: ID


class Options(StrictModel):
    action: Literal['options']
    channel: ID


ACTION = TypeAdapter(Action | Add | Remove | Options | Save)


def source_id():
    # Never rebind a previous dive when a name or Slack workspace is reused.
    return 'managed-' + secrets.token_hex(16)


class Custom(StrictModel):
    source: ID = Field(default_factory=source_id)
    secret: str = Field(default_factory=lambda: secrets.token_hex(32), repr=False)
    sender: ID
    conversation: ID


class Profile(StrictModel):
    identity: Identity
    account: ID
    crew: ID
    portal: str
    public: ID
    key: str = Field(default_factory=lambda: secrets.token_hex(32), repr=False)
    custom: dict[ID, Custom] = Field(default_factory=dict)
    slack: dict = Field(default_factory=dict, repr=False)
    slack_revision: int = 0

    @property
    def target(self):
        return self.account, self.crew


class HookProfiles(Webhooks):
    def __init__(self, settings, portal_url, managed_web, worker_for):
        super().__init__(settings.get('WEBHOOKS_FILE'), settings.get('SESSION_DB_PATH'), managed_web, worker_for)
        self.portal_url = portal_url
        self.worker_for = worker_for
        self.profiles = {}
        self.active = {}
        self.locks = WeakValueDictionary()
        self.channels = {}
        self.public = {}
        for public, routes in self.hooks.items():
            self.public[tuple(json.loads(routes[0].scope)[:2])] = public
            for route in routes:
                if isinstance(route.source, Slack):
                    for channel in route.source.channels:
                        self.channels[route.source.team, channel] = route
        key = hmac.digest(settings['SESSION_KEY'].encode(), b'sos:managed-hook-profiles:v1', 'sha256')
        self.cipher = Fernet(base64.urlsafe_b64encode(key))
        self.slack = SlackProfile(settings, portal_url, self.cipher)
        keys = {key for route in self.routes.values() for key in (route.source.secret, route.key)}
        if self.slack.app:
            if self.slack.app.secret in keys:
                raise ValueError('Slack signing secret already in use')
            keys.add(self.slack.app.secret)
        self.inbox.path.chmod(0o600)
        with self.inbox.transaction() as db:
            db.execute('''CREATE TABLE IF NOT EXISTS profiles (
                account TEXT, crew TEXT, data BLOB NOT NULL, PRIMARY KEY (account, crew))''')
            for account, crew, data in db.execute('SELECT account, crew, data FROM profiles'):
                try:
                    profile = Profile.model_validate_json(self.cipher.decrypt(data))
                    if profile.target != (account, crew) or profile.portal != portal_url:
                        raise ValueError
                    for value in (profile.key, *(item.secret for item in profile.custom.values())):
                        if SecretStr(value) in keys:
                            raise ValueError
                        keys.add(SecretStr(value))
                    try:
                        worker = worker_for(profile.identity)
                    except ValueError:
                        continue  # The portal account is no longer allowed.
                    if worker.name == account:
                        # If the operator rotated a shared URL, keep only the new
                        # one. The changed policy invalidates queued deliveries.
                        public = self.public.get(profile.target, profile.public)
                        if public != profile.public:
                            profile.public = public
                            db.execute('UPDATE profiles SET data=? WHERE account=? AND crew=?',
                                       (self.encrypt(profile), account, crew))
                        self.publish(profile, self.bindings(profile, worker.web_host))
                except (ValueError, InvalidToken, HTTPException):
                    raise ValueError('Invalid or conflicting managed webhook profile') from None

    def install(self, app, web_worker):
        app.post('/hooks/{public_id}', include_in_schema=False)(self.receive)
        self.slack.install(app, web_worker, self)

        @app.post('/webapp/crewmates/{crew}/hooks', include_in_schema=False)
        async def profile(crew: str, request: Request):
            worker = web_worker(request)
            binding = request.headers.getlist('x-sos-managed')
            if (request.headers.getlist('origin') != [self.portal_url] or len(binding) != 1
                    or not hmac.compare_digest(binding[0].encode(), self.web.binding(request.session['sid']).encode())):
                raise HTTPException(403, 'Invalid web app session.')
            try:
                EVENT_ID.validate_python(crew)
                data = json.loads((await json_body(request)).decode(), object_pairs_hook=unique_fields)
                if request.query_params:
                    raise ValueError
                ACTION.validate_python(data)
            except (ValueError, RecursionError):
                raise HTTPException(400, 'Invalid webhook settings.') from None
            async with self.lock((worker.name, crew)):
                web_worker(request)
                result = await self.update(worker, crew, request, data)
                web_worker(request)
                return result

    def lock(self, target):
        return self.locks.setdefault(target, asyncio.Lock())

    def bindings(self, profile, host):
        sources = [Generic(kind='json', name=item.source, secret=item.secret,
                           senders=[item.sender], conversations=[item.conversation])
                   for item in profile.custom.values()]
        if slack := self.slack.source(profile.slack):
            sources.append(slack.model_copy(update={'name': 'managed-' + slack.name}))
        routes = []
        for source in sources:
            scope = json.dumps([*profile.target, source.name])
            is_slack = isinstance(source, Slack)
            replies = is_slack and profile.slack['replies']
            revision = profile.slack_revision if is_slack else 0
            rules = f'{profile.public}:{revision}:' + source.model_dump_json(exclude={'secret'})
            routes.append(Route(scope, hashlib.sha256(rules.encode()).hexdigest(), host,
                                SecretStr(profile.key), source, managed=True, replies=replies))
        return routes

    def check(self, profile, routes):
        public = self.public.get(profile.target)
        if public != profile.public and (public or profile.public in self.hooks):
            raise HTTPException(409, 'Webhook already configured.')
        for route in routes:
            current = self.routes.get(route.scope)
            if current and not current.managed:
                raise HTTPException(409, 'Webhook source already configured.')
            if isinstance(source := route.source, Slack):
                owner = self.channels.get((source.team, source.channels[0]))
                if owner and (not owner.managed or owner.scope != route.scope):
                    raise HTTPException(409, 'Slack channel already configured.')

    def unbind(self, target, public):
        for route in self.active.pop(target, []):
            del self.routes[route.scope]
            if isinstance(source := route.source, Slack):
                del self.channels[source.team, source.channels[0]]
            else:
                public.remove(route)

    def retire(self, target):
        # Called under the target's lock only after a correlated missing-owner
        # response. Operator-provisioned routes sharing this URL survive.
        with self.inbox.transaction() as db:
            db.execute('DELETE FROM profiles WHERE account=? AND crew=?', target)
        profile = self.profiles.pop(target)
        self.slack.cancel(*target)
        public = self.hooks.get(profile.public)
        if public is not None:
            self.unbind(target, public)
            if not public:
                del self.hooks[profile.public]
                del self.public[target]

    def publish(self, profile, routes, *, persist=False):
        # Single portal process. Check ownership again after asynchronous worker
        # provisioning and swap the complete route set without yielding.
        self.check(profile, routes)
        if persist:
            self.store(profile)
        public = self.hooks.setdefault(profile.public, [])
        self.unbind(profile.target, public)
        self.active[profile.target] = routes
        self.public[profile.target] = profile.public
        self.profiles[profile.target] = profile
        for route in routes:
            self.routes[route.scope] = route
            if isinstance(source := route.source, Slack):
                self.channels[source.team, source.channels[0]] = route
            else:
                public.append(route)

    def encrypt(self, profile):
        return self.cipher.encrypt(profile.model_dump_json().encode())

    def store(self, profile):
        data = self.encrypt(profile)
        try:
            with self.inbox.transaction() as db:
                db.execute('INSERT OR REPLACE INTO profiles VALUES (?, ?, ?)', (*profile.target, data))
        except sqlite3.Error:
            raise HTTPException(503, 'Webhook settings unavailable.') from None

    def lookup(self, team, channel):
        route = self.channels.get((team, channel))
        return route if route and route.managed else None

    def slack_state(self, route):
        if not route or not isinstance(route.source, Slack) or self.routes.get(route.scope) != route:
            return None
        account, crew, _ = json.loads(route.scope)
        return self.profiles[account, crew].slack if route.managed else None

    async def connected(self, account, crew, state, valid):
        async with self.lock((account, crew)):
            current = self.profiles.get((account, crew))
            if not current or current.slack:
                raise HTTPException(409, 'Slack connection unavailable.')
            profile = current.model_copy(update={'slack': state})
            await self.configure(profile, self.worker_for(profile.identity).web_host, valid=valid)

    async def recheck_owner(self, profile):
        source = self.slack.source(profile.slack)
        if not source or not (owner := self.lookup(source.team, source.channels[0])):
            return
        account, crew, _ = json.loads(owner.scope)
        target = account, crew
        if account != profile.account or target == profile.target:
            return
        # Never wait for another crew's update while holding our own lock:
        # simultaneous channel swaps must conflict rather than deadlock.
        lock = self.lock(target)
        if lock.locked():
            raise HTTPException(409, 'Slack settings are being updated. Try again.')
        async with lock:
            if self.lookup(source.team, source.channels[0]) != owner:
                return
            try:
                await self.configure(self.profiles[target], owner.host)
            except HTTPException as error:
                if error.status_code != 404:
                    raise

    async def configure(self, profile, host, *, revoke=False, valid=None):
        routes = self.bindings(profile, host)
        self.check(profile, routes)
        if revoke and profile.target in self.profiles:
            # Even if the worker has stopped, retire old signatures, queued
            # deliveries and outstanding reply capabilities immediately.
            self.publish(profile, routes, persist=True)
        sources = [{'source': r.source.name, 'senders': r.source.senders, 'replies': r.replies,
                    'scope': [r.source.team, r.source.channels[0]] if isinstance(r.source, Slack) else []}
                   for r in routes]
        try:
            async with asyncio.timeout(12), self.connection(host) as socket:
                if profile.target not in self.profiles:
                    # A lost acknowledgement must not lose the key pinned by the worker.
                    empty = profile.model_copy(update={'custom': {}, 'slack': {}})
                    self.store(empty)
                    self.profiles[profile.target] = empty
                reply = await self.command(socket, type='crewmate.webhookProfile', crewmateId=profile.crew,
                                           account=profile.account, key=profile.key, portal=self.portal_url,
                                           sources=sources)
                if reply.get('type') == 'crewmate.webhookMissing':
                    self.retire(profile.target)
                    raise HTTPException(404, 'Crewmate no longer available.')
                if reply.get('type') != 'crewmate.webhookConfigured':
                    raise HTTPException(409, 'Could not configure this Crewmate.')
        except (OSError, sqlite3.Error, WebSocketException, ValueError, KeyError, TypeError, AttributeError, RecursionError):
            raise HTTPException(503, 'Crewmate unavailable. Check that the worker is running.') from None
        if valid is not None and not valid():
            raise HTTPException(409, 'Slack connection expired.')
        changed = profile != self.profiles.get(profile.target)
        if changed or profile.target not in self.active:
            self.publish(profile, routes, persist=changed)

    async def update(self, worker, crew, request, data):
        target = worker.name, crew
        if current := self.profiles.get(target):
            profile = current.model_copy(deep=True)
        else:
            session = request.session
            method = session.get('method') or 'oidc'
            identity = Identity(method=method, subject=session['subject'],
                                email=session['email'] if method == 'oidc' else None)
            profile = Profile(identity=identity, account=worker.name, crew=crew, portal=self.portal_url,
                              public=self.public.get(target) or secrets.token_urlsafe(24))
        extra = {}
        action = data['action']
        if action == 'add':
            if data['name'] in profile.custom or len(profile.custom) >= 32:
                raise HTTPException(409, 'Choose an unused name or remove an existing source.')
            item = Custom(sender=data['sender'], conversation=data['conversation'])
            profile.custom[data['name']] = item
            extra['secret'] = item.secret
        elif action == 'remove':
            if not profile.custom.pop(data['name'], None):
                raise HTTPException(404, 'Unknown custom source.')
        elif action != 'get':
            if action == 'connect' and profile.slack:
                raise HTTPException(409, 'Disconnect Slack before reconnecting.')
            extra = await self.slack.action(request, worker.name, crew, profile.slack, data)
        revoke = action in ('remove', 'disconnect')
        if action == 'save' and current and current.slack != profile.slack:
            await self.recheck_owner(profile)
            # Do not resurrect old capabilities when a previous selection is restored.
            profile.slack_revision += 1
            revoke = (current.slack.get('channel', {}).get('id') == data['channel']
                      and (current.slack['replies'] or not data['replies'])
                      and set(data['senders']) <= {p['id'] for p in current.slack['people']})
        await self.configure(profile, worker.web_host, revoke=revoke)
        return {'url': f'{self.portal_url}/hooks/{profile.public}',
                'custom': [{'name': name, 'sender': item.sender, 'conversation': item.conversation}
                           for name, item in profile.custom.items()],
                'slack': self.slack.view(profile.slack), **extra}
