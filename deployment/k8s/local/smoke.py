import asyncio
import base64
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import secrets
import shlex
import socket
import ssl
import subprocess
import time
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import build_opener, HTTPSHandler, HTTPCookieProcessor, ProxyHandler, Request

from sos_tui.client import DaemonClient
from websockets.exceptions import ConnectionClosed, InvalidStatus
from websockets.sync.client import connect as websocket_connect


ROOT = Path(__file__).resolve().parents[3]
STATE = ROOT / 'build-ai/k8s'
PORTAL = 'https://portal.sos.test:18443'
KUBE = ['kubectl', '--kubeconfig', str(STATE / 'kubeconfig'), '-n', 'sos-deployment']
DAEMON_IMAGE = 'sos-remote-daemon:dev'
ALTERNATE_IMAGE = 'default-sos-remote-image:dev'


class Browser:
    def __init__(self):
        self.context = ssl.create_default_context(cafile=str(STATE / 'tls.crt'))
        self.cookies = CookieJar()
        self.http = build_opener(ProxyHandler({}), HTTPSHandler(context=self.context), HTTPCookieProcessor(self.cookies))

    def get(self, url, fields=None):
        data = urlencode(fields).encode() if fields is not None else None
        headers = {'Origin': PORTAL} if data is not None else {}
        with self.http.open(Request(url, data=data, headers=headers), timeout=15) as response:
            return response.geturl(), response.read().decode()

    def login(self, name):
        credentials = json.loads((STATE / 'credentials.json').read_text())
        login = 'admin' if name == 'admin' else f'{name}@example.test'
        password = 'admin' if name == 'admin' else credentials[name]
        self.get(PORTAL + '/api/auth/login', {'username': login, 'password': password})
        return self.dashboard()

    def dashboard(self):
        return json.loads(self.get(PORTAL + '/api/daemon')[1])

    def action(self, dashboard, action, **fields):
        return self.get(f'{PORTAL}/actions/{action}', {'csrf': dashboard['csrf'], **fields})[1]

    def terminal(self, *, origin=PORTAL, query=''):
        headers = {'Cookie': '; '.join(f'{item.name}={item.value}' for item in self.cookies)}
        return websocket_connect(PORTAL.replace('https:', 'wss:') + '/api/terminal' + query,
                                 ssl=self.context, proxy=None, origin=origin, additional_headers=headers)


def check_terminal(browser, name, other_name):
    for client, options in ((Browser(), {}), (browser, {'origin': 'https://other.invalid'}),
                            (browser, {'query': f'?pod={other_name}'})):
        try:
            with client.terminal(**options):
                raise AssertionError('The terminal accepted an unauthorized handshake')
        except InvalidStatus as error:
            assert error.response.status_code == 403
    with browser.terminal() as stream:
        assert stream.recv(timeout=15) == 'ready'
        stream.send('{"cols":80,"rows":24}')
        stream.send(b'hostname; pwd; id -u; stty size; exit\r')
        output = bytearray()
        until = time.monotonic() + 15
        while time.monotonic() < until:
            try:
                output.extend(stream.recv(timeout=max(0, until - time.monotonic())))
            except ConnectionClosed as error:
                assert error.rcvd and error.rcvd.code == 1000
                break
        lines = bytes(output).splitlines()
        assert any(line.startswith(name.encode() + b'-') for line in lines), output
        assert {b'/data/workspace', b'10001', b'24 80'}.issubset(lines), output


def check_stopped_terminal(browser):
    with browser.terminal() as stream:
        try:
            stream.recv(timeout=15)
        except ConnectionClosed as error:
            assert error.rcvd and error.rcvd.code == 1013 and 'running' in error.rcvd.reason
        else:
            raise AssertionError('The terminal opened with the VM stopped')


def rejected(operation, code):
    try:
        operation()
    except HTTPError as error:
        assert error.code == code, error.code
    else:
        raise AssertionError(f'Expected HTTP {code}')


