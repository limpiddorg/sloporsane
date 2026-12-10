"""Real Docker image smoke through the native host relay and a controlled Unix daemon."""

import argparse
import asyncio
import json
import os
from pathlib import Path
import signal
import shutil
import tempfile
import time
import uuid

from aiohttp import ClientConnectionError, ClientSession, ClientTimeout
from native_transport import ROOT, free_port, native_binary


async def stop_during_creation(image, work, log):
    # Delay only the CLI entry into real Docker create; no engine response is mocked.
    gate = work / 'create-gate'
    marker = work / 'creating'
    wrapper = work / 'docker-path'
    wrapper.mkdir()
    docker = shutil.which('docker')
    assert docker
    executable = wrapper / 'docker'
    executable.write_text('''#!/bin/bash
if [[ "$1" == create ]]; then
  touch "$CREATE_MARKER"
  for ((i=0; i<200; i++)); do
    [[ -e "$CREATE_GATE" ]] && break
    sleep .05
  done
fi
[[ "$1" != start ]] || touch "$START_MARKER"
exec "$REAL_DOCKER" "$@"
''')
    executable.chmod(0o700)
    state = work / 'creating-state'
    env = dict(os.environ, PATH=str(wrapper) + os.pathsep + os.environ['PATH'], REAL_DOCKER=docker,
        CREATE_MARKER=str(marker), CREATE_GATE=str(gate), START_MARKER=str(work / 'started'), XDG_STATE_HOME=str(state))
    process = await asyncio.create_subprocess_exec(str(native_binary()), 'launch', '--image', image,
        '--workspace', str(work), '--port', str(free_port()), env=env, stdout=log, stderr=log)
    try:
        async with asyncio.timeout(15):
            while not marker.exists():
                assert process.returncode is None
                await asyncio.sleep(.02)
        launch = next((state / 'sos/web').glob('launch-*'))
        name = json.loads((launch / 'owner.json').read_text())['container']
        process.send_signal(signal.SIGTERM)
        await asyncio.sleep(.2)
        assert process.returncode is None and launch.exists(), 'Stop cannot forget an in-flight create'
        gate.touch()
        assert await asyncio.wait_for(process.wait(), 20) == 0
        assert not (work / 'started').exists(), 'A stop during create must never start the container'
        remaining = await asyncio.create_subprocess_exec(docker, 'container', 'ls', '--all', '--filter',
            'name=^/' + name + '$', '--format', '{{.ID}}', stdout=asyncio.subprocess.PIPE)
        stdout, _ = await remaining.communicate()
        assert remaining.returncode == 0 and not stdout.strip()
        assert not launch.exists()
        print('Real Docker creation-stop regression passed: registered before create, never started, engine absence confirmed.')
    finally:
        gate.touch()
        if process.returncode is None:
            process.terminate()
            await asyncio.wait_for(process.wait(), 20)


