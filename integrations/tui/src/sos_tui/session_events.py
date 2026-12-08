"""Local, read-only status stream for one running TUI."""

import asyncio
import json
import os
import stat
from pathlib import Path
from secrets import token_hex
from typing import Literal, TypedDict


class SessionStatus(TypedDict):
    sessionId: str
    discussionId: str
    busy: bool
    permissionPending: bool
    question: Literal["choice", "bash_prompt"] | None
    validationStep: int | None


def events_directory() -> Path:
    runtime = Path(os.environ.get("XDG_RUNTIME_DIR", ""))
    return runtime / "sos" if runtime.is_absolute() else Path("/tmp") / f"sos-{os.geteuid()}"


class _Subscriber(asyncio.Protocol):
    def __init__(self, stream: "SessionEvents") -> None:
        self.stream = stream

    def connection_made(self, transport: asyncio.Transport) -> None:
        self.transport = transport
        if not self.stream.running or len(self.stream.subscribers) >= 32:
            transport.abort()
            return
        self.stream.subscribers.add(self)
        self.send(self.stream.frame)

    def data_received(self, data: bytes) -> None:
        # Connecting subscribes; the endpoint does not accept commands at all.
        self.transport.abort()

    def connection_lost(self, exc: Exception | None) -> None:
        self.stream.subscribers.discard(self)

    def send(self, frame: bytes) -> None:
        if self.transport.get_write_buffer_size() + len(frame) > 64 * 1024:
            self.transport.abort()
        elif not self.transport.is_closing():
            self.transport.write(frame)


class SessionEvents:
    def __init__(self) -> None:
        self.path: Path | None = None
        self.server: asyncio.Server | None = None
        self.subscribers: set[_Subscriber] = set()
        self.session: SessionStatus | None = None
        self.frame = self.serialize(None)

    @staticmethod
    def serialize(session: SessionStatus | None) -> bytes:
        return (json.dumps({"type": "session.status", "version": 1, "session": session}, separators=(",", ":")) + "\n").encode()

    @property
    def running(self) -> bool:
        return self.server is not None

    async def start(self) -> None:
        directory = events_directory()
        directory.mkdir(mode=0o700, exist_ok=True)
        info = directory.lstat()
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
            raise PermissionError("TUI event sockets require a private, user-owned directory")
        path = directory / f"tui-{os.getpid()}-{token_hex(4)}.sock"
        self.server = await asyncio.get_running_loop().create_unix_server(
            lambda: _Subscriber(self), path, start_serving=False,
        )
        self.path = path
        try:
            path.chmod(0o600)
            await self.server.start_serving()
        except BaseException:
            await self.close()
            raise

    def publish(self, session: SessionStatus | None) -> None:
        if session == self.session:
            return
        self.session = session
        self.frame = self.serialize(session)
        for subscriber in tuple(self.subscribers):
            subscriber.send(self.frame)

    async def close(self) -> None:
        server, self.server = self.server, None
        if server is None:
            return
        server.close()
        for subscriber in tuple(self.subscribers):
            subscriber.transport.abort()
        path, self.path = self.path, None
        try:
            if path is not None:
                path.unlink(missing_ok=True)
        finally:
            await server.wait_closed()
