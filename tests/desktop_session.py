"""Exercise the full agent -> journal -> attached viewer path with a loopback provider."""

import base64
from contextlib import ExitStack, chdir
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
import tempfile
from threading import Thread

from daemon_recovery_test import daemon, free_port, receive, send, wait_for_socket
from daemon_service_test import TOKEN, receive_message, send_message, upgrade


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        message, finish = {'content': 'Fixture'}, 'stop'
        if data.get('tools') and self.server.width:
            if not any(item['role'] == 'tool' for item in data['messages']):
                args = {'action': 'start', 'width': self.server.width, 'height': 720}
                message = {'tool_calls': [{'id': 'start', 'type': 'function', 'function': {
                    'name': 'desktop', 'arguments': json.dumps(args)}}]}
                finish = 'tool_calls'
        elif data.get('tools'):
            index = self.server.step
            self.server.step += 1
            requests = [('desktop', {'action': 'start'}), ('mcp_desktop_screenshot_', {}),
                        ('mcp_desktop_screenshot_', {'share': True, 'savePath': '../invalid.png'}),
                        ('mcp_desktop_screenshot_', {'share': True, 'savePath': 'shared.png',
                         'region': {'x': 10, 'y': 5, 'width': 200, 'height': 100}}), ('desktop', {'action': 'stop'})]
            if index < 2:
                # The custom provider has no vision declaration. Submit one tool
                # batch before the next generation checks image capabilities.
                message = {'tool_calls': []}
                for i, (prefix, args) in enumerate(requests[:1] if not index else requests[1:], start=index):
                    name = next(item['function']['name'] for item in data['tools'] if item['function']['name'].startswith(prefix))
                    message['tool_calls'].append({'id': f'call-{i}', 'type': 'function', 'function': {
                        'name': name, 'arguments': json.dumps(args)}})
                finish = 'tool_calls'
        body = json.dumps({'choices': [{'message': message, 'finish_reason': finish}]}).encode()
        self.send_response(200)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def spectate(port, session, desktop_id):
    with socket.create_connection(('127.0.0.1', port), timeout=10) as client, client.makefile('rb') as stream:
        assert upgrade(port, client, stream, TOKEN) == 101
        assert receive_message(stream)['info']['desktop_view']

        def request(action, expected='desktop.view', **fields):
            send_message(client, dict(type='desktop.view', requestId='watch', sessionId=session, action=action, **fields))
            reply = receive_message(stream)
            assert reply['type'] == expected and reply['requestId'] == 'watch', reply['type']
            return reply

        request('status', 'request.failed')  # Knowing the id does not attach this peer.
        send_message(client, dict(type='session.attach', requestId='join', sessionId=session))
        while True:
            reply = receive_message(stream)
            assert reply['type'] != 'request.failed', reply.get('error')
            assert desktop_id not in json.dumps(reply), reply['type']
            if reply['type'] == 'session.attached':
                break
        assert request('status')['desktopId'] == desktop_id
        assert not request('status', anchor='past', groupId='sub_1')['active']
        assert not request('frame', desktopId='stale')['active']
        for action in ('take', 'input', 'release', 'start', 'stop'):
            request(action, 'request.failed')
        request('frame', 'request.failed', desktopId=desktop_id, tool='key', arguments={'chord': 'Return'})
        frame = request('frame', desktopId=desktop_id)
        assert frame['sessionId'] == session and frame['desktopId'] == desktop_id and frame['active']
        assert frame['data'].startswith('iVBOR') and 'control' not in frame
        assert (frame['width'], frame['height']) == (1440, 900)
        assert 'data' not in request('status')


