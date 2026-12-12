import asyncio
import json
import logging
import ssl
import time
from urllib.parse import urlencode, urlsplit, urlunsplit

from fastapi import WebSocketDisconnect
from kubernetes.client.exceptions import ApiException
from starlette.concurrency import run_in_threadpool
from websockets.asyncio.client import connect
from websockets.exceptions import WebSocketException

from workloads import WorkerError


LOGGER = logging.getLogger(__name__)
EXEC_PROTOCOL = 'v4.channel.k8s.io'
SHELL = ('/bin/bash', '-c', 'cd /data/workspace && '
         'export TERM=xterm-256color PATH="$HOME/.local/bin:$PATH" && exec /bin/bash -i')


class InvalidInput(Exception):
    pass


async def forward_input(socket, stream):
    while True:
        event = await socket.receive()
        if event['type'] == 'websocket.disconnect':
            raise WebSocketDisconnect(event['code'])
        data = event.get('bytes')
        if data is not None:
            if len(data) > 65536:
                raise InvalidInput
            if data:
                await stream.send(b'\x00' + data)
            continue
        try:
            text = event.get('text') or ''
            if len(text) > 65536:
                raise InvalidInput
            size = json.loads(text)
            cols, rows = size['cols'], size['rows']
            if any(type(value) is not int or not 1 <= value <= 1000 for value in (cols, rows)):
                raise ValueError
        except (ValueError, KeyError, TypeError, RecursionError):
            raise InvalidInput from None
        await stream.send(b'\x04' + json.dumps({'Width': cols, 'Height': rows}).encode())


async def forward_output(stream, socket):
    async for frame in stream:
        if not isinstance(frame, bytes):
            raise ValueError('Expected a binary Kubernetes exec frame')
        if frame[:1] in (b'\x01', b'\x02'):
            await socket.send_bytes(frame[1:])


async def relay(socket, stream):
    incoming = asyncio.create_task(forward_input(socket, stream))
    outgoing = asyncio.create_task(forward_output(stream, socket))
    tasks = (incoming, outgoing)
    try:
        await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        for task in tasks:
            if task.done():
                task.result()
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


class TerminalSessions:
    def __init__(self):
        self.slots = asyncio.Semaphore(8)

    async def open(self, socket, worker, expires_at):
        await socket.accept()
        if self.slots.locked():
            await socket.close(1013, 'The terminal is busy. Try again shortly.')
            return
        async with self.slots:
            code, reason = 1000, 'Terminal closed.'
            try:
                async with asyncio.timeout(max(0, expires_at - time.time())):
                    pod = await run_in_threadpool(worker.terminal_pod)
                    configuration = worker.manager.core.api_client.configuration
                    api = urlsplit(configuration.host)
                    path = f'/api/v1/namespaces/{worker.namespace}/pods/{pod}/exec'
                    params = urlencode({'container': 'daemon', 'command': SHELL,
                                        'stdin': 'true', 'stdout': 'true', 'tty': 'true'}, doseq=True)
                    url = urlunsplit(('wss', api.netloc, path, params, ''))
                    tls = ssl.create_default_context(cafile=configuration.ssl_ca_cert)
                    token = configuration.get_api_key_with_prefix('authorization')
                    async with connect(url, ssl=tls, proxy=None, subprotocols=[EXEC_PROTOCOL],
                                       additional_headers={'Authorization': token}, open_timeout=10,
                                       close_timeout=2, max_size=65536, max_queue=8) as stream:
                        if stream.subprotocol != EXEC_PROTOCOL:
                            raise ValueError('Kubernetes did not negotiate the terminal protocol')
                        await socket.send_text('ready')
                        await relay(socket, stream)
            except WebSocketDisconnect:
                return
            except WorkerError as error:
                code, reason = 1013, error.reason
            except InvalidInput:
                code, reason = 1008, 'Invalid terminal input.'
            except TimeoutError:
                if time.time() >= expires_at:
                    code, reason = 1008, 'Your session expired. Sign in again to continue.'
                else:
                    code, reason = 1011, 'Could not reach the daemon terminal.'
            except (ApiException, OSError, WebSocketException, ValueError) as error:
                LOGGER.warning('Terminal stream failed (%s)', type(error).__name__)
                code, reason = 1011, 'Could not reach the daemon terminal.'
            try:
                await socket.close(code, reason)
            except (WebSocketDisconnect, OSError):
                pass
