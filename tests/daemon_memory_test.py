"""Exercise scoped memory through sosd, two viewers and an untrusted provider."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
from pathlib import Path
import socket
import subprocess
import tempfile
from threading import Event

from daemon_edit_test import Provider as ChatProvider
from daemon_recovery_test import daemon, local_provider, receive, send, wait_for_socket


GLOBAL = dict(scope='global', title='Formatting', description='Personal formatting preference', content='Use compact lists')
LOCAL = dict(scope='repository', title='Storage', description='Repository storage decision', content='Keep WAL enabled')
READ = {'memory_read'}
WRITE = READ | {'memory_save', 'memory_update', 'memory_delete'}


class Provider(ChatProvider):
    def actions(self, request):
        messages = request['messages']
        tools = {item['function']['name'] for item in request['tools']}
        catalogs = [m for m in messages if m['role'] == 'system' and 'SOS memory (' in str(m['content'])]
        results = [m['content'] for m in messages if m['role'] == 'tool']
        self.server.inputs.append((tools & WRITE, catalogs, results))
        if self.server.block:
            self.server.block = False
            self.server.entered.set()
            assert self.server.release.wait(8)
        yield from self.server.actions
        self.server.actions = []


def connect(stack, path, workspace, default='off'):
    client = stack.enter_context(socket.socket(socket.AF_UNIX))
    client.settimeout(12)
    client.connect(str(path))
    stream = stack.enter_context(client.makefile('rwb', buffering=0))
    assert receive(stream, 'daemon.ready')['info']['memoryMode'] == default
    send(stream, 'integration.configure', workspace=str(workspace), mode='sane')
    receive(stream, 'integration.configured')
    return stream


def mode(stream, value):
    send(stream, 'memory.set', memoryMode=value)
    assert receive(stream, 'memory.updated')['info']['memoryMode'] == value


def listing(stream, scope):
    send(stream, 'memory.list', scope=scope)
    entries = receive(stream, 'memory.listed')['memories']
    assert all('content' not in e and e['scope'] == scope for e in entries)
    return entries


def turn(stream, provider, workspace, *actions):
    provider.inputs, provider.actions = [], actions
    send(stream, 'message.send', text='Check memory', workspace=str(workspace), mode='sane')
    if workspace:
        session = receive(stream, 'session.created')['session']
    receive(stream, 'execution.completed')
    assert len(provider.inputs) == 1 + bool(actions), provider.inputs
    if workspace:
        return session


def main():
    with tempfile.TemporaryDirectory(dir='.') as directory, ExitStack() as stack:
        root = Path(directory).absolute().relative_to(Path.cwd())
        provider, env = local_provider(root, stack, Provider)
        provider.turns, provider.block = 0, False
        primary, linked, other = (root.resolve() / name for name in ('primary', 'linked', 'other'))
        for workspace in (primary, other):
            subprocess.run(['git', 'init', '-q', workspace], check=True)
        subprocess.run(['git', '-C', primary, '-c', 'user.name=Fixture', '-c', 'user.email=test@example.invalid',
                        '-c', 'commit.gpgSign=false', 'commit', '-q', '--allow-empty', '-m', 'Base'], check=True)
        subprocess.run(['git', '-C', primary, 'worktree', 'add', '-q', '--detach', linked], check=True)
        path = root / 'memory.sock'
        with daemon([path, root / 'sessions'], env) as process, ExitStack() as clients:
            wait_for_socket(path, process)
            writer = connect(clients, path, primary)
            mode(writer, 'read_write')
            session = turn(writer, provider, primary, ('memory_save', GLOBAL), ('memory_save', LOCAL),
                           ('write', dict(filePath=str(primary / 'forbidden'), content='no')))
            assert session['memoryMode'] == 'read_write' and not (primary / 'forbidden').exists()
            tools, catalogs, results = provider.inputs[-1]
            assert tools == WRITE and len(catalogs) == 1 and 'Forbidden in Sane' in results[-1], provider.inputs
            entry, = listing(writer, 'repository')
            assert entry['sourceSession'] == session['id']
            key = dict(id=entry['id'])
            reader = connect(clients, path, linked, 'read_write')
            mode(reader, 'read_only')
            second = turn(reader, provider, linked, ('memory_read', key), ('memory_delete', key), ('memory_save', GLOBAL))
            tools, catalogs, _ = provider.inputs[0]
            assert tools == READ and len(catalogs) == 1
            for item in (GLOBAL, LOCAL):
                assert item['description'] in str(catalogs) and item['content'] not in str(catalogs)
            assert LOCAL['content'] in provider.inputs[-1][2][0]
            assert listing(reader, 'repository') == [entry] and len(listing(reader, 'global')) == 1
            assert len(provider.inputs[-1][1]) == 1

            viewer = connect(clients, path, other, 'read_only')
            send(viewer, 'session.attach', sessionId=session['id'])
            assert receive(viewer, 'session.attached')['info']['memoryMode'] == 'read_write'
            # Revoke while an old provider request with write tools is still in flight.
            provider.entered, provider.release, provider.block = Event(), Event(), True
            provider.actions = [('memory_delete', key), ('memory_read', key)]
            send(writer, 'message.send', text='Check live revocation')
            assert provider.entered.wait(6)
            mode(viewer, 'off')
            update = receive(writer, 'session.updated')
            assert 'requestId' not in update and update['info']['memoryMode'] == 'off'
            # Drain both peers: a full viewer socket on macOS blocks the next broadcast.
            with ThreadPoolExecutor(max_workers=1) as pool:
                viewed = pool.submit(receive, viewer, 'execution.completed')
                provider.release.set()
                receive(writer, 'execution.completed')
                assert viewed.result()['info']['memoryMode'] == 'off'
            tools, catalogs, results = provider.inputs[-1]
            assert not tools and not catalogs and all('disabled' in r for r in results[-2:]), provider.inputs
            assert listing(writer, 'repository') == [entry]
            send(writer, 'memory.update', **key, title='Updated', description='Summary', content='password=dummy')
            rejected = json.loads(writer.readline())
            assert rejected['type'] == 'request.failed' and 'dummy' not in str(rejected)
            assert listing(writer, 'repository') == [entry]
            send(writer, 'memory.update', **key, title='Updated', description='New summary', content='New detail')
            assert receive(writer, 'memory.saved')['memory']['sourceSession'] == session['id']
            send(reader, 'memory.read', **key)
            assert receive(reader, 'memory.detail')['memory']['content'] == 'New detail'
            turn(reader, provider, None, ('workspace', {'path': str(other)}), ('memory_read', key))
            assert 'New summary' in str(provider.inputs[0][1])
            tools, catalogs, results = provider.inputs[-1]
            assert tools == READ and 'New summary' not in str(catalogs) and GLOBAL['description'] in str(catalogs)
            assert 'not found' in results[-1], results
            assert listing(reader, 'repository') == []
            send(reader, 'memory.read', **key, workspace=str(primary))
            assert json.loads(reader.readline())['type'] == 'request.failed'
            # A change in the draft default must not modify either existing conversation.
            draft = connect(clients, path, primary)
            mode(draft, 'read_write')

        with daemon([path, root / 'sessions'], env) as process, ExitStack() as clients:
            wait_for_socket(path, process)
            client = connect(clients, path, primary, 'read_write')
            send(client, 'session.attach', sessionId=second['id'])
            assert receive(client, 'session.attached')['info']['memoryMode'] == 'read_only'
            send(client, 'session.new')
            assert receive(client, 'session.reset')['info']['memoryMode'] == 'read_write'
            send(client, 'session.attach', sessionId=session['id'])
            assert receive(client, 'session.attached')['info']['memoryMode'] == 'off'
            assert listing(client, 'repository')[0]['title'] == 'Updated'
            turn(client, provider, None, ('memory_read', key))
            assert not provider.inputs[-1][0] and not provider.inputs[-1][1]
            assert 'New detail' not in provider.inputs[-1][2][-1]
            send(client, 'memory.delete', **key)
            assert receive(client, 'memory.deleted')['id'] == entry['id']
            mode(client, 'read_only')
            turn(client, provider, None)
            tools, catalogs, _ = provider.inputs[0]
            assert tools == READ and 'New summary' not in str(catalogs) and GLOBAL['description'] in str(catalogs)


if __name__ == '__main__':
    main()
