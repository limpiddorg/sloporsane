"""Restart real persistent daemons over the same journals, without a client at startup."""

from contextlib import contextmanager, ExitStack
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
from queue import Queue
import socket
import sys
import tempfile
from threading import Event, Thread

from daemon_service_test import TOKEN, check_ready, daemon, receive_message, upgrade, wait_for_socket


class Provider(BaseHTTPRequestHandler):
    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        message, finish = {'content': 'Fixture title'}, 'stop'
        if request.get('tools'):
            messages = request['messages']
            users = [m['content'] for m in messages if m['role'] == 'user']
            prompt = users[-1]
            if isinstance(prompt, list):
                prompt = prompt[0]['text']
            prompt = prompt.splitlines()[0]
            if prompt in ('write', 'pending', 'question', 'prompt', 'child') and not any(m['role'] == 'tool' for m in messages):
                if prompt == 'child':
                    name, args = 'bash', {'command': 'python3 child.py >child.log 2>&1 &', 'mainCommand': 'python3'}
                elif prompt == 'question':
                    name, args = 'ask_choice', {'question': 'Which?', 'options': ['A', 'B']}
                elif prompt == 'prompt':
                    name, args = 'bash_prompt', {'command': 'grep -F -e "$PATTERN" -- write', 'mainCommand': 'grep',
                                                 'inputs': {'PATTERN': {'hidden': True}}}
                else:
                    name, args = 'write', {'filePath': str(self.server.workspace / prompt), 'content': 'first write'}
                message = {'tool_calls': [{'id': 'tool-call', 'type': 'function', 'function': {
                    'name': name, 'arguments': json.dumps(args)}}]}
                finish = 'tool_calls'
            else:
                release = Event()
                self.server.calls.put((prompt, messages, release))
                if not release.wait(25):
                    return
                message = {'content': 'Finished'}
        body = json.dumps({'choices': [{'message': message, 'finish_reason': finish}]}).encode()
        try:
            self.send_response(200)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except ConnectionError:
            pass  # The test deliberately kills the daemon mid-generation.

    def log_message(self, *_):
        pass


def receive(stream, expected):
    while True:
        event = json.loads(stream.readline())
        assert event['type'] not in ('request.failed', 'execution.failed'), event
        if event['type'] == expected:
            return event


def send(stream, kind, **fields):
    stream.write(json.dumps({'type': kind, 'requestId': kind, **fields}).encode() + b'\n')


def local_provider(root, stack, handler):
    server = stack.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), handler))
    Thread(target=server.serve_forever, kwargs={'poll_interval': .02}, daemon=True).start()
    stack.callback(server.shutdown)
    config = root / 'config/sos/config.json'
    config.parent.mkdir(parents=True)
    config.write_text(json.dumps({'provider': 'custom-test', 'model': 'mock', 'reasoning': 'none',
        'custom_providers': {'custom-test': {'name': 'Fixture', 'base_url': f'http://127.0.0.1:{server.server_port}'}}}))
    config.chmod(0o600)
    env = dict(os.environ, NO_PROXY='127.0.0.1', **{f'XDG_{key.upper()}_HOME': str(root.resolve() / key)
               for key in ('config', 'data', 'cache', 'state')})
    return server, env


def free_port():
    with socket.socket() as reservation:
        reservation.bind(('127.0.0.1', 0))
        return reservation.getsockname()[1]


def check_child_descriptors(workspace, tokens, start, begin, call):
    tokens.write_text(hashlib.sha256(TOKEN.encode()).hexdigest() + '\n')
    (workspace / 'child.py').write_bytes((Path(__file__).parent / 'fixtures/daemon_child.py').read_bytes())
    port = free_port()

    @contextmanager
    def connected():
        with start(port=port) as (process, connect):
            local = connect()
            with socket.create_connection(('127.0.0.1', port), timeout=5) as remote, remote.makefile('rb') as stream:
                assert upgrade(port, remote, stream, TOKEN) == 101
                check_ready(receive_message(stream))
                yield process, local

    # Keep both accepted connections open at spawn. The probe exits on control EOF,
    # including when an assertion fails before we accept its connection.
    with socket.socket(socket.AF_UNIX) as control, ExitStack() as stack:
        control.bind(str(workspace.parent.relative_to(Path.cwd()) / 'child.sock'))
        control.settimeout(5)
        control.listen()
        with connected() as (process, client):
            begin(client, 'child')
            permission = receive(client, 'permission.requested')
            send(client, 'permission.reply', permissionId=permission['permissionId'], decision='yes')
            prompt, _, finish = call()
            assert prompt == 'child'
            finish.set()
            receive(client, 'execution.completed')
            child = stack.enter_context(control.accept()[0])
            child.settimeout(5)
            report = stack.enter_context(child.makefile('rb'))
            inherited = json.loads(report.readline())
            if inherited:
                print('Inherited descriptors:', inherited, file=sys.stderr)
            process.terminate()
            assert process.wait(timeout=5) == 0

        with connected():
            child.sendall(b'?')
            assert report.read(1) == b'?', 'child did not survive the daemon restart'
            assert not inherited, inherited


