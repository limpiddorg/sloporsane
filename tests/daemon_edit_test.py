"""Exercise native, versioned edits through real Discussion and Implement sessions."""

from contextlib import ExitStack
import hashlib
from http.server import BaseHTTPRequestHandler
import json
from pathlib import Path
import socket
import subprocess
import tempfile

from daemon_recovery_test import daemon, local_provider, receive, send, wait_for_socket


EXPLANATION = 'Make the greeting more personal.'
CORRECTION = 'Use a formal welcome instead of the original greeting.'
PLAN = {'steps': [{'title': 'Personalize the greeting', 'objective': 'Address the reader directly.',
    'substeps': [{'title': 'Greet the reader', 'intention': 'Use a personal greeting.',
                  'changes': 'Replace line one of greeting.txt.'}],
    'validation': ['The fixed greeting needs no additional checks.']}]}


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def actions(self, request):
        tools = {item['function']['name']: item['function']['parameters'] for item in request['tools']}
        messages = request['messages']
        user = max(i for i, message in enumerate(messages) if message['role'] == 'user')
        calls = [call['function']['name'] for message in messages[user + 1:] for call in message.get('tool_calls', [])]
        if 'submit_objective_plan' in tools:
            if not calls:
                yield 'submit_objective_plan', {'plan': 'Personalize the greeting in greeting.txt.'}
            return
        if 'submit_implementation_plan' in tools:
            if not calls:
                yield 'submit_implementation_plan', PLAN
            return
        if 'propose_step_rework' in tools:
            assert 'edit' not in tools
            if not calls:
                yield 'propose_step_rework', {'request': CORRECTION}
            return

        implement = 'complete_implementation_step' in tools
        required = {'edits', 'explanation'} if implement else {'edits'}
        assert 'apply_patch' not in tools
        assert set(tools['edit']['properties']) == set(tools['edit']['required']) == required, tools['edit']
        if not calls:
            if self.server.correcting:
                yield 'report_implementation_progress', {'substep': 0, 'status': 'correcting', 'explanation': CORRECTION}
            yield 'read', {'filePath': 'greeting.txt'}
        elif calls[-1] == 'read':
            # Use the actual provider-visible header, including the isolated checkout path.
            output = next(m['content'] for m in reversed(messages) if m['role'] == 'tool')
            header = output.splitlines()[0]
            self.server.read_output = output
            if not implement:
                yield 'edit', {'edits': f'{header}\nPUT 1\n+hello\n[extra.txt]\nADD\n+new'}
                return
            text, reason = ('Welcome!', CORRECTION) if self.server.correcting else ('Hi there!', EXPLANATION)
            yield 'edit', {'edits': f'{header}\nPUT 1\n+{text}', 'explanation': reason}
            yield 'report_implementation_progress', {'substep': 0, 'status': 'completed', 'explanation': 'Updated the greeting.'}
            if self.server.correcting:
                yield 'report_implementation_progress', {'substep': None, 'status': 'validating',
                                                         'explanation': 'Fixed text needs no further checks.'}
            yield 'complete_implementation_step', {'explanation': 'The greeting addresses the reader.',
                'substeps': [{}], 'conclusion': 'The greeting is ready.'}

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        calls = []
        if request.get('tools'):  # Title and summary generations must not advance the fixture.
            self.server.turns += 1
            for i, (name, args) in enumerate(self.actions(request)):
                calls.append({'id': f'call-{self.server.turns}-{i}', 'type': 'function',
                              'function': {'name': name, 'arguments': json.dumps(args)}})
        message = {'tool_calls': calls} if calls else {'content': 'Greeting fixture'}
        body = json.dumps({'id': f'fixture-{self.server.turns}', 'choices': [
            {'message': message, 'finish_reason': 'tool_calls' if calls else 'stop'}]}).encode()
        self.send_response(200)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def history(stream, kind, **fields):
    send(stream, kind, **fields)
    start = receive(stream, 'session.attach_started')
    records = []
    for _ in range(start['messageCount']):
        parts = []
        while True:
            chunk = receive(stream, 'session.history_chunk')
            parts.append(chunk['data'])
            if chunk['last']:
                break
        records.append(json.loads(''.join(parts)))
    receive(stream, 'session.attached')
    return records


def approve(stream, provider, root, before, names):
    event = receive(stream, 'permission.requested')
    assert event['tool'] == event['permission'] == 'edit', event
    assert 'edits' not in event['details'].get('arguments', {})
    files = event['details']['files']
    assert [file['relativePath'] for file in files] == names, files
    target = Path(files[0]['filePath'])
    assert root in target.parents and target.read_text() == before, target
    version = hashlib.sha256(before.encode()).hexdigest()[:32].upper()
    output = provider.read_output
    assert output.count(f'[{target}#{version}]') == 1 and f'1: {before}' in output, output
    send(stream, 'permission.reply', permissionId=event['permissionId'], decision='yes')


