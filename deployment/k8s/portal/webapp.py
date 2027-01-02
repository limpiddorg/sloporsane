"""Private worker TLS and revocable browser access to the managed web app."""

import asyncio
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
import hashlib
import json
import logging
import re
import ssl
import time
import uuid
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, ed25519, ed448
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
from fastapi import WebSocketDisconnect
import httpx
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidStatus, WebSocketException

from webhooks import unique_fields


MAX_FRAME = 16 * 1024 * 1024
MAX_CONNECTIONS = 32
LOGGER = logging.getLogger('uvicorn.error')
# websockets' frame-level diagnostics can contain signed commands and private data.
WORKER_LOGGER = logging.Logger('sos.managed.worker')
WORKER_LOGGER.disabled = True
PRIVATE_ORIGIN = 'http://127.0.0.1:8000'
ASSETS = Path('/var/run/sos-web-assets')
TLS = Path('/etc/sos-web-tls')
LATEST_URL = 'https://limpidd.com/api/releases/latest'
STABLE_VERSION = re.compile(r'v?(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)')


async def fetch_release_version():
    try:
        async with asyncio.timeout(3), httpx.AsyncClient(trust_env=False) as client:
            async with client.stream('GET', LATEST_URL) as response:
                if response.status_code != 200:
                    return None
                body = bytearray()
                async for chunk in response.aiter_bytes():
                    if len(body) + len(chunk) > 16_384:
                        return None
                    body.extend(chunk)
        data = json.loads(body)
        version = data.get('version') if isinstance(data, dict) else None
        if isinstance(version, str) and STABLE_VERSION.fullmatch(version):
            return version
    except (httpx.HTTPError, OSError, ValueError, RecursionError):
        pass
    return None


def issue_worker_certificate(host):
    now = datetime.now(timezone.utc)
    ca = x509.load_pem_x509_certificate((TLS / 'workers-ca.pem').read_bytes())
    signer = serialization.load_pem_private_key((TLS / 'workers-ca-key.pem').read_bytes(), password=None)
    key = ec.generate_private_key(ec.SECP256R1())
    certificate = (x509.CertificateBuilder().subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, host.split('.')[0])]))
        .issuer_name(ca.subject).public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=5)).not_valid_after(min(ca.not_valid_after_utc, now + timedelta(days=365)))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName([x509.DNSName(host)]), critical=False)
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
        .sign(signer, None if isinstance(signer, (ed25519.Ed25519PrivateKey, ed448.Ed448PrivateKey)) else hashes.SHA256()))
    return {'tls.crt': certificate.public_bytes(serialization.Encoding.PEM).decode(),
            'tls.key': key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                         serialization.NoEncryption()).decode(),
            'portal-ca.pem': (TLS / 'portal-ca.pem').read_text()}


@dataclass
class WebTab:
    host: str
    page: str | None
    attempt: int
    replacing: bool = False
    closing: asyncio.Event = field(default_factory=asyncio.Event)
    detached: asyncio.Event = field(default_factory=asyncio.Event)


