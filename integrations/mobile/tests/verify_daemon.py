"""Exercise the mobile controller against an isolated real daemon over trusted TLS."""
import argparse
import asyncio
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import subprocess
import tempfile


def plan():
    return {'steps': [
        {'title': f'Add {filename}', 'objective': f'Create the {filename} fixture.',
         'substeps': [{'title': f'Write {filename}', 'intention': 'Store a known text.', 'changes': f'Add {filename}.'}],
         'validation': ['No additional model-side checks are needed for this fixture.']}
        for filename in ('first.txt', 'second.txt')]}


class ModelFixture:
    def __init__(self):
        self.calls = 0
        self.constructions = 0

    def generate(self, body):
        self.calls += 1
        messages = body['messages']
        tools = {item['function']['name'] for item in body.get('tools', [])}
        last_user = max((i for i, message in enumerate(messages) if message['role'] == 'user'), default=0)
        content = str(messages[last_user].get('content'))
        function_calls = [call['function'] for message in messages[last_user + 1:] for call in message.get('tool_calls') or []]
        last_call = function_calls[-1]['name'] if function_calls else None
        response = {'role': 'assistant', 'content': 'Fixture response.'}
        reason = 'stop'

        def tool(name, args, *, advertised=True):
            nonlocal response, reason
            assert (name in tools) == advertised, (name, tools)
            response = {'role': 'assistant', 'content': None, 'tool_calls': [
                {'id': f'fixture-call-{self.calls}', 'type': 'function',
                 'function': {'name': name, 'arguments': json.dumps(args)}}]}
            reason = 'tool_calls'

        if 'Generate a short session title' in str(messages[0]['content']):
            response['content'] = 'Mobile audit fixture'
        elif 'Restore unsent drafts' in content and 'You are Ship in the agent flow' in str(messages):
            assert 'Draft retained.' in content
            assert 'Verify the retry on reconnect.' in content
            response['content'] = json.dumps({'success': True, 'output': 'Verified.'})
        elif 'Why did sending fail?' in content:
            assert 'Restore unsent drafts' in str(messages) and 'Restored drafts.' in str(messages)
            assert 'You are Implement in the agent flow' not in str(messages)
            assert not any(message['role'] == 'assistant' for message in messages)
            response['content'] = 'Network timeout.'
        elif 'Keep the draft until success.' in content:
            assert 'Network timeout.' in str(messages)
            response['content'] = json.dumps({'success': False, 'output': 'Draft retained.'})
        elif 'Restore unsent drafts' in content:
            response['content'] = json.dumps({'success': True, 'output': 'Restored drafts.'})
        elif 'Exercise mobile flow' in content:
            role = '\n'.join(str(item['content']) for item in messages if item['role'] == 'system')
            if 'You are Review in the agent flow' in role:
                assert 'Current execution mode: sane.' in role
                assert {'edit', 'write', 'apply_patch'}.isdisjoint(tools), tools
                if not last_call:
                    # A fabricated call must still be refused by Sane preflight.
                    tool('write', {'filePath': 'flow-review.txt', 'content': 'This write must be refused.\n'}, advertised=False)
                else:
                    assert 'Forbidden in Sane mode: write' in str(messages[-1]['content'])
                result = True, 'Review passed.'
            elif 'You are Tests in the agent flow' in role:
                assert 'Current execution mode: slop.' in role
                if not last_call:
                    tool('write', {'filePath': 'flow-tests.txt', 'content': 'One test failed.\n'})
                result = False, 'One test failed.'
            else:
                assert 'You are Handoff in the agent flow' in role
                assert 'Current execution mode: sane.' in role
                assert 'Review passed.' in content and 'One test failed.' in content
                result = False, 'Fix the failing test before merging.'
            if reason == 'stop':
                response['content'] = json.dumps({'success': result[0], 'output': result[1]})
        elif 'Exercise blocked parent' in content:
            if not last_call:
                tool('create_subsession', {'name': 'Writer', 'message': 'Write the blocked fixture'})
            else:
                response['content'] = 'Waiting for Writer.'
        elif 'Write the blocked fixture' in content:
            tool('write', {'filePath': 'blocked.txt', 'content': 'Do not approve.'})
        elif 'Stop the blocked writer' in content and not last_call:
            assert sum('Stop the blocked writer' in str(m.get('content')) for m in messages if m['role'] == 'user') == 1
            child = next(m for m in messages[:last_user] if m['role'] == 'tool')
            tool('stop_subsession', {'id': json.loads(child['content'])['id']})
        elif 'Exercise subsessions' in content and not last_call:
            tool('create_subsession', {'name': 'Inspector', 'message': 'Inspect the mobile fixture'})
        elif 'Inspect the mobile fixture' in content:
            assert 'create_subsession' not in tools
            response['content'] = 'Inspection complete.'
        elif 'Exercise remembered approval' in content and 'write' in tools:
            if not last_call:
                assert 'apply_patch' not in tools
                tool('edit', {'edits': '[remembered-first.txt]\nADD\n+One\n[remembered-extra.txt]\nADD\n+Extra'})
            elif last_call == 'edit':
                tool('bash_prompt', {'command': 'grep -F -e "$NEEDLE" -- remembered-first.txt', 'mainCommand': 'grep',
                    'inputs': {'NEEDLE': {'hidden': False}}})
            elif last_call == 'bash_prompt':
                tool('write', {'filePath': 'remembered-second.txt', 'content': 'Two\n'})
        elif 'Exercise wait steering' in content and not last_call:
            tool('wait', {'command': 'echo started >> wait-started; while ! test -f wait-release; do sleep .05; done; echo finished',
                          'mainCommand': 'test', 'status': 'Waiting for fixture release', 'timeout': 45000})
        elif 'Intervene during wait' in content:
            assert sum('Intervene during wait' in str(m.get('content')) for m in messages if m['role'] == 'user') == 1
            assert any(m['role'] == 'tool' and 'Job ID:' in str(m.get('content')) for m in messages[:last_user])
            response['content'] = 'Received while waiting.'
        elif 'Exercise queued draft' in content and 'write' in tools and not last_call:
            tool('write', {'filePath': 'queued-fixture.txt', 'content': 'Not approved\n'})
        elif 'propose_step_rework' in tools or 'propose_implementation_revision' in tools:
            assert {'write', 'edit', 'apply_patch', 'bash', 'bash_prompt'}.isdisjoint(tools), tools
            if 'Change the first fixture' in content and not last_call:
                tool('propose_step_rework', {'request': '- Replace the first fixture with the revised text.'})
            else:
                response['content'] = 'Read-only fixture response.'
        elif 'complete_implementation_step' in tools:
            correction = re.search(r'Correct or re-examine the existing contribution of step (\d+)', content)
            ordinary = re.search(r'Execute the ENTIRE step (\d+)', content)
            step = int((correction or ordinary).group(1))
            path, val = ('first.txt', 'First') if step == 1 else ('second.txt', 'Second')
            if last_call is None:
                self.constructions += 1
                if self.constructions == 1:
                    response['content'] = 'Fixture stops before completing this step.'
                elif correction:
                    tool('report_implementation_progress', {'substep': 0, 'status': 'correcting', 'explanation': 'Re-examine the preserved fixture.'})
                else:
                    tool('write', {'filePath': path, 'content': val + '\n', 'explanation': f'Store the {val.lower()} fixture text.'})
            elif last_call == 'write':
                tool('report_implementation_progress', {'substep': 0, 'status': 'completed', 'explanation': '- Store the known fixture text.'})
            elif last_call == 'report_implementation_progress':
                status = json.loads(function_calls[-1]['arguments'])['status']
                if status == 'correcting' and step == 1:
                    tool('write', {'filePath': path, 'content': 'First revised\n', 'explanation': 'Preserve the updated fixture text.'})
                elif status == 'correcting':
                    tool('report_implementation_progress', {'substep': 0, 'status': 'completed', 'explanation': '- Keep the unchanged successor fixture.'})
                elif correction and status == 'completed':
                    tool('report_implementation_progress', {'substep': None, 'status': 'validating', 'explanation': 'The fixture needs no additional checks.'})
                else:
                    tool('complete_implementation_step', {'explanation': 'The fixture text is in place.', 'substeps': [{}],
                        'conclusion': 'Both fixture files are complete.' if step == 2 else ''})
            else:
                raise ValueError(f'Unexpected construction tool: {last_call}')
        elif 'submit_implementation_plan' in tools and not last_call:
            tool('submit_implementation_plan', plan())
        elif 'submit_objective_plan' in tools and 'Add the two audit fixtures' in content and not last_call:
            tool('submit_objective_plan', {'plan': 'Add two independent text fixtures and import each after human validation.'})
        if self.calls > 110:
            raise RuntimeError('Fixture generated too many responses.')
        return {'id': f'fixture-{self.calls}', 'choices': [{'message': response, 'finish_reason': reason}],
                'usage': {'prompt_tokens': 100, 'completion_tokens': 10}}