def check_logs(browser, other_name):
    assert 'Sos Portal | Logs' in browser.get(PORTAL + '/logs')[1]
    assert browser.dashboard()['runtime']['started_at']
    url = PORTAL + '/api/daemon/logs'
    rejected(lambda: Browser().get(url), 401)
    rejected(lambda: browser.get(f'{url}?pod={other_name}'), 400)
    entries = json.loads(browser.get(url)[1])
    assert 0 < len(entries) <= 200 and all(set(row) == {'timestamp', 'level', 'message'} for row in entries)


def status(browser, expected, deadline=120, *, vm='Ready'):
    until = time.monotonic() + deadline
    while time.monotonic() < until:
        dashboard = browser.dashboard()
        if dashboard['status'] == expected and dashboard['vm_status'] == vm:
            return dashboard
        time.sleep(2)
    raise AssertionError(f'VM/daemon did not reach {vm}/{expected}')


def worker_name(endpoint):
    return endpoint.split('://', 1)[1].split('.', 1)[0]


def issue(browser, page, *, expires_in='never'):
    label = 'Integration test ' + secrets.token_hex(4)
    token = json.loads(browser.action(page, 'issue', name=label, expires_in=expires_in))['token']
    assert len(token) == 64 and all(char in '0123456789abcdef' for char in token)
    dashboard = browser.dashboard()
    entry = next(item for item in dashboard['tokens'] if item['name'] == label)
    if expires_in == 'never':
        assert entry['expires_at'] is None
    else:
        remaining = entry['expires_at'] - time.time()
        assert abs(remaining - int(expires_in) * 86400) < 60
    assert token not in json.dumps(dashboard)
    return entry['id'], token


def kubectl(*args, **kwargs):
    return subprocess.check_output([*KUBE, *args], text=True, timeout=130, **kwargs)


def guest_command(name, *args):
    client = "import os,sys; sys.path.insert(0,'/usr/local/lib/sos'); from bridge import ssh; os.execvp('ssh', [*ssh(),sys.argv[1]])"
    return ['exec', '-i', f'deployment/{name}', '-c', 'daemon', '--', 'python3', '-c', client, shlex.join(args)]


def ready_pod(name):
    pods = json.loads(kubectl('get', 'pods', '-l', f'sos.dev/worker={name},app.kubernetes.io/component=daemon', '-o', 'json'))['items']
    pod, = pods
    assert not pod['metadata'].get('deletionTimestamp')
    daemon = next(item for item in pod['status']['containerStatuses'] if item['name'] == 'daemon')
    assert daemon['ready']
    image = next(item['image'] for item in pod['spec']['containers'] if item['name'] == 'daemon')
    return pod['metadata']['uid'], image, daemon['imageID']


def change_image(browser, page, name, image):
    expected_id = subprocess.check_output(['docker', 'image', 'inspect', '--format', '{{.Id}}', image],
                                          text=True, timeout=15).strip()
    if page['image'] != image:
        browser.action(page, 'change-image', image=image)
    elif ready_pod(name)[2] != expected_id:
        browser.action(page, 'restart')
    else:
        return page
    kubectl('rollout', 'status', f'deployment/{name}', '--timeout=120s')
    page = status(browser, 'Ready')
    _, actual_image, actual_id = ready_pod(name)
    assert page['image'] == image
    assert (actual_image, actual_id) == (image, expected_id)
    return page


