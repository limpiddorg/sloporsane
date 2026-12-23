"""Black-box native transport harness; no Docker substitute is used in shipping tests."""

import asyncio
import json
import os
from pathlib import Path
import socket
import time

from aiohttp import ClientConnectionError, ClientSession, ClientTimeout

ROOT = Path(__file__).resolve().parents[3]


def native_binary():
    if os.environ.get('SOS_WEB_NATIVE'):
        return Path(os.environ['SOS_WEB_NATIVE']).resolve(strict=True)
    return ROOT / 'build-ai/bin/sos-web-native'


def free_port():
    with socket.socket() as reservation:
        reservation.bind(('127.0.0.1', 0))
        return reservation.getsockname()[1]


class NativeWebServer:
    def __init__(self, directory, socket_path, workspace, *, port=None, binary=None, daemon=None, env=None, unload_grace_ms=None):
        self.directory = Path(directory)
        self.socket_path = str(socket_path)
        self.workspace = str(workspace)
        self.port = port
        self.assets = ROOT / 'build-ai/web-dist'
        self.binary = binary or native_binary()
        self.daemon = daemon
        self.env = env
        self.unload_grace_ms = unload_grace_ms
        self.relay = self.server = None
        self.logs = []

    def _select_web_port(self):
        self.port = self.port or free_port()
        self.public_url = f'http://127.0.0.1:{self.port}'

    async def start(self):
        try:
            await self._start()
        except BaseException:
            await self.cleanup()
            raise

    async def _start(self):
        self.directory.mkdir(parents=True, exist_ok=True)
        credentials = self.directory / 'tls'
        result = await asyncio.create_subprocess_exec(str(self.binary), 'credentials', '--directory', str(credentials),
                                                     env=self.env, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        stdout, stderr = await result.communicate()
        assert result.returncode == 0, (stdout, stderr)
        relay_config = self.directory / 'relay.json'
        relay_config.write_text(json.dumps({'credentials': str(credentials / 'host'), 'socket': self.socket_path,
                                           'daemon': str(self.daemon or ''), 'bind': '127.0.0.1'}))
        relay_log = (self.directory / 'relay.log').open('w')
        self.logs.append(relay_log)
        self.relay = await asyncio.create_subprocess_exec(str(self.binary), 'relay', '--config', str(relay_config),
                                                         cwd=ROOT, env=self.env, stdout=asyncio.subprocess.PIPE, stderr=relay_log)
        line = await asyncio.wait_for(self.relay.stdout.readline(), 10)
        assert line.startswith(b'Relay port: '), (line, (self.directory / 'relay.log').read_text())
        self.relay_port = int(line.split(b': ')[1])
        # The relay also binds a random loopback port. Let it bind before choosing ours.
        self._select_web_port()
        config = self.directory / 'web.json'
        settings = {'credentials': str(credentials / 'client'), 'assets': str(self.assets),
                    'origin': self.public_url, 'workspace': self.workspace, 'relayHost': '127.0.0.1',
                    'relayPort': self.relay_port, 'bind': '127.0.0.1', 'port': self.port}
        if self.unload_grace_ms is not None:
            settings['unloadGraceMs'] = self.unload_grace_ms
        config.write_text(json.dumps(settings))
        web_log = (self.directory / 'web.log').open('w')
        self.logs.append(web_log)
        self.server = await asyncio.create_subprocess_exec(str(self.binary), 'serve', '--config', str(config),
                                                          cwd=ROOT, env=self.env, stdout=web_log, stderr=web_log)
        await self.wait_until_serving(self.directory / 'web.log', statuses=(200, 503))

    async def wait_until_serving(self, log_path, *, statuses=(200,)):
        async with ClientSession(timeout=ClientTimeout(total=2)) as client:
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                assert self.server.returncode is None, log_path.read_text()
                try:
                    async with client.get(self.public_url) as response:
                        if response.status in statuses:
                            return
                except (OSError, ClientConnectionError, TimeoutError):
                    pass
                await asyncio.sleep(.05)
        raise AssertionError('Web server did not start: ' + log_path.read_text())

    async def cleanup(self):
        for process in (self.server, self.relay):
            if process and process.returncode is None:
                process.terminate()
                try:
                    await asyncio.wait_for(process.wait(), 20)
                except TimeoutError:
                    process.kill()
                    await process.wait()
        for log in self.logs:
            log.close()


class DockerWebServer(NativeWebServer):
    """Use the real image and production launcher instead of native serve mode."""

    def __init__(self, *args, image, **kwargs):
        super().__init__(*args, **kwargs)
        self.image = image

    async def _start(self):
        self.directory.mkdir(parents=True, exist_ok=True)
        log_path = self.directory / 'launcher.log'
        log = log_path.open('w')
        self.logs.append(log)
        self._select_web_port()
        command = [str(self.binary), 'launch', '--image', self.image, '--port', str(self.port),
                   '--socket', self.socket_path, '--workspace', self.workspace]
        if self.daemon:
            command.extend(['--daemon', str(self.daemon)])
        env = self.env or dict(os.environ, XDG_STATE_HOME=str(self.directory / 'state'))
        self.server = await asyncio.create_subprocess_exec(*command, cwd=ROOT, env=env, stdout=log, stderr=log)
        await self.wait_until_serving(log_path)
