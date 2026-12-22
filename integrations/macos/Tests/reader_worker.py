"""Disposable integration fixture, run inside a TestHome. No installed CLI or API key."""

import asyncio
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import threading


release = threading.Event()
detached = threading.Event()
holding = threading.Event()
closing = threading.Event()
stream_start = threading.Event()
truncate = threading.Event()


class Provider(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == '/slow/models':
            Path('discovering').touch()
            release.wait(25)
            return
        if self.path != '/models':
            return self.send_error(404)
        self.respond({'data': [{'id': 'mock'}, {'id': 'second'}]})

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if self.path == '/responses':
            return self.serve_responses(data['input'])
        title = 'Generate a short session title' in str(data['messages'][0].get('content'))
        prompt = '\n'.join(str(m.get('content')) for m in data['messages'] if m['role'] == 'user')
        if not title:
            if 'Choose a check' in prompt:
                results = [m for m in data['messages'] if m['role'] == 'tool']
                if not results:
                    return self.tool('ask_choice', {'question': 'Which rows?', 'options': ['All', 'Matching']})
                if len(results) == 1:
                    return self.tool('bash_prompt', {'command': 'grep -F -e "$PATTERN" -- sample.txt | wc -l',
                        'mainCommand': 'grep', 'inputs': {'PATTERN': {'hidden': True}}})
            if not any(m['role'] == 'tool' for m in data['messages']):
                for trigger, name, args in [
                    ('Start nested agents', 'create_subsession', {'name': 'Reviewer', 'message': 'Delegate another check'}),
                    ('Delegate another check', 'create_subsession', {'name': 'Inspector', 'message': 'Read the nested sample'}),
                    ('Read the nested sample', 'read', {'filePath': str(Path.cwd() / 'sample.txt')}),
                ]:
                    if trigger in prompt:
                        return self.tool(name, args)
            if 'Save settings' in prompt and not any(m['role'] == 'tool' for m in data['messages']):
                arguments = {'filePath': str(Path.cwd() / 'sample.txt'), 'content': 'sample', 'explanation': 'Write fixture'}
                call = {'type': 'function', 'id': 'fixture-write', 'function': {'name': 'write', 'arguments': json.dumps(arguments)}}
                return self.respond({'choices': [{'message': {'role': 'assistant', 'tool_calls': [call]}, 'finish_reason': 'tool_calls'}]})
            if 'Hold this turn' in prompt:
                holding.set()
                release.wait(50)
                if closing.is_set():  # Withdrawal or Stop already closed the HTTP request.
                    return
            if 'Complete while detached' in prompt:
                detached.wait(50)
        answer = 'Shared conversation' if title else 'Shared **answer**\n\n```swift\nlet value = 42\n```'
        self.respond({'choices': [{'message': {'role': 'assistant', 'content': answer}, 'finish_reason': 'stop'}]})

    def serve_responses(self, items):
        def message(item_id, text):
            return {'type': 'message', 'id': item_id, 'role': 'assistant', 'status': 'completed',
                    'phase': 'final_answer', 'content': [{'type': 'output_text', 'text': text, 'annotations': []}]}

        if 'Generate a short session title' in str(items[0]):
            return self.respond({'id': 'title', 'status': 'completed', 'output': [message('msg_title', 'Stream test')]})
        if not stream_start.wait(25) or closing.is_set():
            return
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream; charset=utf-8')
        self.end_headers()

        def event(kind, **fields):
            data = json.dumps(dict(type='response.' + kind, **fields), ensure_ascii=False).encode()
            self.wfile.write(b'data: ' + data + b'\r\n\r\n')
            self.wfile.flush()

        if not truncate.is_set():
            event('output_text.delta', output_index=0, content_index=0, delta='Abandoned')
            truncate.wait(25)
            return  # End without response.completed. Retry must use a fresh attempt.
        event('reasoning_text.delta', output_index=0, delta='Private')
        for part in ('Ré', 'ponse'):
            event('output_text.delta', output_index=0, content_index=0, delta=part)
        if release.wait(25) and not closing.is_set():
            event('output_item.done', output_index=0, item=message('msg_answer', 'Final **answer**'))
            event('completed', response={'id': 'answer', 'status': 'completed', 'output': []})

    def tool(self, name, args):
        call = {'type': 'function', 'id': 'tool-' + name, 'function': {'name': name, 'arguments': json.dumps(args)}}
        self.respond({'choices': [{'message': {'role': 'assistant', 'tool_calls': [call]}, 'finish_reason': 'tool_calls'}]})

    def respond(self, value):
        payload = json.dumps(value).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        pass


async def send(peer, event_type, **fields):
    peer[1].write(json.dumps(dict(type=event_type, **fields)).encode() + b'\n')
    await peer[1].drain()


async def receive(peer, kind):
    async with asyncio.timeout(15):
        while True:
            event = json.loads(await peer[0].readline())
            assert event['type'] != 'provider.text_delta', 'Web peer did not opt into previews'
            if event['type'] == kind:
                return event
            if event['type'] == 'integration.ping':
                await send(peer, 'integration.pong', pingId=event['pingId'])
            if event['type'] in ('request.failed', 'execution.failed'):
                raise RuntimeError(event.get('error', event['type']))


async def connect():
    peer = await asyncio.open_unix_connection('s', limit=16 * 1024 * 1024)
    await receive(peer, 'daemon.ready')
    await send(peer, 'integration.configure', requestId='configuration', kind='web', mode='sane', workspace=str(Path.cwd()))
    await receive(peer, 'integration.configured')
    return peer


async def environment(sender, url):
    Path('ready').write_text(url)
    if await asyncio.to_thread(sys.stdin.buffer.read, 1) != b's':
        return
    await send(sender, 'message.send', text='Save settings', mode='slop', requestId='saved')
    session = (await receive(sender, 'session.created'))['session']['id']
    prompt = await receive(sender, 'permission.requested')
    assert prompt['permission'] == 'edit'
    await send(sender, 'permission.reply', permissionId=prompt['permissionId'], decision='always')
    await receive(sender, 'execution.completed')
    await send(sender, 'permissions.get')
    assert 'grants' not in await receive(sender, 'permissions.current')
    await send(sender, 'permissions.remembered')
    assert (await receive(sender, 'permissions.grants'))['grants'] == [{'permission': 'edit', 'scope': '*'}]
    observer = await connect()
    await send(observer, 'session.attach', sessionId=session)
    await receive(observer, 'session.attached')
    await send(observer, 'permissions.remembered')
    assert not (await receive(observer, 'permissions.grants'))['grants']
    await send(observer, 'permissions.forget')
    await receive(observer, 'request.failed')
    await send(observer, 'integration.close')
    await send(sender, 'permissions.forget')
    assert not (await receive(sender, 'permissions.grants'))['grants']
    await send(sender, 'integration.close')
    sender[1].close()
    await sender[1].wait_closed()
    defaults = await connect()
    await send(defaults, 'model.list', requestId='list')
    provider = (await receive(defaults, 'model.listed'))['models'][0]['provider']
    await send(defaults, 'model.select', requestId='change', provider=provider, model='second', context_limit=65536)
    await receive(defaults, 'model.selected')
    Path('saved').write_text(session)
    await asyncio.to_thread(sys.stdin.buffer.read, 1)
    await send(defaults, 'integration.close')


async def decisions(web):
    Path('ready').touch()
    session = (await asyncio.to_thread(sys.stdin.buffer.readline)).decode().strip()
    if not session:
        return
    await send(web, 'session.attach', sessionId=session, requestId='watch')
    attached = await receive(web, 'session.attached')
    await send(web, 'message.send', text='Racing submission', requestId='race')
    rejection = await receive(web, 'request.failed')
    assert rejection['requestId'] == 'race' and rejection['code'] == 'send_cooldown'
    Path('reserved').touch()
    if await asyncio.to_thread(sys.stdin.buffer.read, 1) != b'a':
        return
    permission = attached['live'].get('permission') or await receive(web, 'permission.requested')
    await send(web, 'permission.reply', requestId='once', permissionId=permission['permissionId'], decision='yes')
    await receive(web, 'permission.resolved')
    await send(web, 'integration.close')
    web[1].close()
    await web[1].wait_closed()
    Path('answered').touch()
    if await asyncio.to_thread(sys.stdin.buffer.read, 1) == b'f':
        detached.set()
        await asyncio.to_thread(sys.stdin.buffer.read, 1)


async def streaming(web):
    await send(web, 'message.send', text='Show the answer', requestId='stream')
    session = (await receive(web, 'session.created'))['session']['id']
    Path('ready').write_text(session)
    for command, gate in [(b's', stream_start), (b't', truncate), (b'f', release)]:
        if await asyncio.to_thread(sys.stdin.buffer.read, 1) != command:
            return
        gate.set()
    assert (await receive(web, 'execution.retry'))['retry']['attempt'] == 1
    final = await receive(web, 'provider.message_arrived')
    assert 'attempt' not in final and 'turnRequestId' not in final
    assert [part['text'] for m in final['messages'] for part in m['content'] if part['type'] == 'text'] == ['Final **answer**']
    await receive(web, 'execution.completed')
    Path('completed').touch()
    await asyncio.to_thread(sys.stdin.buffer.read, 1)


async def main():
    binary = Path(sys.argv[1])
    os.environ['PATH'] = str(binary.parent) + ':' + os.environ['PATH']
    subprocess.run([binary.with_name('git'), 'init', '--template=', '-q'], check=True, timeout=5)
    server = ThreadingHTTPServer(('127.0.0.1', 0), Provider)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    url = f'http://127.0.0.1:{server.server_port}'
    clean = 'environment' in sys.argv
    if not clean:
        config = Path('.config/sos/config.json')
        config.parent.mkdir(parents=True, exist_ok=True)
        provider = {'name': 'Mock', 'base_url': url}
        if 'streaming' in sys.argv:
            provider['api_type'] = 'responses'
        config.write_text(json.dumps({'provider': 'custom-test', 'model': 'mock', 'reasoning': 'none',
            'custom_providers': {'custom-test': provider}}))
        config.chmod(0o600)
    daemon = await asyncio.create_subprocess_exec(binary, 's', stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)
    try:
        async with asyncio.timeout(10):
            while not Path('s').exists():
                await asyncio.sleep(.025)
        sender = await connect()
        if 'streaming' in sys.argv:
            await streaming(sender)
            return
        if 'decisions' in sys.argv:
            await decisions(sender)
            return
        if 'turns' in sys.argv:
            Path('ready').touch()
            if await asyncio.to_thread(sys.stdin.buffer.read, 1) == b'f':
                release.set()
                await asyncio.to_thread(sys.stdin.buffer.read, 1)
            await send(sender, 'integration.close')
            return
        if clean:
            await environment(sender, url)
            return
        other = await connect()
        await send(other, 'message.send', text='Complete while detached', requestId='detached')
        await receive(other, 'session.created')
        await send(other, 'integration.close')
        other[1].close()
        await other[1].wait_closed()
        await send(sender, 'message.send', text='Hold this turn\n' + 'Long conversation.\n' * 80, requestId='in-progress')
        session = (await receive(sender, 'session.created'))['session']['id']
        await send(sender, 'message.queue', requestId='pending', sessionId=session, afterRequestId='in-progress', text='Pending from web')
        await receive(sender, 'message.queued')
        detached.set()
        if not await asyncio.to_thread(holding.wait, 8):
            raise RuntimeError('The provider never reached the held turn')
        Path('ready').write_text(session)
        while True:
            command = await asyncio.to_thread(sys.stdin.buffer.read, 1)
            if command == b'r':
                await send(sender, 'session.rename', requestId='rename', sessionId=session, title='Renamed by web')
                await receive(sender, 'session.renamed')
            elif command == b'f':
                await send(sender, 'message.unqueue', requestId='clear', sessionId=session, afterRequestId='in-progress', previousQueueId='pending')
                await receive(sender, 'message.unqueued')
                release.set()
                await receive(sender, 'execution.completed')
                Path('completed').touch()
            else:
                break
        await send(sender, 'integration.close')
    finally:
        closing.set()
        stream_start.set()
        truncate.set()
        release.set()
        detached.set()
        if daemon.returncode is None:
            daemon.terminate()
            await daemon.wait()
        server.server_close()


asyncio.run(main())