def run(root, stack):
    workspace = root / 'workspace'
    workspace.mkdir()
    server = stack.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), Provider))
    server.step = 0
    server.width = 0
    Thread(target=server.serve_forever, daemon=True).start()
    stack.callback(server.shutdown)
    config = root / 'config/sos/config.json'
    config.parent.mkdir(parents=True)
    config.write_text(json.dumps({'provider': 'custom-test', 'model': 'mock', 'reasoning': 'none',
        'custom_providers': {'custom-test': {'name': 'Fixture', 'base_url': f'http://127.0.0.1:{server.server_port}'}}}))
    config.chmod(0o600)
    env = dict(os.environ, HOME=str(root), NO_PROXY='127.0.0.1', **{f'XDG_{key}_HOME': str(root / key.lower())
               for key in ('CONFIG', 'DATA', 'CACHE', 'STATE')})
    path = Path('daemon.sock')
    tokens = root / 'data/sos/daemon-token-digests'
    tokens.parent.mkdir(parents=True)
    tokens.touch(mode=0o600)
    tokens.write_text(hashlib.sha256(TOKEN.encode()).hexdigest() + '\n')
    port = free_port()
    process = stack.enter_context(daemon(['--remote-port', port, '--workspace', workspace, path, 'sessions'], env))
    wait_for_socket(path, process)

    def begin():
        client = stack.enter_context(socket.socket(socket.AF_UNIX))
        client.settimeout(20)
        client.connect(path.name)
        stream = stack.enter_context(client.makefile('rwb', buffering=0))
        assert receive(stream, 'daemon.ready')['info']['desktop_view']
        send(stream, 'integration.configure', workspace=str(workspace), mode='slop')
        receive(stream, 'integration.configured')
        send(stream, 'message.send', text='Inspect the desktop', mode='slop', workspace=str(workspace))
        return stream, receive(stream, 'session.created')['session']['id']

    stream, session = begin()
    results = []
    desktop_id = None
    while True:
        event = json.loads(stream.readline())
        if event['type'] == 'execution.failed' and event.get('code') == 'image_input':
            break
        assert event['type'] not in ('execution.failed', 'request.failed'), event
        if event['type'] == 'permission.requested':
            if len(results) < 2:
                send(stream, 'desktop.view', sessionId=session, action='status')
                status = receive(stream, 'desktop.view')
                assert status['active'] == bool(results) and 'data' not in status
            if len(results) == 1 and not desktop_id:
                desktop_id = status['desktopId']
                send(stream, 'desktop.view', sessionId='0' * 32, action='frame', desktopId=desktop_id)
                assert json.loads(stream.readline())['type'] == 'request.failed'
                for _ in range(2):  # disconnect and reconnect while the agent still owns the screen
                    spectate(port, session, desktop_id)
            send(stream, 'permission.reply', permissionId=event['permissionId'], decision='yes')
        if event['type'] == 'harness.message_arrived':
            for message in event['messages']:
                if message['role'] == 'tool':
                    assert all('data' not in image for image in message.get('images', []))
                    results.append(message)
        if event['type'] == 'execution.completed':
            break
    assert len(results) == 5, results
    saved = (workspace / 'shared.png').read_bytes()
    (workspace / 'shared.png').unlink()
    image_id = 'img_' + hashlib.sha256(saved).hexdigest()
    for i, message in enumerate(results):
        result = message['content'][0]
        assert result['isError'] == (i == 2), result
        assert result['metadata'].get('desktop_image') == (image_id if i == 3 else None), result
    assert desktop_id
    send(stream, 'desktop.view', sessionId=session, action='frame', desktopId=desktop_id)
    assert not receive(stream, 'desktop.view')['active']
    send(stream, 'desktop.image', sessionId=session, id=image_id)
    image = receive(stream, 'desktop.image')['image']
    assert base64.b64decode(image['data']) == saved and image['width'] == 200 and image['height'] == 100
    for sid, identifier in [(session, results[1]['images'][0]['id']), ('0' * 32, image_id)]:
        send(stream, 'desktop.image', sessionId=sid, id=identifier)
        assert json.loads(stream.readline())['type'] == 'request.failed'

    # Two conversations in one workspace, both still open after execution.completed.
    screens = []
    for width in (960, 1280):
        server.width = width
        stream, session = begin()
        permission = receive(stream, 'permission.requested')
        send(stream, 'permission.reply', permissionId=permission['permissionId'], decision='yes')
        receive(stream, 'execution.completed')
        send(stream, 'desktop.view', sessionId=session, action='status')
        screens.append((stream, session, receive(stream, 'desktop.view')['desktopId'], width))
    for index, (stream, session, screen, width) in enumerate(screens):
        other = screens[1 - index]
        send(stream, 'desktop.view', sessionId=other[1], action='frame', desktopId=other[2])
        assert json.loads(stream.readline())['type'] == 'request.failed'
        send(stream, 'desktop.view', sessionId=session, action='frame', desktopId=other[2])
        assert not receive(stream, 'desktop.view')['active']
        send(stream, 'desktop.view', sessionId=session, action='frame', desktopId=screen)
        assert receive(stream, 'desktop.view')['width'] == width


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(dir='.') as directory, chdir(directory), ExitStack() as stack:
        run(Path.cwd(), stack)
