"""Exercise the global mode preference with real daemon restarts and tool checks."""

from contextlib import contextmanager, ExitStack
import json
from pathlib import Path
from queue import Queue
import socket
import tempfile

from daemon_recovery_test import Provider, daemon, local_provider, receive, send, wait_for_socket


@contextmanager
def connect(path, workspace, expected, **overrides):
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(5)
        client.connect(str(path))
        with client.makefile('rwb', buffering=0) as stream:
            assert receive(stream, 'daemon.ready')['info']['mode'] == expected
            send(stream, 'integration.configure', workspace=str(workspace), **overrides)
            configured = receive(stream, 'integration.configured')
            assert configured['info']['mode'] == configured['mode'] == overrides.get('mode', expected)
            yield stream


def write_turn(stream, provider, expected, **fields):
    send(stream, 'message.send', text='write', workspace=str(provider.workspace), **fields)
    created = receive(stream, 'session.created')
    assert created['session']['mode'] == created['info']['mode'] == expected
    if expected == 'slop':
        permission = receive(stream, 'permission.requested')
        assert permission['permission'] == 'edit'
        send(stream, 'permission.reply', permissionId=permission['permissionId'], decision='yes')
    _, messages, finish = provider.calls.get(timeout=5)
    finish.set()
    receive(stream, 'execution.completed')
    assert f'Current execution mode: {expected}.' in messages[0]['content']
    if expected == 'sane':
        assert any(m['role'] == 'tool' and 'Forbidden in Sane mode' in m['content'] for m in messages)
    assert (provider.workspace / 'write').exists() == (expected == 'slop')
    return created['session']['id']


def main():
    with tempfile.TemporaryDirectory(dir='.') as directory, ExitStack() as stack:
        root = Path(directory).absolute().relative_to(Path.cwd())
        provider, env = local_provider(root, stack, Provider)
        provider.calls = Queue()
        first, second = root.resolve() / 'one', root.resolve() / 'two'
        first.mkdir()
        second.mkdir()
        config = root / 'config/sos/config.json'
        original = dict(json.loads(config.read_text()), context_limit=65536)
        config.write_text(json.dumps(original))

        @contextmanager
        def start(name):
            path = root / f'{name}.sock'
            with daemon([path, root / 'sessions'], env) as process:
                wait_for_socket(path, process)
                yield path

        with start('legacy') as path, connect(path, first, 'sane') as client:
            send(client, 'mode.set', mode='slop')
            assert receive(client, 'mode.updated')['info']['mode'] == 'slop'
            assert json.loads(config.read_text()) == dict(original, mode='slop')
            send(client, 'session.new')  # No session or message before the reset.
            assert receive(client, 'session.reset')['info']['mode'] == 'slop'
            provider.workspace = first
            saved = write_turn(client, provider, 'slop')

        with start('slop') as path, connect(path, second, 'slop') as client:
            with connect(path, first, 'slop', mode='sane') as other:
                assert json.loads(config.read_text()) == dict(original, mode='slop')
                send(other, 'session.new')
                assert receive(other, 'session.reset')['info']['mode'] == 'slop'
                send(other, 'mode.set', mode='sane')
                assert receive(other, 'mode.updated')['mode'] == 'sane'
                send(other, 'workspace.mkdir', path=str(first), name='forbidden')
                refusal = json.loads(other.readline())
                assert refusal['type'] == 'request.failed' and 'Slop' in refusal['error'], refusal
                send(client, 'session.list')
                assert receive(client, 'session.listed')['info']['mode'] == 'slop'
            assert json.loads(config.read_text()) == dict(original, mode='sane')

        with start('sane') as path, connect(path, second, 'sane') as client:
            send(client, 'session.attach', sessionId=saved)
            assert receive(client, 'session.attached')['info']['mode'] == 'slop'
            send(client, 'session.new')
            assert receive(client, 'session.reset')['info']['mode'] == 'sane'
            provider.workspace = second
            write_turn(client, provider, 'sane')
            send(client, 'session.new')
            receive(client, 'session.reset')
            write_turn(client, provider, 'slop', mode='slop')
            assert json.loads(config.read_text()) == dict(original, mode='sane')

        for invalid in ('unknown', True):
            config.write_text(json.dumps(dict(original, mode=invalid)))
            with start(str(invalid)) as path, connect(path, second, 'sane') as client:
                send(client, 'session.new')
                assert receive(client, 'session.reset')['info']['mode'] == 'sane'
                assert json.loads(config.read_text()) == dict(original, mode=invalid)


if __name__ == '__main__':
    main()