async def smoke(image):
    artifacts = ROOT / 'build-ai' / os.environ.get('SOS_WEB_TEST_ARTIFACTS', 'web-container-smoke')
    assert artifacts.resolve().is_relative_to(ROOT / 'build-ai')
    artifacts.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='container-', dir=ROOT / 'build-ai') as temporary:
        work = Path(temporary)
        requests = asyncio.Queue()
        writers = []
        tasks = set()

        async def accept(reader, writer):
            tasks.add(asyncio.current_task())
            writers.append(writer)
            try:
                writer.write(b'{"type":"daemon.ready","protocolVersion":7,"info":{}}\n')
                await writer.drain()
                while line := await reader.readline():
                    message = json.loads(line)
                    await requests.put(message)
                    kind = message['type']
                    if kind == 'integration.close':
                        break
                    if kind == 'integration.configure':
                        reply = {'type': 'integration.configured', 'info': {}}
                    elif kind == 'session.list':
                        reply = {'type': 'session.listed', 'sessions': []}
                    else:
                        continue
                    reply['requestId'] = message.get('requestId')
                    writer.write((json.dumps(reply) + '\n').encode())
                    await writer.drain()
            finally:
                writer.close()
                await writer.wait_closed()
                tasks.discard(asyncio.current_task())

        sock = work / 's.sock'
        daemon = await asyncio.start_unix_server(accept, path=sock)
        port = free_port()
        origin = f'http://127.0.0.1:{port}'
        log_path = artifacts / 'launcher.log'
        log = log_path.open('w')
        process = await asyncio.create_subprocess_exec(str(native_binary()), 'launch', '--image', image,
                    '--workspace', str(work), '--socket', str(sock), '--port', str(port),
                     env=dict(os.environ, XDG_STATE_HOME=str(work / 'state')), stdout=log, stderr=log)
        container_name = None
        try:
            async with ClientSession(timeout=ClientTimeout(total=20)) as client:
                deadline = time.monotonic() + 60
                while time.monotonic() < deadline:
                    assert process.returncode is None, log_path.read_text()
                    try:
                        async with client.get(origin, timeout=ClientTimeout(total=2)) as response:
                            if response.status == 200:
                                assert 'Content-Security-Policy' in response.headers
                                launch_id = response.headers['X-SOS-Web-Launch']
                                assert launch_id.startswith('sos-web-launch-')
                                break
                    except (OSError, ClientConnectionError, TimeoutError):
                        pass
                    await asyncio.sleep(.1)
                else:
                    raise AssertionError('Docker web startup timed out: ' + log_path.read_text())
                async with asyncio.timeout(5):
                    while f'SOS Web is ready at {origin}/' not in log_path.read_text():
                        assert process.returncode is None, log_path.read_text()
                        await asyncio.sleep(.05)
                assert not writers, 'Serving assets must not create a daemon integration'
                async with client.post(origin + '/host/update', json={'type': 'update.status'}, headers={'Origin': origin}) as response:
                    assert response.status == 200
                    assert (await response.json())['enabled'] is False, 'Development launch must not offer updates'
                async with client.post(origin + '/host/update', json={'type': 'update.start', 'offerId': 'foreign'}) as response:
                    assert response.status == 403
                assert not writers, 'Host update control must not create a daemon integration'
                for path in ('/gallery/', '/preview/', '/native/ws'):
                    async with client.get(origin + path) as response:
                        assert response.status == 404
                identity = str(uuid.uuid4())
                for _ in range(2):
                    async with client.ws_connect(origin + '/sos?client=' + identity, headers={'Origin': origin}) as socket:
                        ready = await socket.receive_json(timeout=20)
                        assert ready['type'] == 'daemon.ready' and ready['protocolVersion'] == 7
                        await socket.send_json({'type': 'session.list', 'requestId': 'list'})
                        assert (await socket.receive_json(timeout=5))['type'] == 'session.listed'
                assert len(writers) == 1, 'Refresh must retain the Unix integration'
                writers[0].write(b'{"type":"integration.ping","pingId":"detached"}\n')
                await writers[0].drain()
                async with asyncio.timeout(5):
                    while True:
                        request = await requests.get()
                        if request['type'] == 'integration.pong':
                            assert request['pingId'] == 'detached'
                            break
                async with client.ws_connect(origin + '/sos?client=' + identity, headers={'Origin': origin}) as socket:
                    await socket.receive_json(timeout=5)
                    # A brief reader pause must not close a healthy Docker socket
                    # simply because more than eight frames accumulate.
                    for index in range(192):
                        writers[0].write((json.dumps({'type': 'provider.message_arrived', 'index': index,
                                                     'padding': 'x' * 65536}) + '\n').encode())
                        await writers[0].drain()
                    for index in range(192):
                        assert (await socket.receive_json(timeout=10))['index'] == index
                    await socket.send_json({'type': 'integration.close'})
                    await socket.receive(timeout=5)
                print('Docker image smoke passed: real container, static assets, mutual TLS, Unix protocol, reload, live burst and detached heartbeats.')
                launch = next((work / 'state/sos/web').glob('launch-*'))
                container_name = 'sos-web-' + launch.name
                assert container_name == launch_id
                # Kill only the attached CLI after HTTP readiness, not the launcher or container.
                children = await asyncio.create_subprocess_exec('pgrep', '-P', str(process.pid), stdout=asyncio.subprocess.PIPE)
                stdout, _ = await children.communicate()
                assert children.returncode == 0 and len(stdout.split()) == 1, stdout
                os.kill(int(stdout.strip()), signal.SIGKILL)
                assert await asyncio.wait_for(process.wait(), 20) != 0
                remaining = await asyncio.create_subprocess_exec('docker', 'container', 'ls', '--all', '--filter',
                    'name=^/' + container_name + '$', '--format', '{{.ID}}', stdout=asyncio.subprocess.PIPE)
                stdout, _ = await remaining.communicate()
                assert remaining.returncode == 0 and not stdout.strip(), 'Docker client exit left its container behind'
                assert not launch.exists(), 'Confirmed shutdown should remove launch credentials and registration'
                shutdown = await asyncio.create_subprocess_exec(str(native_binary()), 'shutdown-web',
                    env=dict(os.environ, XDG_STATE_HOME=str(work / 'state')), stdout=log, stderr=log)
                assert await asyncio.wait_for(shutdown.wait(), 10) == 0
                print('Docker lifecycle regression passed: killed CLI, stopped container, clean registration and coordinated shutdown.')
                await stop_during_creation(image, work, log)
        finally:
            if process.returncode is None:
                process.terminate()
                await asyncio.wait_for(process.wait(), 20)
            if container_name:
                cleanup = await asyncio.create_subprocess_exec('docker', 'stop', '--time', '3', container_name, stdout=log, stderr=log)
                await asyncio.wait_for(cleanup.wait(), 15)
            daemon.close()
            await daemon.wait_closed()
            for writer in writers:
                writer.close()
            await asyncio.gather(*tasks, return_exceptions=True)
            log.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--image', required=True)
    asyncio.run(smoke(parser.parse_args().image))
