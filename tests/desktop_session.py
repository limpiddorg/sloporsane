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

from daemon_recovery_test import daemon, receive, send, wait_for_socket


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        message, finish = {'content': 'Fixture'}, 'stop'
        if data.get('tools'):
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


def run(root, stack):
    workspace = root / 'workspace'
    workspace.mkdir()
    server = stack.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), Provider))
    server.step = 0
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
    process = stack.enter_context(daemon([path, 'sessions'], env))
    wait_for_socket(path, process)
    client = stack.enter_context(socket.socket(socket.AF_UNIX))
    client.settimeout(20)
    client.connect(path.name)
    stream = stack.enter_context(client.makefile('rwb', buffering=0))
    receive(stream, 'daemon.ready')
    send(stream, 'integration.configure', workspace=str(workspace), mode='slop')
    receive(stream, 'integration.configured')
    send(stream, 'message.send', text='Inspect the desktop', mode='slop', workspace=str(workspace))
    session = receive(stream, 'session.created')['session']['id']
    results = []
    while True:
        event = json.loads(stream.readline())
        if event['type'] == 'execution.failed' and event.get('code') == 'image_input':
            break
        assert event['type'] not in ('execution.failed', 'request.failed'), event
        if event['type'] == 'permission.requested':
            if len(results) == 1:
                for action, expected in [('frame', 'agent'), ('take', 'mine'), ('release', 'agent')]:
                    send(stream, 'desktop.view', sessionId=session, action=action)
                    frame = receive(stream, 'desktop.view')
                    assert frame['control'] == expected and frame['data'].startswith('iVBOR')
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
    send(stream, 'desktop.view', sessionId=session, action='frame')
    assert not receive(stream, 'desktop.view')['active']
    send(stream, 'desktop.image', sessionId=session, id=image_id)
    image = receive(stream, 'desktop.image')['image']
    assert base64.b64decode(image['data']) == saved and image['width'] == 200 and image['height'] == 100
    for sid, identifier in [(session, results[1]['images'][0]['id']), ('0' * 32, image_id)]:
        send(stream, 'desktop.image', sessionId=sid, id=identifier)
        assert json.loads(stream.readline())['type'] == 'request.failed'


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(dir='.') as directory, chdir(directory), ExitStack() as stack:
        run(Path.cwd(), stack)
