import asyncio
from html.parser import HTMLParser
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import subprocess
import time
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import urlencode, urljoin
from urllib.request import build_opener, HTTPSHandler, HTTPCookieProcessor, ProxyHandler, Request

from sos_tui.client import DaemonClient


ROOT = Path(__file__).resolve().parents[3]
STATE = ROOT / 'build-ai/k8s'
PORTAL = 'https://portal.sos.test:18443'
KUBE = ['kubectl', '--kubeconfig', str(STATE / 'kubeconfig'), '-n', 'sos-deployment']


class Forms(HTMLParser):
    def __init__(self, html):
        super().__init__()
        self.forms = []
        self.feed(html)

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == 'form':
            self.forms.append((attrs.get('action') or '', {}))
        if tag == 'input' and self.forms and attrs.get('name'):
            self.forms[-1][1][attrs['name']] = attrs.get('value') or ''


class Browser:
    def __init__(self):
        context = ssl.create_default_context(cafile=str(STATE / 'tls.crt'))
        self.http = build_opener(ProxyHandler({}), HTTPSHandler(context=context), HTTPCookieProcessor(CookieJar()))

    def get(self, url, fields=None):
        data = urlencode(fields).encode() if fields is not None else None
        with self.http.open(Request(url, data=data), timeout=15) as response:
            return response.geturl(), response.read().decode()

    def login(self, name):
        url, page = self.get(PORTAL + '/login')
        action, fields = next(form for form in Forms(page).forms if 'password' in form[1])
        credentials = json.loads((STATE / 'credentials.json').read_text())
        login = 'admin' if name == 'admin' else f'{name}@example.test'
        password = 'admin' if name == 'admin' else credentials[name]
        return self.get(urljoin(url, action), {**fields, 'login': login, 'password': password})[1]

    def action(self, page, action, **fields):
        csrf = value(r'name="csrf" value="([^"]+)"', page)
        return self.get(f'{PORTAL}/actions/{action}', {'csrf': csrf, **fields})[1]


def value(pattern, page):
    match = re.search(pattern, page)
    if not match:
        raise AssertionError(f'Expected page field {pattern}')
    return match[1]


def status(browser, expected, deadline=120):
    until = time.monotonic() + deadline
    while time.monotonic() < until:
        _, page = browser.get(PORTAL)
        if value(r'Status: <strong>(\w+)</strong>', page) == expected:
            return page
        time.sleep(2)
    raise AssertionError(f'Daemon did not reach {expected}')


def worker_name(endpoint):
    return endpoint.split('://', 1)[1].split('.', 1)[0]


def issue(browser, page):
    label = 'Integration test ' + secrets.token_hex(4)
    issued = browser.action(page, 'issue', name=label)
    token_id = value(rf'{label}\s+<input[^\n]*\n\s*<input[^>]+name="token_id" value="([^"]+)"', issued)
    token = value(r'id="issued-token">([a-f0-9]{64})<', issued)
    assert token not in browser.get(PORTAL)[1]
    return token_id, token


async def connect(endpoint, token, *, expected=True, deadline=120):
    until = time.monotonic() + deadline
    while time.monotonic() < until:
        client = DaemonClient('/unused.sock', endpoint=endpoint, token=token)
        try:
            await client.connect()
            if expected:
                return client
            await client.close()
        except ConnectionError as error:
            if not expected and 'rejected the bearer token' in str(error):
                return None
        await asyncio.sleep(2)
    raise AssertionError(f'Unexpected authentication result for {endpoint}')


async def exchange(client, kind, expected, **fields):
    await client.send({'type': kind, 'requestId': kind, **fields})
    async with asyncio.timeout(20):
        while True:
            event = await client.receive()
            if event['type'] == expected:
                return event
            if event['type'] in ('request.failed', 'execution.failed'):
                raise AssertionError(event.get('error', event['type']))


