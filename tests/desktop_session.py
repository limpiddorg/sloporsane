"""Exercise the full agent -> journal -> attached viewer path with a loopback provider."""

import base64
from contextlib import ExitStack, chdir
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from itertools import count
import json
import os
from pathlib import Path
from queue import Queue
import socket
import tempfile
from threading import Thread
import time

from daemon_edit_test import history
from daemon_recovery_test import daemon, free_port, receive, send, wait_for_socket
from daemon_service_test import TOKEN, receive_message, send_message, upgrade


def live_processes():
    # Linux may retain zombies until the container's init reaps them.
    for path in Path('/proc').glob('[0-9]*/stat'):
        try:
            name, fields = path.read_bytes().rsplit(b') ', 1)
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        state, parent, group = fields.split()[:3]
        if state != b'Z':
            yield int(parent), int(group), name.split(b'(', 1)[1]


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        message, finish = {'content': 'Fixture'}, 'stop'
        if data.get('tools'):
            # Hold each generation so the viewer can inspect the live desktop
            # and queue a follow-up before the final answer wins the race.
            self.server.catalogues.put({item['function']['name'] for item in data['tools']})
            calls = self.server.replies.get(timeout=20)
            if calls:
                message = {'tool_calls': []}
                for name, args in calls:
                    i = next(self.server.ids)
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
        assert 'pointer' in frame and 'clicks' not in frame
        assert 'data' not in request('status')