def main():
    with tempfile.TemporaryDirectory(dir='.') as directory, ExitStack() as stack:
        root = Path(directory).absolute().relative_to(Path.cwd())
        workspace = root.resolve() / 'workspace'
        workspace.mkdir()
        server, env = local_provider(root, stack, Provider)
        server.workspace, server.calls = workspace, Queue()
        tokens = root / 'data/sos/daemon-token-digests'
        tokens.parent.mkdir(parents=True)
        tokens.touch(mode=0o600)

        @contextmanager
        def start(epoch='first', port=None):
            port = port or free_port()
            path = root / f'{port}.sock'
            with daemon(['--remote-port', port, '--workspace', workspace, path, root / 'sessions'],
                        dict(env, SOS_SESSION_RECOVERY_EPOCH=epoch)) as process, ExitStack() as clients:
                wait_for_socket(path, process)

                def connect():
                    client = clients.enter_context(socket.socket(socket.AF_UNIX))
                    client.settimeout(5)
                    client.connect(str(path))
                    stream = clients.enter_context(client.makefile('rwb', buffering=0))
                    receive(stream, 'daemon.ready')
                    send(stream, 'integration.configure', workspace=str(workspace), mode='slop')
                    receive(stream, 'integration.configured')
                    return stream

                yield process, connect

        def begin(client, text, mode='slop'):
            send(client, 'message.send', text=text, mode=mode, workspace=str(workspace))
            return receive(client, 'session.created')['session']['id']

        def call():
            prompt, messages, release = server.calls.get(timeout=6)
            stack.callback(release.set)
            return prompt, messages, release

        if sys.argv[2:] == ['--child-descriptors']:
            return check_child_descriptors(workspace, tokens, start, begin, call)

        with start() as (process, connect):
            writer = connect()
            writing = begin(writer, 'write')
            permission = receive(writer, 'permission.requested')
            send(writer, 'permission.reply', permissionId=permission['permissionId'], decision='yes')
            assert call()[0] == 'write'
            assert (workspace / 'write').read_text() == 'first write'
            pending = connect()
            begin(pending, 'pending')
            receive(pending, 'permission.requested')
            question = connect()
            begin(question, 'question', 'sane')
            receive(question, 'question.requested')
            prompt = connect()
            begin(prompt, 'prompt', 'sane')
            receive(prompt, 'bash_prompt.requested')
            other = begin(connect(), 'other')
            assert call()[0] == 'other'
            process.kill()
            process.wait(timeout=5)

        with start() as (process, connect):
            # Both calls must start before the first client reconnects.
            resumed = {name: (messages, release) for name, messages, release in (call(), call())}
            assert set(resumed) == {'write', 'other'}, resumed.keys()
            messages, finish = resumed['write']
            assert sum(m['role'] == 'user' for m in messages) == 1
            assert any(m['role'] == 'tool' for m in messages)
            assert 'daemon restarted' in json.dumps(messages)
            assert not (workspace / 'pending').exists()
            client = connect()
            send(client, 'session.list')
            activity = receive(client, 'session.listed')['activity']
            assert {key for key, value in activity.items() if value['working']} == {writing, other}, activity
            send(client, 'session.attach', sessionId=writing)
            live = receive(client, 'session.attached')['live']
            assert live['executing'] and live['turnRequestId']
            finish.set()
            receive(client, 'execution.completed')
            send(client, 'session.undo')
            receive(client, 'session.attached')
            assert not (workspace / 'write').exists(), 'Recovery split the original undo boundary'
            cancelled = connect()
            begin(cancelled, 'cancel')
            assert call()[0] == 'cancel'
            send(cancelled, 'execution.cancel')
            receive(cancelled, 'execution.cancelled')
            begin(connect(), 'graceful')
            assert call()[0] == 'graceful'
            process.terminate()
            assert process.wait(timeout=6) == 0

        with start() as (process, connect):
            # The recovered but still running 'other' turn must not loop on a second crash.
            assert call()[0] == 'graceful'
            client = connect()
            send(client, 'session.list')
            assert len(receive(client, 'session.listed')['activity']) == 1
            begin(connect(), 'stopped')
            assert call()[0] == 'stopped'
            process.kill()
            process.wait(timeout=5)

        for epoch in ('second', ''):
            with start(epoch) as (process, connect):
                client = connect()
                send(client, 'session.list')
                assert not receive(client, 'session.listed')['activity']
                begin(client, 'probe')
                prompt, _, finish = call()
                assert prompt == 'probe', prompt
                finish.set()
                receive(client, 'execution.completed')


if __name__ == '__main__':
    main()