class ManagedWeb:
    def __init__(self, sessions):
        self.tls = ssl.create_default_context(cafile=str(TLS / 'workers-ca.pem'))
        self.tls.load_cert_chain(TLS / 'portal.crt', TLS / 'portal.key')
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.sessions = sessions
        self.tabs = defaultdict(dict)
        self.active = 0
        self.release_lock = asyncio.Lock()
        self.release_expires = 0
        self.release_version = None

    async def latest_version(self):
        async with self.release_lock:
            if time.monotonic() >= self.release_expires:
                self.release_version = await fetch_release_version()
                self.release_expires = time.monotonic() + (300 if self.release_version else 30)
            return self.release_version

    @staticmethod
    def binding(key):
        return hashlib.sha256(('webapp:' + key).encode()).hexdigest()

    async def release_tabs(self, key):
        tabs = self.tabs.pop(key, {})
        for tab in tabs.values():
            tab.closing.set()
        if tabs:
            async with httpx.AsyncClient(verify=self.tls, trust_env=False, timeout=3) as client:
                await asyncio.gather(*(client.post(f'https://{tab.host}:8444/managed/release', content=identity)
                                       for identity, tab in tabs.items()), return_exceptions=True)

    async def open(self, socket, key, tab, worker, page, attempt):
        identity = str(uuid.uuid5(uuid.NAMESPACE_URL, f'{key}:{tab}'))
        # Correlate retries without logging the browser or worker credentials.
        trace = hashlib.sha256(identity.encode()).hexdigest()[:10]

        async def reject(reason, code=1013):
            LOGGER.info('Managed WebSocket %s rejected: %s', trace, reason)
            await socket.close(code=code)

        previous = self.tabs.get(key, {}).get(identity)
        if previous and previous.replacing:
            return await reject('replacement in progress')
        if previous and page and page == previous.page and attempt <= previous.attempt:
            return await reject('stale attempt')
        if previous and not previous.detached.is_set():
            if not page or previous.page != page:
                return await reject('duplicate tab')
            # Stop the old pumps and wait for the worker close handshake, not the dead browser.
            previous.replacing = True
            previous.closing.set()
            try:
                await asyncio.wait_for(previous.detached.wait(), 8)
            except TimeoutError:
                return await reject('worker detach timeout')
            finally:
                previous.replacing = False
        # No await between checking ownership/capacity and registering the new transport.
        if not self.sessions.valid(key):
            return await reject('session ended', 1008)
        if self.active >= MAX_CONNECTIONS:
            return await reject('portal connection limit')
        if not previous and len(self.tabs.get(key, {})) >= MAX_CONNECTIONS:
            return await reject('session tab limit')
        current = WebTab(worker.web_host, page, attempt)
        self.tabs[key][identity] = current
        self.active += 1
        started = time.monotonic()
        outcome = 'interrupted'
        try:
            await socket.accept(subprotocol=f'sos.web.{page}.{attempt}' if page else None)
            LOGGER.info('Managed WebSocket %s accepted', trace)
            if not current.closing.is_set() and self.sessions.valid(key):
                async with self.sessions.watch(key):
                    outcome = await self.proxy(socket, key, identity, current)
        except WebSocketDisconnect as error:
            outcome = f'browser close code={error.code}'
            return
        except InvalidStatus as error:
            outcome = f'worker handshake HTTP {error.response.status_code}'
        except ConnectionClosed as error:
            outcome = f'worker close code={error.rcvd.code if error.rcvd else 1006}'
        except (OSError, WebSocketException, ValueError) as error:
            outcome = type(error).__name__
        finally:
            self.active -= 1
            current.detached.set()
            if self.tabs.get(key, {}).get(identity) is current:
                # The worker bounds detached integrations with a ten-second reload grace.
                asyncio.get_running_loop().call_later(12, self.forget, key, identity, current)
            expires = self.sessions.expiry(key)
            if expires <= time.time():
                outcome = 'session expired' if expires else 'session revoked'
            elif current.closing.is_set():
                outcome = 'replaced by reconnect'
            LOGGER.info('Managed WebSocket %s ended after %.3fs: %s', trace, time.monotonic() - started, outcome)
        if expires <= time.time():
            code, reason = 4401, 'Sign in again from the portal.'
            await self.release_tabs(key)
        elif current.closing.is_set():
            code, reason = 1000, 'Connection replaced.'
        else:
            code, reason = 1013, 'The daemon web app is unavailable. Try again shortly.'
        try:
            await asyncio.wait_for(socket.close(code=code, reason=reason), 2)
        except (WebSocketDisconnect, OSError, RuntimeError):
            pass

    def worker_connection(self, host, identity):
        # Pin the host as well as the TLS name: don't follow redirects to another worker.
        return connect(f'wss://{host}:8444/sos?client={identity}', ssl=self.tls, host=host,
                       origin=PRIVATE_ORIGIN, proxy=None, logger=WORKER_LOGGER, open_timeout=5, close_timeout=1,
                       max_size=MAX_FRAME, max_queue=4)

    async def proxy(self, socket, key, identity, current):
        async with self.worker_connection(current.host, identity) as upstream:
            if not self.sessions.valid(key):
                await asyncio.wait_for(upstream.send('{"type":"integration.close"}'), 2)
                return 'session ended during handshake'
            if current.closing.is_set():
                return 'replaced during handshake'
            tasks = [asyncio.create_task(self.from_browser(socket, upstream)),
                     asyncio.create_task(self.to_browser(socket, upstream)),
                     asyncio.create_task(current.closing.wait())]
            try:
                done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                for task in done:
                    task.result()
                return f'worker close code={upstream.close_code}'
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)

    def forget(self, key, identity, current):
        tabs = self.tabs.get(key)
        if tabs and tabs.get(identity) is current:
            del tabs[identity]
            if not tabs:
                self.tabs.pop(key, None)

    @staticmethod
    async def from_browser(socket, upstream):
        while True:
            message = await socket.receive()
            if message['type'] == 'websocket.disconnect':
                raise WebSocketDisconnect(message['code'])
            text = message.get('text')
            if text is None:
                raise ValueError('WebSocket text required')
            if len(text.encode()) > MAX_FRAME:
                raise ValueError('WebSocket frame too large')
            # Only portal-owned connections may provision or deliver webhooks.
            # Decode escaped keys and names, and reject ambiguous JSON before
            # forwarding the original frame to the native bridge.
            try:
                command = json.loads(text, object_pairs_hook=unique_fields)
            except (ValueError, RecursionError):
                raise ValueError('Invalid browser command') from None
            kind = command.get('type') if isinstance(command, dict) else None
            if not isinstance(kind, str) or not kind.isascii() or not kind.isprintable() or kind in (
                    'crewmate.webhookProfile', 'navigator.webhookProfile', 'crewmate.ingest', 'navigator.ingest'):
                raise ValueError('Invalid browser command')
            del command
            await asyncio.wait_for(upstream.send(text), 5)

    @staticmethod
    async def to_browser(socket, upstream):
        async for text in upstream:
            if not isinstance(text, str):
                raise ValueError('WebSocket text required')
            await asyncio.wait_for(socket.send_text(text), 5)