def slop(stream, provider, workspace):
    path, added = workspace / 'greeting.txt', workspace / 'extra.txt'
    names = [path.name, added.name]
    send(stream, 'message.send', text='Change and add a file.', workspace=str(workspace), mode='slop')
    session = receive(stream, 'session.created')['session']['id']
    approve(stream, provider, workspace, 'original\n', names)
    receive(stream, 'execution.completed')
    assert path.read_text() == 'hello\n' and added.read_text() == 'new\n'
    turns = provider.turns
    history(stream, 'session.undo')
    assert path.read_text() == 'original\n' and not added.exists()
    records = history(stream, 'session.redo')
    assert path.read_text() == 'hello\n' and added.read_text() == 'new\n'

    group, = (record for record in records if record['role'] == 'activity' and record['count'])
    fields = {'sessionId': session, 'groupId': group['id']}
    summary, = history(stream, 'session.activities', **fields)
    read, edit = summary['activities']
    assert [read['toolName'], edit['toolName']] == ['read', 'edit']
    assert [Path(p).name for p in edit['arguments']['filePaths']] == names
    metadata = edit['result']['metadata']
    assert [file['type'] for file in metadata['files']] == ['update', 'add']
    assert 'edits' not in edit['arguments'] and 'output' not in edit['result'] and 'output' not in read['result']
    assert 'diff' not in metadata and all('patch' not in file for file in metadata['files'])
    detail, = history(stream, 'session.activity_detail', **fields, activityIndex=edit['activityIndex'])
    item, = detail['activities']
    assert item['arguments'] == edit['arguments'] and item['callId'] == edit['callId']
    updated, created = item['result']['metadata']['files']
    assert '+hello' in updated['patch'] and '+new' in created['patch']
    assert provider.turns == turns


def implementation(stream, status):
    while True:
        state = receive(stream, 'implementation.updated')['implementation']
        if state:
            assert state['status'] != 'interrupted', state['error']
            if state['status'] == status:
                return state


def check_diff(state, after, reason):
    part = state['steps'][0]['substeps'][0]
    diff, = part['diffs']
    assert diff['before'] == 'hello\n' and diff['after'] == after, diff
    assert diff['hunk_explanations'] == [reason], diff
    assert all('edits' not in entry.get('arguments', {}) for msg in part['activity'] for entry in msg['content'])


def sane(stream, provider, workspace, worktrees):
    path = workspace / 'greeting.txt'
    send(stream, 'session.new')
    receive(stream, 'session.reset')
    send(stream, 'message.send', text='Personalize the greeting.', workspace=str(workspace), mode='sane')
    session = receive(stream, 'session.created')['session']['id']
    receive(stream, 'execution.completed')
    send(stream, 'implementation.open', sessionId=session)
    branch = receive(stream, 'session.attached')['sessionId']
    send(stream, 'mode.set', mode='slop')
    refused = json.loads(stream.readline())
    assert refused['type'] == 'request.failed' and refused['info']['mode'] == 'sane', refused
    send(stream, 'implementation.auto_plan', sessionId=branch, pace='step_by_step')
    approve(stream, provider, worktrees, 'hello\n', [path.name])
    check_diff(implementation(stream, 'completed'), 'Hi there!\n', EXPLANATION)
    assert path.read_text() == 'hello\n'

    send(stream, 'implementation.review', sessionId=branch, step=0, substep=0, text='Make it formal.')
    proposal = implementation(stream, 'revision_pending')
    provider.correcting = True
    send(stream, 'implementation.rework', sessionId=branch, revision=proposal['revision'])
    approve(stream, provider, worktrees, 'Hi there!\n', [path.name])
    current = implementation(stream, 'completed')
    check_diff(current, 'Welcome!\n', CORRECTION)
    assert path.read_text() == 'hello\n'
    send(stream, 'implementation.validate', sessionId=branch, revision=current['revision'], step=0, substep=1)
    implementation(stream, 'completed')
    assert path.read_text() == 'Welcome!\n'
    send(stream, 'implementation.history', sessionId=branch, all=True)
    archived, = receive(stream, 'implementation.history')['implementations']
    check_diff(archived, 'Hi there!\n', EXPLANATION)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(dir='.') as directory, ExitStack() as stack:
        root = Path(directory).absolute().relative_to(Path.cwd())
        provider, env = local_provider(root, stack, Provider)
        provider.turns, provider.correcting = 0, False
        workspace = root.resolve() / 'workspace'
        subprocess.run(['git', 'init', '--quiet', workspace], check=True)
        (workspace / 'greeting.txt').write_text('original\n')
        (workspace / '.gitignore').write_text('extra.txt\n')  # Exercise the non-Git undo journal too.
        path = root / 'daemon.sock'
        process = stack.enter_context(daemon([path, root / 'sessions'], dict(env, HOME=str(root.resolve()))))
        wait_for_socket(path, process)
        client = stack.enter_context(socket.socket(socket.AF_UNIX))
        client.settimeout(10)
        client.connect(str(path))
        stream = stack.enter_context(client.makefile('rwb', buffering=0))
        receive(stream, 'daemon.ready')
        send(stream, 'integration.configure', workspace=str(workspace), mode='slop')
        receive(stream, 'integration.configured')
        slop(stream, provider, workspace)
        sane(stream, provider, workspace, root.resolve() / 'data/sos/worktrees')
        # Neither an explicit turn override, a fixed phase nor a rejected switch is a preference.
        assert 'mode' not in json.loads((root / 'config/sos/config.json').read_text())
