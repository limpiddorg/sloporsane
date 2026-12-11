"""Private worker TLS and revocable browser access to the managed web app."""

import asyncio
from collections import defaultdict
from datetime import datetime, timedelta, timezone
import hashlib
import secrets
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
from websockets.exceptions import WebSocketException


MAX_FRAME = 16 * 1024 * 1024
PRIVATE_ORIGIN = 'http://127.0.0.1:8000'
ASSETS = Path('/var/run/sos-web-assets')
TLS = Path('/etc/sos-web-tls')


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


class ManagedWeb:
    def __init__(self):
        self.tls = ssl.create_default_context(cafile=str(TLS / 'workers-ca.pem'))
        self.tls.load_cert_chain(TLS / 'portal.crt', TLS / 'portal.key')
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.sessions = {}
        self.tabs = defaultdict(dict)
        self.expiry_timers = {}
        self.active = set()
        self.slots = asyncio.Semaphore(32)

    def sign_in(self, expires):
        now = time.time()
        self.sessions = {key: end for key, end in self.sessions.items() if end > now}
        if len(self.sessions) >= 4096:
            raise OverflowError('Too many portal sessions')
        key = secrets.token_hex(32)
        self.sessions[key] = expires
        return key

    def valid(self, key):
        return self.sessions.get(key, 0) > time.time()

    @staticmethod
    def binding(key):
        return hashlib.sha256(('webapp:' + key).encode()).hexdigest()

    async def revoke(self, key):
        self.sessions.pop(key, None)
        if timer := self.expiry_timers.pop(key, None):
            timer.cancel()
        tabs = self.tabs.pop(key, {})
        for _, closing in tabs.values():
            closing.set()
        if tabs:
            async with httpx.AsyncClient(verify=self.tls, trust_env=False, timeout=3) as client:
                await asyncio.gather(*(client.post(f'https://{host}:8444/managed/release', content=identity)
                                       for identity, (host, _) in tabs.items()), return_exceptions=True)

    async def open(self, socket, key, tab, worker):
        identity = str(uuid.uuid5(uuid.NAMESPACE_URL, f'{key}:{tab}'))
        if self.slots.locked() or identity in self.active or (len(self.tabs.get(key, {})) >= 32 and identity not in self.tabs[key]):
            await socket.close(code=1013)
            return
        self.active.add(identity)
        closing = asyncio.Event()
        try:
            async with self.slots:
                if not self.valid(key):
                    await socket.close(code=1008)
                    return
                if key not in self.expiry_timers:
                    self.expiry_timers[key] = asyncio.get_running_loop().call_later(
                        max(0, self.sessions[key] - time.time()), lambda: asyncio.create_task(self.revoke(key)))
                self.tabs[key][identity] = (worker.web_host, closing)
                await socket.accept()
                code = 1013
                reason = 'The daemon web app is unavailable. Try again shortly.'
                try:
                    async with asyncio.timeout(max(0, self.sessions.get(key, 0) - time.time())):
                        async with connect(f'wss://{worker.web_host}:8444/sos?client={identity}', ssl=self.tls,
                                           origin=PRIVATE_ORIGIN, proxy=None, open_timeout=5, close_timeout=1,
                                           max_size=MAX_FRAME, max_queue=4) as upstream:
                            if closing.is_set():
                                await asyncio.wait_for(upstream.send('{"type":"integration.close"}'), 2)
                                raise ValueError('Portal session revoked during connection')
                            tasks = [asyncio.create_task(self.from_browser(socket, upstream)),
                                     asyncio.create_task(self.to_browser(socket, upstream)),
                                     asyncio.create_task(closing.wait())]
                            try:
                                done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                                for task in done:
                                    task.result()
                                if closing.is_set():
                                    code, reason = 4401, 'Sign in again from the portal.'
                            finally:
                                for task in tasks:
                                    task.cancel()
                                await asyncio.gather(*tasks, return_exceptions=True)
                except WebSocketDisconnect:
                    return
                except (TimeoutError, OSError, WebSocketException, ValueError):
                    if not self.valid(key):
                        code, reason = 4401, 'Sign in again from the portal.'
                        await self.revoke(key)
                if not self.valid(key):
                    code, reason = 4401, 'Sign in again from the portal.'
                try:
                    await socket.close(code=code, reason=reason)
                except (WebSocketDisconnect, OSError, RuntimeError):
                    pass
        finally:
            self.active.discard(identity)
            if self.tabs.get(key, {}).get(identity) == (worker.web_host, closing):
                # The worker bounds detached integrations with a ten-second reload grace.
                asyncio.get_running_loop().call_later(12, self.forget, key, identity, closing)

    def forget(self, key, identity, closing):
        tabs = self.tabs.get(key)
        if tabs and identity in tabs and tabs[identity][1] is closing:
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
            await asyncio.wait_for(upstream.send(text), 5)

    @staticmethod
    async def to_browser(socket, upstream):
        async for text in upstream:
            if not isinstance(text, str):
                raise ValueError('WebSocket text required')
            await asyncio.wait_for(socket.send_text(text), 5)