async def check_sessions(endpoint, token, name):
    client = await connect(endpoint, token)
    fixture = Path(__file__).with_name('provider.py').read_bytes()
    with subprocess.Popen([*KUBE, 'exec', '-i', f'deployment/{name}', '-c', 'daemon', '--', 'python3', '-u', '-'],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as provider:
        try:
            provider.stdin.write(fixture)
            provider.stdin.close()
            line = await asyncio.wait_for(asyncio.to_thread(provider.stdout.readline), 15)
            port = int(line)
            event = await exchange(client, 'provider.create', 'provider.listed', name='Test provider ' + secrets.token_hex(4),
                                   base_url=f'http://127.0.0.1:{port}/v1', key='fixture-key')
            provider_id = event['created_provider']
            await exchange(client, 'provider.select', 'provider.selected', provider=provider_id)
            await exchange(client, 'model.list', 'model.listed')
            await exchange(client, 'model.select', 'model.selected', provider=provider_id, model='test-model')
            event = await exchange(client, 'message.send', 'execution.completed', text='Write a test response', mode='sane')
            session_id = event['sessionId']
            await client.close()
            client = await connect(endpoint, token)
            await exchange(client, 'session.attach', 'session.attached', sessionId=session_id)
            return session_id
        finally:
            await client.close()
            if provider.poll() is None:
                provider.terminate()


def main():
    assert 'Signed in as admin' in Browser().login('admin')
    print('Local manual-test account can sign in', flush=True)
    alice, bob = Browser(), Browser()
    try:
        Browser().login('excluded')
    except HTTPError as error:
        assert error.code == 403, error.code
    else:
        raise AssertionError('An unlisted account signed in')
    print('OIDC rejects an unlisted account', flush=True)
    alice.login('alice')
    bob.login('bob')
    alice_page, bob_page = status(alice, 'Ready'), status(bob, 'Ready')
    alice_endpoint = value(r'Endpoint: <code>(wss://[^<]+)', alice_page)
    bob_endpoint = value(r'Endpoint: <code>(wss://[^<]+)', bob_page)
    assert alice_endpoint != bob_endpoint
    print('Two OIDC accounts provisioned distinct daemons', flush=True)

    try:
        alice.get(PORTAL + '/actions/stop', {'csrf': 'wrong'})
    except HTTPError as error:
        assert error.code == 403, error.code
    else:
        raise AssertionError('The portal accepted an invalid CSRF token')
    alice_token_id, alice_token = issue(alice, alice_page)
    bob_token_id, bob_token = issue(bob, bob_page)
    alice_name, bob_name = worker_name(alice_endpoint), worker_name(bob_endpoint)
    async def verify():
        bob_client = await connect(bob_endpoint, bob_token)
        await bob_client.close()
        await connect(bob_endpoint, alice_token, expected=False, deadline=20)
        return await check_sessions(alice_endpoint, alice_token, alice_name)
    session_id = asyncio.run(verify())
    print('TLS, token isolation and session resume passed', flush=True)

    subprocess.run([*KUBE, 'exec', f'deployment/{alice_name}', '-c', 'daemon', '--', 'touch', '/data/workspace/test-marker'], check=True)
    subprocess.run([*KUBE, 'exec', f'deployment/{bob_name}', '-c', 'daemon', '--', 'python3', '-c',
                    'import socket, sys; sock = socket.socket(); sock.settimeout(3); '
                    'assert sock.connect_ex((sys.argv[1], 8080)) != 0, "A daemon can reach another daemon directly"',
                    f'{alice_name}.sos-deployment.svc.cluster.local'], check=True)
    print('NetworkPolicy blocks direct cross-daemon connections', flush=True)
    alice.action(alice_page, 'stop')
    stopped = status(alice, 'Stopped')
    alice.action(stopped, 'start')
    page = status(alice, 'Ready')
    subprocess.run([*KUBE, 'exec', f'deployment/{alice_name}', '-c', 'daemon', '--', 'test', '-f', '/data/workspace/test-marker'], check=True)
    async def resumed_after_restart():
        client = await connect(alice_endpoint, alice_token)
        try:
            await exchange(client, 'session.attach', 'session.attached', sessionId=session_id)
        finally:
            await client.close()
    asyncio.run(resumed_after_restart())
    print('Stop/Start preserves files and sessions', flush=True)

    alice.action(page, 'revoke', token_id=alice_token_id)
    bob.action(bob_page, 'revoke', token_id=bob_token_id)
    asyncio.run(connect(alice_endpoint, alice_token, expected=False))
    print('Revocation blocks new connections', flush=True)


if __name__ == '__main__':
    os.environ['SSL_CERT_FILE'] = str(STATE / 'tls.crt')
    resolve = socket.getaddrinfo

    def local_dns(host, *args, **kwargs):
        return resolve('127.0.0.1' if isinstance(host, str) and host.endswith('.sos.test') else host, *args, **kwargs)

    with patch('socket.getaddrinfo', local_dns):
        main()
