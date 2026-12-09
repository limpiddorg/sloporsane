"""Minimal asynchronous JSONL client for the local daemon."""

import asyncio
import json
import ssl
from typing import Any

from websockets.asyncio.client import ClientConnection, connect
from websockets.exceptions import InvalidStatus, WebSocketException

from .daemon_startup import DaemonUnavailable, connect_or_start
from .daemon_targets import remote_url


MAX_MESSAGE = 16 * 1024 * 1024


class DirectWebSocket(connect):
    def process_redirect(self, exc):
        # Never send an Authorization header to a redirected endpoint.
        return exc


class RemoteDaemonConfigurationError(ConnectionError):
    """The remote connection needs a configuration change, not another retry."""


class DaemonClient:
    def __init__(self, socket_path: str, *, endpoint: str = "", token: str = "") -> None:
        self.socket_path = socket_path
        self.endpoint = remote_url(endpoint) if endpoint else ""
        self._token = token
        self.websocket: ClientConnection | None = None
        self.reader: asyncio.StreamReader | None = None
        self.writer: asyncio.StreamWriter | None = None
        self.info: dict[str, Any] = {}
        self.handshake_complete = False

    async def connect(self) -> None:
        try:
            if self.endpoint:
                try:
                    self.websocket = await DirectWebSocket(
                        self.endpoint, ssl=ssl.create_default_context(), proxy=None,
                        additional_headers={"Authorization": f"Bearer {self._token}"},
                        open_timeout=5, close_timeout=1, max_size=MAX_MESSAGE, compression=None,
                    )
                except ssl.SSLCertVerificationError:
                    raise RemoteDaemonConfigurationError(
                        "Daemon TLS certificate could not be verified. Check the hostname and certificate trust."
                    ) from None
                except InvalidStatus as error:
                    status = error.response.status_code
                    if status in (401, 403):
                        raise RemoteDaemonConfigurationError("Daemon rejected the bearer token. Check the token and try again.") from None
                    failure = ConnectionError if status in (408, 429) or 500 <= status < 600 else RemoteDaemonConfigurationError
                    raise failure(f"Daemon refused the WebSocket upgrade (HTTP {status}). Check the URL and proxy.") from None
                except ssl.SSLError:
                    raise RemoteDaemonConfigurationError("Could not establish TLS with the daemon. Check the URL and TLS configuration.") from None
                except (OSError, WebSocketException, ValueError):
                    raise ConnectionError("Could not connect to the remote daemon. Check the URL and that the service is running.") from None
                await self.handshake()
            else:
                await connect_or_start(self.connect_existing, self.socket_path)
        except BaseException:
            await self.close()
            raise

    async def connect_existing(self) -> None:
        try:
            self.reader, self.writer = await asyncio.wait_for(
                asyncio.open_unix_connection(self.socket_path, limit=16 * 1024 * 1024),
                timeout=5,
            )
            await self.handshake()
        except BaseException:
            await self.close()
            raise

    async def handshake(self) -> None:
        ready = await asyncio.wait_for(self.receive(), timeout=5)
        if ready.get("type") == "daemon.unavailable":
            raise DaemonUnavailable(str(ready.get("error") or "The daemon refused this integration."))
        if ready.get("type") != "daemon.ready" or ready.get("protocolVersion") != 7:
            raise ValueError("Unsupported daemon handshake: expected protocol 7. Update the TUI and daemon together.")
        self.info = ready.get("info", {})
        self.handshake_complete = True

    async def receive(self) -> dict[str, Any]:
        reader = self.reader
        if reader is None and self.websocket is None:
            raise ConnectionError("Not connected to the daemon")
        while True:
            if self.websocket is not None:
                try:
                    line = await self.websocket.recv()
                except WebSocketException:
                    raise ConnectionError("Remote daemon disconnected") from None
                if not isinstance(line, str):
                    raise ValueError("Invalid daemon message: expected WebSocket text")
            else:
                line = await reader.readline()
                if not line:
                    raise ConnectionError("Daemon disconnected")
                if not line.endswith(b"\n"):
                    raise ConnectionError("Daemon disconnected during a message")
            message = json.loads(line)
            if not isinstance(message, dict) or not isinstance(message.get("type"), str):
                raise ValueError("Invalid daemon message")
            if message["type"] == "integration.ping":
                ping_id = message.get("pingId")
                if not isinstance(ping_id, str):
                    raise ValueError("Invalid daemon ping")
                await self.send({"type": "integration.pong", "pingId": ping_id})
                continue
            return message

    async def send(self, message: dict[str, Any]) -> None:
        if self.websocket is not None:
            text = json.dumps(message, ensure_ascii=False)
            if len(text.encode("utf-8")) > MAX_MESSAGE:
                raise ValueError("Message exceeds the daemon's 16 MiB limit")
            try:
                await self.websocket.send(text)
            except WebSocketException:
                raise ConnectionError("Remote daemon disconnected") from None
            return
        if self.writer is None or self.writer.is_closing():
            raise ConnectionError("Not connected to the daemon")
        data = (json.dumps(message, ensure_ascii=False) + "\n").encode("utf-8")
        if len(data) > 16 * 1024 * 1024:
            raise ValueError("Message exceeds the daemon's 16 MiB limit")
        self.writer.write(data)
        await self.writer.drain()

    async def close(self) -> None:
        websocket, self.websocket = self.websocket, None
        writer, self.writer = self.writer, None
        self.reader = None
        notify, self.handshake_complete = self.handshake_complete, False
        if websocket is not None:
            try:
                if notify:
                    await asyncio.wait_for(websocket.send('{"type":"integration.close"}'), timeout=1)
            except (WebSocketException, OSError, TimeoutError):
                pass
            finally:
                await websocket.close()
        if writer is not None:
            try:
                if notify and not writer.is_closing():
                    writer.write(b'{"type":"integration.close"}\n')
                    await asyncio.wait_for(writer.drain(), timeout=1)
            except (OSError, TimeoutError):
                pass
            finally:
                writer.close()
                try:
                    await writer.wait_closed()
                except OSError:
                    pass
