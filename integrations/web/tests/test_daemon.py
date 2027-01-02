"""Exercise the native browser/TLS/Unix boundary without a model provider."""

import asyncio
import base64
import json
import os
import re
from pathlib import Path
import ssl
import tempfile
import unittest
import uuid

from aiohttp import ClientSession, WSServerHandshakeError, WSMsgType
from aiohttp import web
from native_transport import NativeWebServer

ROOT = Path(__file__).resolve().parents[3]


class BridgeTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        (ROOT / 'build-ai/tmp').mkdir(parents=True, exist_ok=True)
        self.directory = self.enterContext(tempfile.TemporaryDirectory(dir=ROOT / 'build-ai/tmp'))
        self.path = str(Path(self.directory).relative_to(Path.cwd()) / 's.sock')
        self.configured_workspace = self.directory
        self.requests = []
        self.writers = []
        self.tasks = set()
        self.events = asyncio.Queue()
        self.record = {'id': 'm1', 'role': 'user', 'content': [{'type': 'text', 'text': 'Saved text'}]}
        self.history = [self.record]
        self.session = {'id': 'a' * 32, 'title': 'Saved conversation', 'mode': 'sane'}
        self.server = await asyncio.start_unix_server(self.accept, path=self.path)
        self.addAsyncCleanup(self.stop_daemon)
        self.native = NativeWebServer(Path(self.directory) / 'native', self.path, self.directory, unload_grace_ms=500)
        self.addAsyncCleanup(self.native.cleanup)
        await self.native.start()
        self.origin = self.native.public_url
        self.client = ClientSession(base_url=self.origin)
        self.addAsyncCleanup(self.client.close)
        self.identity = str(uuid.uuid4())

    async def stop_daemon(self):
        self.server.close()
        await self.server.wait_closed()
        for writer in self.writers:
            writer.close()
        await asyncio.gather(*self.tasks, return_exceptions=True)

    async def emit(self, writer, value):
        writer.write((json.dumps(value) + '\n').encode())
        await writer.drain()

    async def accept(self, reader, writer):
        self.tasks.add(asyncio.current_task())
        self.writers.append(writer)
        try:
            await self.emit(writer, {'type': 'daemon.ready', 'protocolVersion': 7, 'info': {}})
            while line := await reader.readline():
                value = json.loads(line)
                self.requests.append(value)
                await self.events.put(value)
                kind, request = value['type'], value.get('requestId')
                if kind == 'integration.close':
                    break
                if kind == 'integration.configure':
                    await self.emit(writer, {'type': 'integration.configured', 'requestId': request,
                                             'workspace': self.configured_workspace, 'info': {'workspace': self.configured_workspace}})
                elif kind == 'session.list':
                    await self.emit(writer, {'type': 'session.listed', 'requestId': request, 'sessions': [self.session]})
                elif kind in ('session.attach', 'session.history'):
                    header = {'requestId': request, 'sessionId': self.session['id'], 'messageCount': len(self.history)}
                    await self.emit(writer, dict(header, type='session.attach_started', session=self.session, purpose='page',
                                                page={'first': 'm1', 'last': 'm1', 'hasOlder': False, 'hasNewer': False}))
                    for index, record in enumerate(self.history):
                        data = json.dumps(record)
                        for part, fragment in enumerate((data[:10], data[10:])):
                            await self.emit(writer, dict(header, type='session.history_chunk', messageIndex=index, partIndex=part, last=part == 1, data=fragment))
                    await self.emit(writer, dict(header, type='session.attached'))
                elif kind == 'implementation.state':
                    await self.emit(writer, {'type': 'implementation.updated', 'requestId': request, 'implementation': None})
                elif kind == 'message.send':
                    await self.emit(writer, {'type': 'message.accepted', 'requestId': request, 'sessionId': self.session['id']})
                elif kind == 'session.new':
                    await self.emit(writer, {'type': 'session.reset', 'requestId': request})
        finally:
            writer.close()
            await writer.wait_closed()
            self.tasks.discard(asyncio.current_task())

    async def connect(self, identity=None):
        return await self.client.ws_connect('/sos?client=' + (identity or self.identity), headers={'Origin': self.origin})

    async def until(self, websocket, kind):
        for _ in range(20):
            value = await websocket.receive_json(timeout=2)
            if value['type'] == kind:
                return value
        self.fail(f'Missing {kind}')

    async def wait_request(self, kind):
        async with asyncio.timeout(2):
            while True:
                value = await self.events.get()
                if value['type'] == kind:
                    return value

    async def test_same_origin_and_host_required_before_daemon_connection(self):
        for headers in ({}, {'Origin': 'null'}, {'Origin': 'https://example.com'}, {'Origin': self.origin, 'Host': 'evil.example'}):
            with self.assertRaises(WSServerHandshakeError) as error:
                await self.client.ws_connect('/sos?client=' + self.identity, headers=headers)
            self.assertEqual(error.exception.status, 403)
        self.assertFalse(self.writers)

    async def test_switch_daemon_verifies_tls_and_auth_before_replacing_local_connection(self):
        directory = Path(self.directory)
        cert, key = directory / 'remote.pem', directory / 'remote-key.pem'
        openssl = await asyncio.create_subprocess_exec(
            'openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
            '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost',
            '-out', str(cert), '-keyout', str(key), stderr=asyncio.subprocess.DEVNULL)
        self.assertEqual(await openssl.wait(), 0)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, key)
        token = 'a' * 64
        remote_requests = []

        async def upstream(request):
            if request.headers.get('Authorization') != 'Bearer ' + token:
                raise web.HTTPUnauthorized()
            socket = web.WebSocketResponse()
            await socket.prepare(request)
            await socket.send_json({'type': 'daemon.ready', 'protocolVersion': 7})
            async for message in socket:
                value = message.json()
                remote_requests.append(value)
                if value['type'] == 'integration.configure':
                    await socket.send_json({'type': 'integration.configured', 'workspace': '/remote/project'})
                elif value['type'] == 'session.list':
                    await socket.send_json({'type': 'session.listed', 'requestId': value['requestId'], 'sessions': []})
                elif value['type'] == 'integration.close':
                    break
            return socket

        app = web.Application()
        app.router.add_get('/sos', upstream)
        runner = web.AppRunner(app)
        await runner.setup()
        self.addAsyncCleanup(runner.cleanup)
        await web.TCPSite(runner, '127.0.0.1', 0, ssl_context=tls).start()
        port = runner.addresses[0][1]
        native = NativeWebServer(directory / 'remote-native', self.path, self.directory,
                                 env=dict(os.environ, SSL_CERT_FILE=str(cert)))
        self.addAsyncCleanup(native.cleanup)
        await native.start()
        async with ClientSession(base_url=native.public_url) as client:
            headers = {'Origin': native.public_url}
            path = '/sos?client=' + self.identity
            async with client.ws_connect(path, headers=headers) as local:
                await self.until(local, 'daemon.ready')
                for host, secret, origin, status in (
                    ('localhost', token, 'https://other.example', 403),
                    ('127.0.0.1', token, native.public_url, 502),
                    ('localhost', 'wrong', native.public_url, 502),
                    ('localhost', token, native.public_url, 200),
                ):
                    async with client.post('/host/daemon', headers={'Origin': origin}, json={
                        'client': self.identity, 'mode': 'remote', 'url': f'wss://{host}:{port}/sos', 'token': secret,
                    }) as response:
                        self.assertEqual(response.status, status, await response.text())
                    if status != 200:
                        await local.send_json({'type': 'session.list', 'requestId': 'keep-local'})
                        await self.until(local, 'session.listed')
            with self.assertRaises(WSServerHandshakeError) as error:
                await client.ws_connect(path, headers=headers)
            self.assertEqual(error.exception.status, 409)
            async with client.ws_connect(path + '&remote=1', headers=headers) as remote:
                ready = await self.until(remote, 'daemon.ready')
                self.assertEqual(ready['info']['workspace'], '/remote/project')
                await remote.send_json({'type': 'session.list', 'requestId': 'remote-list'})
                self.assertEqual((await self.until(remote, 'session.listed'))['requestId'], 'remote-list')
            async with client.post('/host/daemon', headers=headers, json={'client': self.identity, 'mode': 'local'}) as response:
                self.assertEqual(response.status, 200, await response.text())
            async with client.ws_connect(path, headers=headers) as local:
                await self.until(local, 'daemon.ready')
        self.assertEqual([request['type'] for request in remote_requests[:2]], ['integration.configure', 'session.list'])

    async def test_favicon_is_a_local_png_served_by_the_production_asset_route(self):
        async with self.client.get('/') as response:
            self.assertEqual(response.status, 200)
            html = await response.text()
        icon = re.search(r'<link rel="icon"[^>]+href="(/assets/favicon-buoy-[^\"]+\.png)"', html)
        self.assertIsNotNone(icon, html)
        async with self.client.get(icon[1]) as response:
            self.assertEqual(response.status, 200)
            self.assertEqual(response.headers['Content-Type'], 'image/png')
            self.assertEqual(await response.read(), (ROOT / 'integrations/web/frontend/src/assets/favicon-buoy.png').read_bytes())
        self.assertFalse(self.writers, 'A favicon fetch must not create a daemon integration')

    async def test_browser_refresh_preserves_execution_permissions_and_heartbeats(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'session.attach', 'requestId': 'attach', 'sessionId': self.session['id']})
        await self.until(socket, 'session.attached')
        await socket.send_json({'type': 'message.send', 'requestId': 'send', 'text': 'Only once'})
        await self.until(socket, 'message.accepted')
        permission = {'type': 'permission.requested', 'permissionId': 'p1', 'tool': 'write'}
        await self.emit(self.writers[0], permission)
        await self.until(socket, 'permission.requested')
        await socket.close()
        await self.emit(self.writers[0], {'type': 'integration.ping', 'pingId': 'health'})
        self.assertEqual((await self.wait_request('integration.pong'))['pingId'], 'health')
        self.assertNotIn('integration.close', [item['type'] for item in self.requests])
        restored = await self.connect()
        ready = await self.until(restored, 'daemon.ready')
        self.assertTrue(ready['live']['executing'])
        self.assertEqual(ready['live']['permission'], permission)
        completed = await self.until(restored, 'session.attached')
        self.assertTrue(completed['live']['executing'])
        self.assertEqual(len(self.writers), 1)
        self.assertEqual(sum(item['type'] == 'session.attach' for item in self.requests), 1)
        self.assertEqual(sum(item['type'] == 'message.send' for item in self.requests), 1)
        await restored.close()

    async def test_refresh_does_not_restart_the_shared_send_countdown(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'session.attach', 'requestId': 'attach', 'sessionId': self.session['id']})
        await self.until(socket, 'session.attached')
        await self.emit(self.writers[0], {'type': 'message.accepted', 'turnRequestId': 'other',
                                         'info': {'send_wait_ms': 50, 'execution_model': 'test'}})
        await self.until(socket, 'message.accepted')
        await socket.close()
        await asyncio.sleep(.075)
        restored = await self.connect()
        ready = await self.until(restored, 'daemon.ready')
        self.assertEqual(ready['info']['send_wait_ms'], 0)
        self.assertEqual(ready['live']['turnRequestId'], 'other')
        self.assertTrue(ready['live']['executing'])
        await restored.close()

    async def test_duplicate_tab_cannot_take_over_or_cancel(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        with self.assertRaises(WSServerHandshakeError) as error:
            await self.connect()
        self.assertEqual(error.exception.status, 409)
        self.assertFalse(socket.closed)
        independent = await self.connect(str(uuid.uuid4()))
        await self.until(independent, 'daemon.ready')
        self.assertEqual(len(self.writers), 2)
        await socket.close()
        await independent.close()

    async def test_configuration_is_server_owned_and_bad_input_is_not_forwarded(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        for value in ([], {'type': 'integration.configure', 'requestId': 'bad', 'workspace': '/'},
                      {'type': 'message.send', 'requestId': 'bridge:restore'}, {'type': 'workspace.file', 'requestId': 'raw'}):
            await socket.send_json(value)
            result = await self.until(socket, 'request.failed')
            self.assertEqual(result['error'], 'Invalid browser request.')
        await socket.send_json({'type': 'message.send', 'requestId': 'good', 'workspace': '/', 'text': 'Hello'})
        await self.until(socket, 'message.accepted')
        self.assertEqual(self.requests[-1]['workspace'], self.directory)
        await socket.close()

    async def test_private_webhook_commands_cannot_reach_a_local_daemon(self):
        socket = await self.connect()
        self.addAsyncCleanup(socket.close)
        await self.until(socket, 'daemon.ready')
        frames = [json.dumps({'type': f'{prefix}.{name}', 'requestId': 'private', 'key': 'not-for-logs'})
                  for prefix in ('crewmate', 'navigator') for name in ('webhookProfile', 'ingest')]
        frames.extend([
            r'{"ty\u0070e":"crewmate.\u0077ebhookProfile","requestId":"private"}',
            r'{"type":"session.list","\u0074ype":"navigator.ingest","requestId":"private"}',
            '\ufeff{"type":"crewmate.webhookProfile","requestId":"private"}',
        ])
        for frame in frames:
            await socket.send_str(frame)
            result = await self.until(socket, 'request.failed')
            self.assertEqual(result['error'], 'Invalid browser request.')
            self.assertNotIn('not-for-logs', json.dumps(result))
        await socket.send_json({'type': 'session.list', 'requestId': 'ok'})
        await self.until(socket, 'session.listed')
        self.assertEqual([request['type'] for request in self.requests], ['integration.configure', 'session.list'])

    async def attach_for_preview(self):
        socket = await self.connect()
        self.addAsyncCleanup(socket.close)
        ready = await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'session.attach', 'requestId': 'attach', 'sessionId': self.session['id']})
        await self.until(socket, 'session.attached')
        return socket, {'fileKey': ready['fileKey'], 'sessionId': self.session['id']}

    async def test_image_preview_requires_the_attached_tab_session_and_a_stable_file(self):
        socket, context = await self.attach_for_preview()
        preview = dict(context, type='workspace.image', path='preview.png')
        for field in ({'fileKey': 'expired'}, {'sessionId': 'b' * 32}, {'path': 'notes.txt'}):
            await socket.send_json(dict(preview, requestId='invalid', **field))
            self.assertEqual((await self.until(socket, 'request.failed'))['requestId'], 'invalid')
        self.assertFalse(any(item['type'].startswith('workspace.') for item in self.requests))

        await socket.send_json(dict(preview, requestId='view'))
        for offset in (0, 3):
            request = await self.wait_request('workspace.file')
            self.assertEqual(request['offset'], offset)
            self.assertTrue(request['requestId'].startswith('bridge:file:'))
            await self.emit(self.writers[0], {'type': 'workspace.file_chunk', 'requestId': request['requestId'],
                'size': 6, 'device': 1, 'inode': 2, 'mtime': 123 + offset, 'data': 'YWJj'})
        result = await socket.receive_json(timeout=2)
        self.assertEqual((result['type'], result['requestId']), ('request.failed', 'view'))
        self.assertNotIn('data', result)

    async def test_video_preview_returns_only_the_requested_chunk_and_preserves_file_identity(self):
        socket, context = await self.attach_for_preview()
        size = 10 * 1024 * 1024
        identity = [1, 2**53 + 1, 1720000000000000001]
        for path, mime, offset, data in (
            ('clips/first take.MP4', 'video/mp4', 0, 'YWJj'),
            ('clip.webm', 'video/webm', size - 1, '/w=='),
        ):
            with self.subTest(path=path):
                await socket.send_json(dict(context, type='workspace.video', requestId=path, path=path, offset=offset))
                request = await self.wait_request('workspace.file')
                self.assertTrue(request['requestId'].startswith('bridge:file:'))
                self.assertEqual(request['sessionId'], context['sessionId'])
                self.assertEqual((request['path'], request['offset']), (path, offset))
                await self.emit(self.writers[0], {'type': 'workspace.file_chunk', 'requestId': request['requestId'],
                    'size': size, 'device': identity[0], 'inode': identity[1], 'mtime': identity[2], 'data': data})
                result = await socket.receive_json(timeout=2)
                self.assertEqual(json.loads(result.pop('identity')), identity)
                self.assertEqual(result, {'type': 'workspace.video', 'requestId': path, 'mime': mime, 'size': size, 'data': data})

    async def test_video_preview_rejects_invalid_requests_before_reading_the_file(self):
        socket, context = await self.attach_for_preview()
        video = dict(context, type='workspace.video', requestId='video', path='clip.mp4', offset=0)
        for change in ({'fileKey': 'expired'}, {'sessionId': 'b' * 32}, {'path': 'still.png'}, {'path': 'clip.mov'},
                       {'path': 'x' * 4093 + '.mp4'}, {'offset': -1}, {'offset': 10 * 1024 * 1024},
                       {'offset': 1.5}, {'offset': '0'}, {'offset': None}, {'offset': True},
                       {'type': 'workspace.image'}, {'type': 'workspace.preview'}):
            with self.subTest(change=change):
                await socket.send_json(dict(video, **change))
                self.assertEqual((await self.until(socket, 'request.failed'))['requestId'], 'video')
        self.assertFalse(any(item['type'].startswith('workspace.') for item in self.requests))

    async def test_video_preview_rejects_oversize_or_inconsistent_chunks_without_returning_bytes(self):
        socket, context = await self.attach_for_preview()
        limit = 10 * 1024 * 1024
        large_chunk = base64.b64encode(bytes(512 * 1024 + 1)).decode()
        for offset, size, data in ((0, limit + 1, 'YWJj'), (0, limit, large_chunk), (0, 3, ''),
                                   (3, 3, 'YWJj'), (1, 3, 'YWJj')):
            with self.subTest(offset=offset, size=size):
                await socket.send_json(dict(context, type='workspace.video', requestId='view', path='clip.mp4', offset=offset))
                request = await self.wait_request('workspace.file')
                await self.emit(self.writers[0], {'type': 'workspace.file_chunk', 'requestId': request['requestId'],
                    'size': size, 'device': 1, 'inode': 2, 'mtime': 123, 'data': data})
                result = await socket.receive_json(timeout=2)
                self.assertEqual((result['type'], result['requestId']), ('request.failed', 'view'))
                self.assertNotIn('data', result)
                if size > limit:
                    self.assertIn('10 MiB', result['error'])

    async def test_explicit_release_closes_only_its_unix_integration(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'integration.close'})
        await socket.receive(timeout=2)
        await self.wait_request('integration.close')
        restored = await self.connect()
        await self.until(restored, 'daemon.ready')
        self.assertEqual(len(self.writers), 2)
        await restored.close()

    async def test_new_clears_live_state_and_parent_preview_keeps_branch_attachment(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await self.emit(self.writers[0], {'type': 'session.attach_started', 'sessionId': 'branch', 'session': {'id': 'branch'}})
        await self.until(socket, 'session.attach_started')
        await self.emit(self.writers[0], {'type': 'implementation.updated', 'implementation': {'status': 'waiting'}})
        await self.until(socket, 'implementation.updated')
        await self.emit(self.writers[0], {'type': 'session.attach_started', 'sessionId': 'parent', 'session': {'id': 'parent'},
                                        'info': {'implementation_view': True, 'discussion_id': 'parent'}})
        await self.until(socket, 'session.attach_started')
        await socket.close()
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        self.assertEqual(ready['session']['id'], 'branch')
        await self.until(socket, 'session.attached')
        await socket.send_json({'type': 'session.new', 'requestId': 'new'})
        await self.until(socket, 'session.reset')
        await socket.close()
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        self.assertIsNone(ready['session'])
        self.assertIsNone(ready['live']['implementation'])
        await socket.close()

    async def test_shutdown_releases_daemon_connections(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        self.native.server.terminate()
        await self.wait_request('integration.close')
        await self.native.server.wait()
        await socket.close()

    async def test_typed_restore_preserves_opaque_documents_and_correlates_prompt_resolution(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        info = {'execution_model': None, 'auto_plan_running': False, 'provider_extension': {'nested': [1, 'kept']}}
        permission = {'type': 'permission.requested', 'permissionId': 'current', 'arguments': {'unknown': [True]}}
        question = {'type': 'question.requested', 'questionId': 'current', 'question': 'Choose', 'options': ['One']}
        implementation = {'status': 'waiting', 'steps': [], 'unknown_extension': {'retained': True}}
        for event in [dict(type='session.updated', info=info), permission, question,
                      dict(type='implementation.updated', implementation=implementation),
                      dict(type='permission.resolved', permissionId='old'), dict(type='question.answered', questionId='old')]:
            await self.emit(self.writers[0], event)
            await self.until(socket, event['type'])
        await socket.close()
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        self.assertEqual(ready['info'], info)
        self.assertEqual(ready['live']['permission'], permission)
        self.assertEqual(ready['live']['question'], question)
        self.assertEqual(ready['live']['implementation'], implementation)
        self.assertFalse(ready['live']['executing'])
        await socket.close()

    async def attached_reload(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await self.emit(self.writers[0], {'type': 'session.created', 'requestId': 'send', 'session': self.session})
        await self.until(socket, 'session.created')
        return socket

    def history_reads(self):
        return [item for item in self.requests if item['type'] == 'session.history']

    async def test_reload_during_manual_summary_restores_after_it_finishes(self):
        socket = await self.attached_reload()
        await self.emit(self.writers[0], {'type': 'compaction.started', 'requestId': 'compact', 'sessionId': self.session['id']})
        await self.until(socket, 'compaction.started')
        await socket.close()
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        self.assertEqual(ready['live']['summary']['requestId'], 'compact')
        await asyncio.sleep(0.2)
        self.assertEqual(self.history_reads(), [])
        await self.emit(self.writers[0], {'type': 'compaction.completed', 'requestId': 'compact', 'sessionId': self.session['id']})
        await self.until(socket, 'session.attached')
        self.assertEqual(len(self.history_reads()), 1)
        await socket.close()

    async def test_reload_drops_history_transfer_started_for_previous_page(self):
        socket = await self.attached_reload()
        header = {'requestId': 'old', 'sessionId': self.session['id'], 'messageCount': 1}
        await self.emit(self.writers[0], dict(header, type='session.attach_started', session=self.session, purpose='page',
                                              page={'first': 'm1', 'last': 'm1', 'hasOlder': False, 'hasNewer': False}))
        await self.until(socket, 'session.attach_started')
        await socket.close()
        socket = await self.connect()
        await self.until(socket, 'session.attached')
        await self.emit(self.writers[0], dict(header, type='session.history_chunk', messageIndex=0, partIndex=0, last=True,
                                              data=json.dumps(self.record)))
        await self.emit(self.writers[0], dict(header, type='session.attached'))
        await self.emit(self.writers[0], {'type': 'session.listed', 'requestId': 'marker', 'sessions': []})
        received = []
        while (value := await socket.receive_json(timeout=2)).get('requestId') != 'marker':
            received.append(value)
        self.assertFalse([item for item in received if item.get('requestId') == 'old'])
        await socket.close()

    async def test_answered_question_is_not_restored(self):
        socket = await self.attached_reload()
        await self.emit(self.writers[0], {'type': 'question.requested', 'questionId': 'q1', 'question': 'Choose', 'options': ['One']})
        await self.until(socket, 'question.requested')
        await socket.send_json({'type': 'question.reply', 'requestId': 'answer', 'questionId': 'q1', 'choice': 0})
        await self.wait_request('question.reply')
        await self.emit(self.writers[0], {'type': 'question.answered', 'requestId': 'answer'})
        await self.until(socket, 'question.answered')
        await socket.close()
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        self.assertIsNone(ready['live']['question'])
        await socket.close()

    async def test_initial_conversation_uses_daemon_default_without_changing_launch(self):
        self.configured_workspace = '/selected'
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        configured = await self.wait_request('integration.configure')
        self.assertEqual(configured['kind'], 'web')
        self.assertEqual(configured['workspace'], self.directory)
        self.assertEqual(ready['info']['workspace'], '/selected')
        await socket.send_json({'type': 'message.send', 'requestId': 'send', 'text': 'Hello', 'workspace': self.directory})
        self.assertEqual((await self.wait_request('message.send'))['workspace'], '/selected')
        await socket.close()

    async def test_new_conversation_uses_daemon_workspace_not_browser_or_launch_workspace(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await self.emit(self.writers[0], {'type': 'session.reset', 'requestId': 'new', 'workspace': '/selected', 'info': {'workspace': '/selected'}})
        await self.until(socket, 'session.reset')
        await socket.send_json({'type': 'message.send', 'requestId': 'send', 'text': 'Hello', 'workspace': '/browser'})
        self.assertEqual((await self.wait_request('message.send'))['workspace'], '/selected')
        await socket.close()

    async def test_detached_turn_prompt_survives_another_reload(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        prompt = {'type': 'question.requested', 'sessionId': self.session['id'], 'questionId': 'q1',
                  'question': 'Continue?', 'options': ['Yes', 'No']}
        header = {'requestId': 'resume', 'sessionId': self.session['id'], 'messageCount': 0}
        await self.emit(self.writers[0], dict(header, type='session.attach_started', session=self.session))
        await self.emit(self.writers[0], dict(header, type='session.attached', live={
            'executing': True, 'question': prompt, 'permission': None}))
        await self.until(socket, 'session.attached')
        await socket.close()
        socket = await self.connect()
        restored = await self.until(socket, 'session.attached')
        self.assertTrue(restored['live']['executing'])
        self.assertEqual(restored['live']['question'], prompt)
        await socket.close()

    async def test_bash_prompt_reload_rejection_and_acknowledgement_never_replay_values(self):
        socket = await self.attached_reload()
        prompt = {'type': 'bash_prompt.requested', 'sessionId': self.session['id'], 'questionId': 'bash-1',
                  'command': 'grep -F -e "$PATTERN" -- file.txt', 'workdir': self.directory, 'fields': {'PATTERN': True}}
        await self.emit(self.writers[0], prompt)
        await self.until(socket, 'bash_prompt.requested')
        await socket.close()
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        self.assertEqual(ready['live']['question'], prompt)
        self.assertTrue(ready['live']['executing'])
        self.assertEqual((await self.until(socket, 'session.attached'))['live']['question'], prompt)
        for kind in ('bash_prompt.reply', 'bash_prompt.reject'):
            request_id = kind + '-test'
            fields = {'values': {'PATTERN': 'private-test-input'}} if kind.endswith('.reply') else {}
            await socket.send_json({'type': kind, 'requestId': request_id, 'questionId': prompt['questionId'], **fields})
            self.assertEqual((await self.wait_request(kind)).get('values'), fields.get('values'))
            # A rejected reply leaves the request restorable, without retaining its values.
            await self.emit(self.writers[0], {'type': 'request.failed', 'requestId': request_id, 'error': 'Invalid Bash prompt reply'})
            await self.until(socket, 'request.failed')
            await socket.close()
            socket = await self.connect()
            ready = await self.until(socket, 'daemon.ready')
            self.assertEqual(ready['live']['question'], prompt)
            self.assertNotIn('private-test-input', json.dumps(ready))
            await self.until(socket, 'session.attached')
            await socket.send_json({'type': kind, 'requestId': request_id + '-accepted', 'questionId': prompt['questionId'], **fields})
            await self.wait_request(kind)
            await self.emit(self.writers[0], {'type': 'bash_prompt.answered', 'requestId': request_id + '-accepted'})
            await self.until(socket, 'bash_prompt.answered')
            await socket.close()
            socket = await self.connect()
            self.assertIsNone((await self.until(socket, 'daemon.ready'))['live']['question'])
            await self.until(socket, 'session.attached')
            self.assertEqual(sum(item['type'] == kind for item in self.requests), 2)
            await self.emit(self.writers[0], prompt)
            await self.until(socket, 'bash_prompt.requested')
        await self.emit(self.writers[0], {'type': 'execution.cancelled'})
        await self.until(socket, 'execution.cancelled')
        await socket.close()
        socket = await self.connect()
        self.assertIsNone((await self.until(socket, 'daemon.ready'))['live']['question'])
        await socket.close()
        self.assertEqual(len(self.writers), 1)
        self.assertFalse(any(item['type'] in ('message.send', 'session.attach') for item in self.requests))

    async def test_first_worktree_switch_is_retained_across_reload_without_replaying(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await self.emit(self.writers[0], {'type': 'worktree.switched', 'sessionId': self.session['id'],
                                        'info': {'workspace': '/selected'}})
        await self.until(socket, 'worktree.switched')
        await socket.close()
        socket = await self.connect()
        ready = await self.until(socket, 'daemon.ready')
        self.assertEqual(ready['session']['id'], self.session['id'])
        self.assertFalse(ready['live']['executing'])
        await self.until(socket, 'session.attached')
        self.assertEqual(sum(item['type'] == 'session.history' for item in self.requests), 1)
        self.assertFalse(any(item['type'] in ('session.attach', 'worktree.switch', 'message.send') for item in self.requests))
        await socket.close()

    async def test_unload_release_resumes_on_reload_and_closes_after_grace(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'session.attach', 'requestId': 'attach', 'sessionId': self.session['id']})
        await self.until(socket, 'session.attached')
        await socket.send_json({'type': 'integration.close', 'reason': 'unload'})
        await socket.receive(timeout=2)
        await socket.close()
        # A reload of the same tab within the grace period keeps its daemon integration.
        restored = await self.connect()
        ready = await self.until(restored, 'daemon.ready')
        self.assertEqual(ready['session']['id'], self.session['id'])
        await asyncio.sleep(1)
        self.assertNotIn('integration.close', [item['type'] for item in self.requests])
        self.assertEqual(len(self.writers), 1)
        # A closed tab does not return: its integration is released after the grace period.
        await restored.send_json({'type': 'integration.close', 'reason': 'unload'})
        await restored.receive(timeout=2)
        await restored.close()
        await self.wait_request('integration.close')
        fresh = await self.connect()
        ready = await self.until(fresh, 'daemon.ready')
        self.assertIsNone(ready['session'])
        self.assertEqual(len(self.writers), 2)
        await fresh.close()

    async def test_invalid_release_is_rejected_without_closing(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'integration.close', 'reason': 'other'})
        self.assertEqual((await self.until(socket, 'request.failed'))['error'], 'Invalid browser request.')
        self.assertNotIn('integration.close', [item['type'] for item in self.requests])
        await socket.close()

    async def test_slow_browser_is_disconnected_without_losing_daemon_heartbeats(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        # Do not consume the browser socket while filling its bounded outgoing queue.
        for _ in range(24):
            await self.emit(self.writers[0], {'type': 'session.listed', 'padding': 'x' * (2 * 1024 * 1024)})
        await self.emit(self.writers[0], {'type': 'integration.ping', 'pingId': 'after-overflow'})
        self.assertEqual((await self.wait_request('integration.pong'))['pingId'], 'after-overflow')
        async with asyncio.timeout(10):
            while (await socket.receive()).type == WSMsgType.TEXT:
                pass
        await socket.close()
        restored = await self.connect()
        await self.until(restored, 'daemon.ready')
        self.assertEqual(len(self.writers), 1)
        await restored.close()
        log = (self.native.directory / 'web.log').read_text()
        self.assertIn('Browser queue byte limit exceeded', log)
        self.assertNotIn('padding', log)

    async def test_buffered_history_burst_reaches_a_healthy_browser_and_restores(self):
        self.history = [dict(self.record, id=f'm{index}') for index in range(40)]
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'session.attach', 'requestId': 'attach', 'sessionId': self.session['id']})
        for restoring in (False, True):
            if restoring:
                socket = await self.connect()
                await self.until(socket, 'daemon.ready')
            header = await socket.receive_json(timeout=2)
            self.assertEqual(header['type'], 'session.attach_started')
            for index, record in enumerate(self.history):
                parts = [await socket.receive_json(timeout=2) for _ in range(2)]
                self.assertEqual([part['messageIndex'] for part in parts], [index, index])
                self.assertEqual([part['partIndex'] for part in parts], [0, 1])
                self.assertEqual(json.loads(''.join(part['data'] for part in parts)), record)
            self.assertEqual((await socket.receive_json(timeout=2))['type'], 'session.attached')
            await self.emit(self.writers[0], {'type': 'integration.ping', 'pingId': 'after-burst'})
            self.assertEqual((await self.wait_request('integration.pong'))['pingId'], 'after-burst')
            await socket.close()
        self.assertEqual(sum(item['type'] == 'session.attach' for item in self.requests), 1)
        self.assertEqual(sum(item['type'] == 'session.history' for item in self.requests), 1)

    async def test_live_burst_survives_a_brief_browser_pause(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        # A busy page/network can briefly stop reading while tools publish a burst.
        # This is below the byte budget and must not be treated as a stalled peer.
        count = 192
        for index in range(count):
            await self.emit(self.writers[0], {'type': 'provider.message_arrived', 'index': index,
                                            'padding': 'x' * 65536})
        async with asyncio.timeout(10):
            for index in range(count):
                self.assertEqual((await socket.receive_json())['index'], index)
        await self.emit(self.writers[0], {'type': 'integration.ping', 'pingId': 'after-live-burst'})
        self.assertEqual((await self.wait_request('integration.pong'))['pingId'], 'after-live-burst')
        await socket.close()

    async def test_capacity_is_bounded_and_binary_input_does_not_close_daemon(self):
        sockets = []
        for _ in range(32):
            socket = await self.connect(str(uuid.uuid4()))
            await self.until(socket, 'daemon.ready')
            sockets.append(socket)
        with self.assertRaises(WSServerHandshakeError) as error:
            await self.connect(str(uuid.uuid4()))
        self.assertEqual(error.exception.status, 503)
        await sockets[0].send_bytes(b'not JSON text')
        await sockets[0].receive(timeout=2)
        for socket in sockets:
            await socket.close()
        self.assertNotIn('integration.close', [item['type'] for item in self.requests])

    async def test_tls_rejects_missing_client_certificate_before_opening_unix_socket(self):
        context = ssl.create_default_context(cafile=self.native.directory / 'tls/client/ca.pem')
        with self.assertRaises((ssl.SSLError, ConnectionError)):
            reader, writer = await asyncio.open_connection('127.0.0.1', self.native.relay_port,
                                                          ssl=context, server_hostname='sos-web-relay')
            try:
                self.assertEqual(await asyncio.wait_for(reader.read(1), 2), b'')
                raise ConnectionError('Peer rejected the unauthenticated connection')
            finally:
                writer.close()
                try:
                    await writer.wait_closed()
                except (ssl.SSLError, ConnectionError):
                    pass
        self.assertFalse(self.writers)

    async def test_closed_integrations_are_purged_before_applying_the_tab_limit(self):
        for _ in range(34):
            socket = await self.connect(str(uuid.uuid4()))
            await self.until(socket, 'daemon.ready')
            # A daemon-side close leaves a closed entry under a different tab ID.
            self.writers[-1].close()
            await self.writers[-1].wait_closed()
            event = await socket.receive(timeout=3)
            self.assertIn(event.type, (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.ERROR))
            await socket.close()
        socket = await self.connect(str(uuid.uuid4()))
        await self.until(socket, 'daemon.ready')
        await socket.close()

    async def test_deep_json_is_rejected_without_losing_the_connection(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_str('[' * 1000 + 'null' + ']' * 1000)
        self.assertEqual((await self.until(socket, 'request.failed'))['error'], 'Invalid browser request.')
        await socket.send_json({'type': 'session.list', 'requestId': 'still-live'})
        await self.until(socket, 'session.listed')
        await socket.close()

    async def test_reload_retains_summary_retry_and_explicit_authorization_without_replay(self):
        socket = await self.connect()
        await self.until(socket, 'daemon.ready')
        await socket.send_json({'type': 'auth.start', 'requestId': 'auth', 'provider': 'openai', 'method': 'browser'})
        await self.wait_request('auth.start')
        await self.emit(self.writers[0], {'type': 'auth.started', 'requestId': 'auth', 'authId': 'flow',
            'url': 'https://example.test/authorize', 'instructions': 'Continue in your browser'})
        await self.until(socket, 'auth.started')
        await socket.send_json({'type': 'mcp.oauth_start', 'requestId': 'oauth', 'name': 'fixture', 'identity': 'reviewed'})
        await self.wait_request('mcp.oauth_start')
        await self.emit(self.writers[0], {'type': 'mcp.oauth_started', 'requestId': 'oauth',
            'url': 'http://127.0.0.1:123/authorize', 'instructions': 'Authorize the fixture'})
        await self.emit(self.writers[0], {'type': 'compaction.progress', 'requestId': 'compact', 'attempt': 2, 'limit': 3})
        await self.emit(self.writers[0], {'type': 'execution.retry', 'retry': {'attempt': 2, 'limit': 10, 'seconds': 30}})
        await self.until(socket, 'execution.retry')
        await socket.close()
        restored = await self.connect()
        live = (await self.until(restored, 'daemon.ready'))['live']
        self.assertEqual(live['summary'], {'kind': 'compaction', 'requestId': 'compact', 'automatic': False, 'attempt': 2, 'limit': 3})
        self.assertEqual(live['retry']['attempt'], 2)
        self.assertGreater(live['retry']['until'], 0)
        self.assertEqual(live['providerAuth']['authId'], 'flow')
        self.assertEqual(live['mcpAuth']['identity'], 'reviewed')
        self.assertEqual(sum(item['type'] == 'auth.start' for item in self.requests), 1)
        self.assertEqual(sum(item['type'] == 'mcp.oauth_start' for item in self.requests), 1)
        for kind in ('auth.cancelled', 'mcp.cancelled', 'compaction.cancelled', 'execution.cancelled'):
            await self.emit(self.writers[0], {'type': kind})
        await self.until(restored, 'execution.cancelled')
        await restored.close()
        cleared = await self.connect()
        live = (await self.until(cleared, 'daemon.ready'))['live']
        for key in ('summary', 'retry', 'providerAuth', 'mcpAuth'):
            self.assertIsNone(live[key])
        await cleared.close()

    async def test_assets_and_origin_checks_do_not_require_a_daemon_connection(self):
        for route in ('/gallery/', '/preview/', '/native/ws', '/assets/../server.py', '/assets/%2e%2e/server.py'):
            async with self.client.get(route) as response:
                self.assertIn(response.status, (403, 404))
        async with self.client.get('/') as response:
            self.assertEqual(response.status, 200)
            self.assertIn("script-src 'self'", response.headers['Content-Security-Policy'])
        async with self.client.get('/', headers={'Host': 'evil.example'}) as response:
            self.assertEqual(response.status, 403)
        self.assertFalse(self.writers)


if __name__ == '__main__':
    unittest.main()