def expire_token(name, token_id):
    # The portal only issues multi-day lifetimes. Move this key's expiry into
    # the past without removing its digest or changing the cluster clock.
    secret = json.loads(kubectl('get', 'secret', name, '-o', 'json'))
    tokens = json.loads(base64.b64decode(secret['data']['tokens']))
    entry = tokens[token_id]
    old_line = f"{entry['digest']} {entry['expires_at']}"
    entry['expires_at'] = int(time.time()) - 60
    expired_line = f"{entry['digest']} {entry['expires_at']}"
    digests = base64.b64decode(secret['data']['digests']).decode()
    assert old_line in digests.splitlines()
    digests = digests.replace(old_line + '\n', expired_line + '\n', 1)
    secret['data']['tokens'] = base64.b64encode(json.dumps(tokens).encode()).decode()
    secret['data']['digests'] = base64.b64encode(digests.encode()).decode()
    kubectl('replace', '-f', '-', input=json.dumps(secret))

    until = time.monotonic() + 120
    while time.monotonic() < until:
        mounted = kubectl('exec', f'deployment/{name}', '-c', 'daemon', '--',
                          'cat', '/var/run/sos-tokens/digests')
        if expired_line in mounted.splitlines():
            return
        time.sleep(2)
    raise AssertionError('The daemon did not receive the expired digest')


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
    with subprocess.Popen([*KUBE, *guest_command(name, 'python3', '-u', '-')],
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
    assert json.loads(Browser().get(PORTAL + '/api/auth')[1]) == {'password': True, 'sso': False}
    assert Browser().login('admin')['account'] == 'admin'
    print('Local manual-test account can sign in', flush=True)
    alice, bob = Browser(), Browser()
    try:
        Browser().login('excluded')
    except HTTPError as error:
        assert error.code == 401, error.code
    else:
        raise AssertionError('An unlisted account signed in')
    print('Native login rejects an unlisted account', flush=True)
    alice.login('alice')
    bob.login('bob')
    alice_page, bob_page = status(alice, 'Ready', 1200), status(bob, 'Ready', 1200)
    alice_endpoint = alice_page['endpoint']
    bob_endpoint = bob_page['endpoint']
    assert alice_endpoint != bob_endpoint
    print('Two local accounts provisioned distinct daemons', flush=True)

    try:
        alice.get(PORTAL + '/actions/stop', {'csrf': 'wrong'})
    except HTTPError as error:
        assert error.code == 403, error.code
    else:
        raise AssertionError('The portal accepted an invalid CSRF token')
    alice_name, bob_name = worker_name(alice_endpoint), worker_name(bob_endpoint)
    release_version = os.environ.get('SOS_TEST_RELEASE_VERSION')
    if release_version:
        image = f'ghcr.io/limpiddorg/sos-remote-daemon:{release_version}'
        for page, name in ((alice_page, alice_name), (bob_page, bob_name)):
            assert page['image'] == ready_pod(name)[1] == image
        print('Published chart provisioned the expected GHCR daemon image', flush=True)
    else:
        alice_page = change_image(alice, alice_page, alice_name, DAEMON_IMAGE)
        bob_page = change_image(bob, bob_page, bob_name, DAEMON_IMAGE)
    kubectl(*guest_command(alice_name, 'sudo', '-n', 'docker', 'info'))
    kubectl(*guest_command(alice_name, 'docker', 'compose', 'version'))
    print('The guest supports sudo, Docker and Compose', flush=True)
    assert alice_page['terminal_enabled'] and bob_page['terminal_enabled']
    check_terminal(alice, alice_name, bob_name)
    check_terminal(bob, bob_name, alice_name)
    print('Terminal sessions use the signed-in account, a non-root shell and the requested size', flush=True)
    check_logs(alice, bob_name)
    print('Daemon logs are available only for the signed-in account', flush=True)
    alice_token_id, alice_token = issue(alice, alice_page)
    bob_token_id, bob_token = issue(bob, bob_page)
    timed_id, timed_token = issue(alice, alice_page, expires_in='7')

    async def verify():
        bob_client = await connect(bob_endpoint, bob_token)
        await bob_client.close()
        await connect(bob_endpoint, alice_token, expected=False, deadline=20)
        timed_client = await connect(alice_endpoint, timed_token)
        await timed_client.close()
        return await check_sessions(alice_endpoint, alice_token, alice_name)
    try:
        session_id = asyncio.run(verify())
        expire_token(alice_name, timed_id)
        asyncio.run(connect(alice_endpoint, timed_token, expected=False, deadline=20))
    finally:
        alice.action(alice_page, 'revoke', token_id=timed_id)
    print('TLS, token isolation and session resume passed', flush=True)
    check_managed_web(alice, bob, session_id)
    alice_page = alice.dashboard()
    print('A previously accepted timed token is rejected after expiry', flush=True)

    marker = f'/data/workspace/test-marker-{session_id}'
    kubectl(*guest_command(alice_name, 'touch', marker))
    subprocess.run([*KUBE, 'exec', f'deployment/{bob_name}', '-c', 'daemon', '--', 'python3', '-c',
                    'import socket, sys; sock = socket.socket(); sock.settimeout(3); '
                    'assert sock.connect_ex((sys.argv[1], 8080)) != 0, "A daemon can reach another daemon directly"',
                    f'{alice_name}.sos-deployment.svc.cluster.local'], check=True)
    print('NetworkPolicy blocks direct cross-daemon connections', flush=True)

    def volume_uid():
        return kubectl('get', 'pvc', alice_name, '-o', 'jsonpath={.metadata.uid}')

    def recovery_epoch():
        return kubectl('get', 'deployment', alice_name, '-o',
                       'jsonpath={.spec.template.spec.containers[?(@.name=="daemon")].env[?(@.name=="SOS_SESSION_RECOVERY_EPOCH")].value}')

    previous_epoch = recovery_epoch()
    instance = kubectl('get', 'vmi', alice_name + '-vm', '-o', 'jsonpath={.metadata.uid}')
    alice.action(alice_page, 'stop')
    stopped = status(alice, 'Stopped')
    check_terminal(alice, alice_name, bob_name)
    assert instance == kubectl('get', 'vmi', alice_name + '-vm', '-o', 'jsonpath={.metadata.uid}')
    rejected(lambda: alice.action(stopped, 'delete-volume', confirmation='DELETE'), 409)
    rejected(lambda: alice.get(PORTAL + '/api/daemon/logs'), 409)
    assert alice.dashboard()['status'] == 'Stopped'
    alice.action(stopped, 'start')
    page = status(alice, 'Ready')
    epoch = recovery_epoch()
    assert epoch and epoch != previous_epoch, 'Stop/Start must invalidate prior turns'
    kubectl(*guest_command(alice_name, 'test', '-f', marker))
    alice.action(page, 'stop-vm')
    stopped = status(alice, 'Stopped', vm='Stopped')
    check_stopped_terminal(alice)
    rejected(lambda: alice.action(stopped, 'start'), 409)
    alice.action(stopped, 'start-vm')
    booted = status(alice, 'Stopped', 300)
    alice.action(booted, 'start')
    page = status(alice, 'Ready', 300)
    epoch = recovery_epoch()
    kubectl(*guest_command(alice_name, 'test', '-f', marker))
    async def resumed_after_restart():
        client = await connect(alice_endpoint, alice_token)
        try:
            attached = await exchange(client, 'session.attach', 'session.attached', sessionId=session_id)
            assert attached['sessionId'] == session_id and attached['messageCount'] > 0
        finally:
            await client.close()
    asyncio.run(resumed_after_restart())
    print('Stop/Start preserves files and sessions', flush=True)

    if not release_version:
        claim = volume_uid()
        pod_uid, _, image_id = ready_pod(alice_name)
        page = change_image(alice, page, alice_name, ALTERNATE_IMAGE)
        new_pod_uid, _, new_image_id = ready_pod(alice_name)
        assert new_pod_uid != pod_uid and new_image_id != image_id
        assert claim and volume_uid() == claim
        assert recovery_epoch() == epoch, 'Image changes must preserve recovery eligibility'
        kubectl(*guest_command(alice_name, 'test', '-f', marker))
        asyncio.run(resumed_after_restart())
        print('Changing the daemon image replaces the pod and preserves the volume, files and session', flush=True)
        page = change_image(alice, page, alice_name, DAEMON_IMAGE)
    kubectl(*guest_command(alice_name, 'rm', marker))

    alice.action(page, 'revoke', token_id=alice_token_id)
    bob.action(bob_page, 'revoke', token_id=bob_token_id)
    asyncio.run(connect(alice_endpoint, alice_token, expected=False))
    print('Revocation blocks new connections', flush=True)


def check_managed_web(alice, bob, session_id):
    import re
    import uuid

    assert Browser().get(PORTAL + '/webapp/')[0].endswith('/?open=webapp')
    rejected(lambda: Browser().get(PORTAL + '/assets/not-authorized.js'), 401)
    rejected(lambda: Browser().get(PORTAL + '/sos-video.js'), 401)
    root = PORTAL.replace('https:', 'wss:') + '/webapp/ws'

    def prepare(browser):
        page = browser.dashboard()
        name = worker_name(page['endpoint'])
        if 'web' not in kubectl('get', 'deployment', name, '-o', 'jsonpath={.spec.template.spec.containers[*].name}').split():
            claim = kubectl('get', 'pvc', name, '-o', 'jsonpath={.metadata.uid}')
            token_ids = {item['id'] for item in page['tokens']}
            browser.action(page, 'stop')
            page = status(browser, 'Stopped')
            rejected(lambda: browser.get(PORTAL + '/webapp/'), 503)
            browser.action(page, 'start')
            page = status(browser, 'Ready')
            assert claim == kubectl('get', 'pvc', name, '-o', 'jsonpath={.metadata.uid}')
            assert token_ids == {item['id'] for item in page['tokens']}
        html = browser.get(PORTAL + '/webapp/')[1]
        assert 'name="sos-account"' not in html
        assert 'data-reconnect="1"' in html
        binding = re.search(r'name="sos-managed" content="([0-9a-f]{64})"', html)[1]
        asset = re.search(r'src="(/assets/[^"\s]+\.js)"', html)[1]
        assert len(browser.get(PORTAL + asset)[1]) > 100
        with browser.http.open(PORTAL + '/sos-video.js', timeout=15) as response:
            assert response.status == 200 and response.geturl() == PORTAL + '/sos-video.js'
            assert response.headers.get_content_type() in ('text/javascript', 'application/javascript')
            assert response.read() == (ROOT / 'integrations/web/frontend/sos-video.js').read_bytes()
        cookies = '; '.join(f'{item.name}={item.value}' for item in browser.cookies)
        return binding, cookies

    def connect_web(binding, cookies, *, client=None, origin=PORTAL, extra='', protocol=None):
        return websocket_connect(f'{root}?client={client or uuid.uuid4()}&view={binding}{extra}', origin=origin,
                                 subprotocols=[protocol] if protocol else None,
                                 ssl=alice.context, proxy=None, additional_headers={'Cookie': cookies}, open_timeout=10)

    def expect_denied(binding, cookies, **kwargs):
        try:
            with connect_web(binding, cookies, **kwargs):
                raise AssertionError('Managed web accepted an unauthorized handshake')
        except InvalidStatus as error:
            assert error.response.status_code == 403

    def sessions(stream):
        stream.send('{"type":"session.list","requestId":"sessions"}')
        while True:
            value = json.loads(stream.recv(timeout=10))
            if value.get('requestId') == 'sessions':
                assert value['type'] == 'session.listed'
                return {item['id'] for item in value['sessions']}

    a_view, a_cookie = prepare(alice)
    b_view, b_cookie = prepare(bob)
    alice_worker = alice.dashboard()['worker_name']
    bob_worker = bob.dashboard()['worker_name']
    # Even from a reachable pod, the private port requires the portal client
    # certificate and its server certificate must identify the selected worker.
    probe = '''
import socket, ssl, sys
host, other = sys.argv[1:]
root = '/etc/sos-web-tls/'
context = ssl.create_default_context(cafile=root + 'workers-ca.pem')
with socket.create_connection((host, 8444), timeout=5) as raw:
    with context.wrap_socket(raw, server_hostname=host) as stream:
        stream.sendall(b'GET /sos HTTP/1.1\\r\\nHost: local\\r\\nConnection: close\\r\\n\\r\\n')
        assert b' 400 ' in stream.recv(1024), 'The upstream accepted a client without a certificate'
context.load_cert_chain(root + 'portal.crt', root + 'portal.key')
with socket.create_connection((host, 8444), timeout=5) as raw:
    try:
        with context.wrap_socket(raw, server_hostname=other):
            raise AssertionError('The certificate matched a different worker')
    except ssl.SSLCertVerificationError:
        pass
'''
    kubectl('exec', 'deployment/sos-sos-portal', '-c', 'portal', '--', 'python', '-c', probe,
            f'{alice_worker}-web.sos-deployment.svc.cluster.local', f'{bob_worker}-web.sos-deployment.svc.cluster.local')
    expect_denied(a_view, b_cookie)
    expect_denied(a_view, a_cookie, origin='https://other.invalid')
    expect_denied(a_view, a_cookie, extra='&worker=other')
    tab = uuid.uuid4()
    page = uuid.uuid4()
    with connect_web(a_view, a_cookie, client=tab, protocol=f'sos.web.{page}.1') as old:
        assert json.loads(old.recv(timeout=10))['type'] == 'daemon.ready'
        expect_denied(a_view, a_cookie, client=tab, protocol=f'sos.web.{uuid.uuid4()}.2')
        expect_denied(a_view, a_cookie, client=tab)
        assert session_id in sessions(old)
        with connect_web(a_view, a_cookie, client=tab, protocol=f'sos.web.{page}.2') as resumed:
            assert resumed.subprotocol == f'sos.web.{page}.2'
            assert json.loads(resumed.recv(timeout=10))['type'] == 'daemon.ready'
            try:
                while True:
                    old.recv(timeout=10)
            except ConnectionClosed as error:
                assert error.rcvd and error.rcvd.code == 1000
            expect_denied(a_view, a_cookie, client=tab, protocol=f'sos.web.{page}.1')
            assert session_id in sessions(resumed)
            resumed.send('{"type":"integration.close","reason":"unload"}')
    with connect_web(b_view, b_cookie) as other, connect_web(a_view, a_cookie, client=tab) as first:
        assert json.loads(first.recv(timeout=10))['type'] == 'daemon.ready'
        assert json.loads(other.recv(timeout=10))['type'] == 'daemon.ready'
        assert session_id in sessions(first) and session_id not in sessions(other)
        with connect_web(a_view, a_cookie) as second:
            assert json.loads(second.recv(timeout=10))['type'] == 'daemon.ready'
        alice.action(alice.dashboard(), 'logout')
        try:
            first.recv(timeout=10)
        except ConnectionClosed as error:
            assert error.rcvd and error.rcvd.code == 4401
        else:
            raise AssertionError('Logout did not close the live web integration')
        assert session_id not in sessions(other)
    expect_denied(a_view, a_cookie, client=tab)
    alice.login('alice')
    print('Managed web serves authenticated assets, isolates two users and revokes live and stale logins', flush=True)


if __name__ == '__main__':
    os.environ['SSL_CERT_FILE'] = str(STATE / 'tls.crt')
    resolve = socket.getaddrinfo

    def local_dns(host, *args, **kwargs):
        return resolve('127.0.0.1' if isinstance(host, str) and host.endswith('.sos.test') else host, *args, **kwargs)

    with patch('socket.getaddrinfo', local_dns):
        main()