def run(root, stack):
    workspace = root / 'workspace'
    workspace.mkdir()
    server = stack.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), Provider))
    server.catalogues, server.replies, server.ids = Queue(), Queue(), count()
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
        send(stream, 'message.send', requestId='first', text='Inspect the desktop', mode='slop', workspace=str(workspace))
        return stream, receive(stream, 'session.created')['session']['id']

    stream, session = begin()

    def view(action='status', **fields):
        send(stream, 'desktop.view', sessionId=session, action=action, **fields)
        return receive(stream, 'desktop.view')

    def check_closed():
        assert view()['active'] is False
        assert not any((root / 'cache/sos/desktops').iterdir())

    def start(**geometry):
        tools = server.catalogues.get(timeout=20)
        assert 'desktop' in tools and not any(name.startswith('mcp_desktop_') for name in tools)
        server.replies.put([('desktop', {'action': 'start', **geometry})])
        permission = receive(stream, 'permission.requested')
        assert not view()['active']
        send(stream, 'permission.reply', permissionId=permission['permissionId'], decision='yes')
        result = receive(stream, 'harness.message_arrived')['messages'][0]['content'][0]
        assert not result['isError'], result
        tools = server.catalogues.get(timeout=20)
        status = view()
        assert status['active'] and 'data' not in status
        frame = view('frame', desktopId=status['desktopId'])
        assert frame['active'] and 'control' not in frame and frame['data'].startswith('iVBOR')
        return tools

    first = start()
    desktop_id = view()['desktopId']
    send(stream, 'desktop.view', sessionId='0' * 32, action='frame', desktopId=desktop_id)
    assert json.loads(stream.readline())['type'] == 'request.failed'
    for _ in range(2):  # Disconnect and reconnect while the agent still owns the screen.
        spectate(port, session, desktop_id)
    actions = next(name for name in first if name.startswith('mcp_desktop_actions_'))
    previous = view('frame', desktopId=desktop_id, requestId='initial')
    point, edge = dict(x=100, y=150), dict(x=1439, y=899)
    server.replies.put([(actions, {'actions': [{'click': dict(**point, button=1, count=2)}, {'move': edge}]})])
    permission = receive(stream, 'permission.requested')
    send(stream, 'permission.reply', permissionId=permission['permissionId'], decision='yes')
    result = receive(stream, 'harness.message_arrived')['messages'][0]['content'][0]
    assert not result['isError'] and '"clicks"' not in json.dumps(result)
    assert actions in server.catalogues.get(timeout=20)
    frame = view('frame', desktopId=desktop_id, afterFrame=previous['requestId'])
    assert frame['pointer'] == edge and frame['clicks'] == [point, point]
    assert 'clicks' not in view('frame', desktopId=desktop_id, afterFrame=frame['requestId'])
    record = next(name for name in first if name.startswith('mcp_desktop_record_'))
    server.replies.put([(record, {'action': 'start', 'format': 'mp4'}),
                        (record, {'action': 'stop', 'savePath': 'finished.mp4'}),
                        (record, {'action': 'start', 'format': 'gif'})])
    for _ in range(3):
        permission = receive(stream, 'permission.requested')
        send(stream, 'permission.reply', permissionId=permission['permissionId'], decision='yes')
        result = receive(stream, 'harness.message_arrived')['messages'][0]['content'][0]
        assert not result['isError'], result
    assert record in server.catalogues.get(timeout=20)
    assert view('frame', desktopId=desktop_id)['active']
    group = next(group for parent, group, name in live_processes()
                 if parent == process.pid and name.startswith(b'dbus-run-session'[:15]))
    assert {b'Xtigervnc', b'xfce4-session', b'ffmpeg'} <= {name for _, pg, name in live_processes() if pg == group}
    send(stream, 'message.queue', requestId='next', sessionId=session, afterRequestId='first', text='Start again')
    receive(stream, 'message.queued')
    server.replies.put([])
    assert receive(stream, 'execution.completed')['continued'] == 'next'
    check_closed()
    for _ in range(100):
        if not any(pg == group for _, pg, _ in live_processes()):
            break
        time.sleep(0.01)
    else:
        raise AssertionError('The desktop process group survived turn completion')
    assert (workspace / 'finished.mp4').stat().st_size > 64
    assert not list(workspace.glob('*.gif'))

    second = start()
    assert not view('frame', desktopId=desktop_id)['active']
    assert record not in second
    shot = next(name for name in second if name.startswith('mcp_desktop_screenshot_'))
    server.replies.put([(shot, {})])
    receive(stream, 'permission.requested')
    send(stream, 'execution.cancel')
    receive(stream, 'execution.cancelled')
    check_closed()

    send(stream, 'message.send', text='Share a screenshot')
    receive(stream, 'message.accepted')
    capture = next(name for name in start() if name.startswith('mcp_desktop_screenshot_'))
    assert capture != shot
    # This provider has no vision declaration. The next generation fails
    # image preflight after the complete screenshot batch has been journaled.
    server.replies.put([(capture, {}), (capture, {'share': True, 'savePath': '../invalid.png'}),
                        (capture, {'share': True, 'savePath': 'shared.png',
                                   'region': {'x': 10, 'y': 5, 'width': 200, 'height': 100}})])
    results = []
    while True:
        event = json.loads(stream.readline())
        if event['type'] == 'execution.failed':
            assert event.get('code') == 'image_input', event
            break
        assert event['type'] not in ('execution.completed', 'execution.cancelled', 'request.failed'), event
        if event['type'] == 'permission.requested':
            send(stream, 'permission.reply', permissionId=event['permissionId'], decision='yes')
        if event['type'] == 'harness.message_arrived':
            for message in event['messages']:
                if message['role'] == 'tool':
                    assert all('data' not in image for image in message.get('images', []))
                    results.append(message)
    check_closed()
    assert len(results) == 3, results
    saved = (workspace / 'shared.png').read_bytes()
    (workspace / 'shared.png').unlink()
    image_id = 'img_' + hashlib.sha256(saved).hexdigest()
    for i, message in enumerate(results):
        result = message['content'][0]
        assert result['isError'] == (i == 1), result
        assert result['metadata'].get('desktop_image') == (image_id if i == 2 else None), result
        assert result['metadata'].get('desktop_save_path') == ('shared.png' if i == 2 else None), result
    send(stream, 'session.new')
    receive(stream, 'session.reset')
    records = history(stream, 'session.attach', sessionId=session)
    shared, = [row for row in records if row.get('desktopImages')]
    assert shared['desktopImages'] == [image_id] and shared['desktopSavePaths'] == ['shared.png']
    check_closed()
    send(stream, 'desktop.image', sessionId=session, id=image_id)
    image = receive(stream, 'desktop.image')['image']
    assert base64.b64decode(image['data']) == saved and image['width'] == 200 and image['height'] == 100
    for sid, identifier in [(session, results[0]['images'][0]['id']), ('0' * 32, image_id)]:
        send(stream, 'desktop.image', sessionId=sid, id=identifier)
        assert json.loads(stream.readline())['type'] == 'request.failed'

    # Hold both turns at a permission prompt so both desktops remain live.
    screens = []
    for width in (960, 1280):
        stream, session = begin()
        tools = start(width=width, height=720)
        shot = next(name for name in tools if name.startswith('mcp_desktop_screenshot_'))
        server.replies.put([(shot, {})])
        receive(stream, 'permission.requested')
        screens.append((stream, session, view()['desktopId'], width))
    for index, (stream, session, screen, width) in enumerate(screens):
        other = screens[1 - index]
        send(stream, 'desktop.view', sessionId=other[1], action='frame', desktopId=other[2])
        assert json.loads(stream.readline())['type'] == 'request.failed'
        send(stream, 'desktop.view', sessionId=session, action='frame', desktopId=other[2])
        assert not receive(stream, 'desktop.view')['active']
        send(stream, 'desktop.view', sessionId=session, action='frame', desktopId=screen)
        assert receive(stream, 'desktop.view')['width'] == width
    for stream, session, _, _ in screens:
        send(stream, 'execution.cancel')
        receive(stream, 'execution.cancelled')
    check_closed()


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(dir='.') as directory, chdir(directory), ExitStack() as stack:
        run(Path.cwd(), stack)