async def main():
    source = Path(__file__).resolve().parents[3]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--daemon', type=Path, default=source / 'build-ai/bin/sosd')
    parser.add_argument('--gradle', type=Path, default=source / 'integrations/mobile/gradlew')
    parser.add_argument('--offline', action='store_true', help='Use only cached Gradle dependencies')
    args = parser.parse_args()
    daemon_binary, gradle_binary = args.daemon.resolve(), args.gradle.resolve()
    if not daemon_binary.is_file():
        parser.error('Build the daemon with remote support first, or pass --daemon PATH.')
    base = source / 'build-ai/mobile-daemon-test'
    base.mkdir(parents=True, exist_ok=True)
    keytool = Path(os.environ['JAVA_HOME']) / 'bin/keytool' if 'JAVA_HOME' in os.environ else 'keytool'
    with tempfile.TemporaryDirectory(prefix='run-', dir=base) as directory:
        os.umask(0o077)
        root = Path(directory)
        workspace = root / 'workspace'
        workspace.mkdir()
        subprocess.run(['git', 'init', '--quiet', '--initial-branch=main', workspace], check=True)
        data = root / 'data/sos'
        data.mkdir(parents=True)
        token = secrets.token_hex(32)
        (root / 'token').write_text(token, encoding='ascii')
        (data / 'daemon-token-digests').write_text(hashlib.sha256(token.encode()).hexdigest() + '\n', encoding='ascii')
        subprocess.run(['openssl', 'req', '-new', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
                        '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost',
                        '-keyout', str(root / 'key.pem'), '-out', str(root / 'cert.pem')], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        subprocess.run([keytool, '-importcert', '-noprompt', '-alias', 'localhost', '-file', root / 'cert.pem',
                        '-keystore', root / 'trust.p12', '-storepass', 'changeit'], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(root / 'cert.pem', root / 'key.pem')
        with socket.socket() as reservation:
            reservation.bind(('127.0.0.1', 0))
            port = reservation.getsockname()[1]
        model = ModelFixture()
        redirect_attempts = []
        sockets = set()

        async def provider(reader, writer):
            try:
                request = (await reader.readuntil(b'\r\n\r\n')).decode('ascii')
                size = next((int(line.split(':', 1)[1]) for line in request.splitlines() if line.lower().startswith('content-length:')), 0)
                if request.startswith('GET /v1/models '):
                    answer = {'data': [{'id': 'fixture-model'}]}
                elif request.startswith('POST /v1/chat/completions '):
                    answer = model.generate(json.loads(await reader.readexactly(size)))
                else:
                    raise ValueError('Unexpected fixture endpoint.')
                body = json.dumps(answer).encode()
                writer.write(f'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n'.encode() + body)
                await writer.drain()
            finally:
                writer.close()

        async def relay(reader, writer):
            incoming, outgoing = await asyncio.open_connection('127.0.0.1', port)
            pair = (writer, outgoing)
            sockets.add(pair)

            async def pipe(src, dst):
                while chunk := await src.read(65536):
                    dst.write(chunk)
                    await dst.drain()

            tasks = [asyncio.create_task(pipe(reader, outgoing)), asyncio.create_task(pipe(incoming, writer))]
            try:
                await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)
                sockets.discard(pair)
                outgoing.close()
                writer.close()

        async def drop_on_request():
            marker = root / 'drop-connection'
            while True:
                while not marker.exists():
                    await asyncio.sleep(.025)
                for pair in list(sockets):
                    for stream in pair:
                        stream.transport.abort()
                marker.unlink()

        async def redirect(reader, writer):
            try:
                request = await reader.readuntil(b'\r\n\r\n')
                redirect_attempts.append(request.split(b'\r\n', 1)[0])
                writer.write(b'HTTP/1.1 302 Found\r\nLocation: /wrong-target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n')
                await writer.drain()
            finally:
                writer.close()

        env = os.environ | {f'XDG_{kind}_HOME': str(root / kind.lower()) for kind in ('DATA', 'STATE', 'CONFIG', 'CACHE')}
        with (base / 'daemon.log').open('w') as log:
            daemon = await asyncio.create_subprocess_exec(daemon_binary, '--remote-port', str(port),
                '--workspace', workspace, 'daemon.sock', root / 'sessions', cwd=root,
                env=env, stdout=log, stderr=log)
            try:
                for _ in range(100):
                    if daemon.returncode is not None:
                        raise RuntimeError('Fixture daemon exited.')
                    try:
                        _, writer = await asyncio.open_connection('127.0.0.1', port)
                        writer.close()
                        break
                    except ConnectionRefusedError:
                        await asyncio.sleep(.05)
                else:
                    raise RuntimeError('Fixture daemon did not start.')
                async with (
                    await asyncio.start_server(relay, '127.0.0.1', 0, ssl=tls) as proxy,
                    await asyncio.start_server(redirect, '127.0.0.1', 0, ssl=tls) as redirects,
                    await asyncio.start_server(provider, '127.0.0.1', 0) as http,
                ):
                    env.setdefault('GRADLE_USER_HOME', str(source / 'build-ai/mobile-gradle'))
                    env.setdefault('ANDROID_USER_HOME', str(source / 'build-ai/mobile-android'))
                    env |= {'TMPDIR': str(base), 'SOS_MOBILE_LIVE_ROOT': str(root),
                            'SOS_MOBILE_LIVE_URL': f'wss://localhost:{proxy.sockets[0].getsockname()[1]}/sos',
                            'SOS_MOBILE_LIVE_REDIRECT': f'wss://localhost:{redirects.sockets[0].getsockname()[1]}/sos',
                            'SOS_MOBILE_LIVE_PROVIDER': f'http://127.0.0.1:{http.sockets[0].getsockname()[1]}/v1'}
                    with (base / 'gradle.log').open('w') as gradle_log:
                        gradle = await asyncio.create_subprocess_exec(gradle_binary, '-p', str(source / 'integrations/mobile'),
                            '--project-cache-dir', str(source / 'build-ai/mobile-project-cache'), '--console=plain',
                            *(['--offline'] if args.offline else []),
                            f'-PsosBuildDir={source / "build-ai/mobile"}', f'-Pkotlin.project.persistent.dir={source / "build-ai/mobile-kotlin"}',
                            '--max-workers=1', 'testDebugUnitTest',
                            cwd=source, env=env, stdout=gradle_log, stderr=gradle_log)
                        watcher = asyncio.create_task(drop_on_request())
                        try:
                            if await asyncio.wait_for(gradle.wait(), 540):
                                raise RuntimeError(f'Daemon fixture test failed. See {base / "gradle.log"}.')
                        finally:
                            watcher.cancel()
                            await asyncio.gather(watcher, return_exceptions=True)
                            if gradle.returncode is None:
                                gradle.terminate()
                                await gradle.wait()
                if redirect_attempts != [b'GET /sos HTTP/1.1'] or not model.calls:
                    raise RuntimeError('The daemon fixture did not exercise the expected connection paths.')
                print(f'Mobile JVM checks passed against the real daemon ({model.calls} fixture responses).')
            finally:
                if daemon.returncode is None:
                    daemon.terminate()
                    await asyncio.wait_for(daemon.wait(), 10)


asyncio.run(main())
