import asyncio
import json
import logging

import asyncssh
from fastapi import WebSocketDisconnect
from kubernetes.client.exceptions import ApiException
from starlette.concurrency import run_in_threadpool

from workloads import WorkerError


LOGGER = logging.getLogger(__name__)
SHELL = 'cd /data/workspace || cd "$HOME"; export PATH="$HOME/.local/bin:$PATH"; exec /bin/bash -i'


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
                stream.stdin.write(data)
                await stream.stdin.drain()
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
        stream.change_terminal_size(cols, rows)


async def forward_output(stream, socket):
    while data := await stream.stdout.read(65536):
        await socket.send_bytes(data)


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
    def __init__(self, sessions):
        self.sessions = sessions
        self.slots = asyncio.Semaphore(8)

    async def open(self, socket, worker, sid):
        await socket.accept()
        if self.slots.locked():
            await socket.close(1013, 'The terminal is busy. Try again shortly.')
            return
        async with self.slots:
            code, reason = 1000, 'Terminal closed.'
            try:
                async with self.sessions.watch(sid):
                    key, hosts = await run_in_threadpool(worker.terminal_keys)
                    async with asyncssh.connect(worker.vm.guest, username='sos', config=None, agent_path=None,
                                                client_keys=[asyncssh.import_private_key(key)], known_hosts=hosts,
                                                host_key_alias='sos-guest', connect_timeout=10) as ssh:
                        async with ssh.create_process(SHELL, term_type='xterm-256color', encoding=None,
                                                      stderr=asyncssh.STDOUT) as stream:
                            await socket.send_text('ready')
                            await relay(socket, stream)
            except WebSocketDisconnect:
                return
            except WorkerError as error:
                code, reason = 1013, error.reason
            except InvalidInput:
                code, reason = 1008, 'Invalid terminal input.'
            except TimeoutError:
                if not self.sessions.valid(sid):
                    code, reason = 1008, 'Your session expired. Sign in again to continue.'
                else:
                    code, reason = 1011, 'Could not reach the VM terminal.'
            except (ApiException, OSError, asyncssh.Error, ValueError) as error:
                LOGGER.warning('Terminal stream failed (%s)', type(error).__name__)
                code, reason = 1011, 'Could not reach the VM terminal.'
            try:
                await socket.close(code, reason)
            except (WebSocketDisconnect, OSError):
                pass
