"""Exercise the packaged daemon's Unix and loopback WebSocket entry points."""

from contextlib import ExitStack, contextmanager
import base64
import hashlib
import json
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import time


DAEMON = sys.argv[1]
TOKEN = "a" * 64


@contextmanager
def daemon(arguments, env):
    with tempfile.TemporaryFile(dir=".") as log:
        process = subprocess.Popen([DAEMON, *map(str, arguments)], env=env, stdout=log, stderr=log)
        try:
            yield process
        except BaseException:
            log.seek(0)
            print(log.read().decode(errors="replace"), file=sys.stderr)
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def wait_for_socket(path, process):
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        assert process.poll() is None, "daemon exited during startup"
        if path.exists():
            return
        time.sleep(0.02)
    raise AssertionError(f"Unix socket was not created: {path}")


def upgrade(port, client, stream, token):
    auth = f"Authorization: Bearer {token}\r\n" if token else ""
    key = base64.b64encode(os.urandom(16)).decode()
    client.sendall((f"GET /sos HTTP/1.1\r\nHost: localhost:{port}\r\n"
                    "Connection: Upgrade\r\nUpgrade: websocket\r\n"
                    f"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n{auth}\r\n").encode())
    status = int(stream.readline().split()[1])
    while stream.readline() not in (b"\r\n", b""):
        pass
    return status


def receive_frame(stream):
    # Beast fragments large replies, including desktop frames.
    parts = []
    while True:
        first, length = stream.read(2)
        assert not length & 128, "server sent a masked frame"
        if not parts:
            opcode = first & 15
        else:
            assert first & 15 == 0, "expected continuation"
        if length == 126:
            length = struct.unpack("!H", stream.read(2))[0]
        elif length == 127:
            length = struct.unpack("!Q", stream.read(8))[0]
        parts.append(stream.read(length))
        if first & 128:
            return opcode, b''.join(parts)


def send_message(client, message):
    data = json.dumps(message).encode()
    mask = os.urandom(4)
    header = bytes((0x81, 0x80 | len(data))) if len(data) < 126 else struct.pack('!BBH', 0x81, 0xfe, len(data))
    client.sendall(header + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))


def receive_message(stream):
    opcode, data = receive_frame(stream)
    assert opcode == 1, (opcode, data)
    return json.loads(data)


def check_ready(message):
    assert message["type"] == "daemon.ready" and message["protocolVersion"] == 7, message


def main():
    with tempfile.TemporaryDirectory(dir=".") as directory, ExitStack() as stack:
        root = Path(directory).absolute().relative_to(Path.cwd())
        data_home = root / "data"
        env = dict(os.environ, XDG_DATA_HOME=str(data_home.resolve()), XDG_CONFIG_HOME=str((root / "config").resolve()))
        store = data_home / "sos" / "daemon-token-digests"
        store.parent.mkdir(parents=True)
        store.touch(mode=0o600)
        expiring_token = "c" * 64
        expired_token = "d" * 64
        now = int(time.time())
        store.write_text(
            hashlib.sha256(TOKEN.encode()).hexdigest() + "\n"
            + f"{hashlib.sha256(expiring_token.encode()).hexdigest()} {now + 600}\n"
            + f"{hashlib.sha256(expired_token.encode()).hexdigest()} {now - 1}\n"
        )
        seed = root / "seed.json"
        session_id = "1" * 32
        seed.write_text(json.dumps({"id": session_id, "title": "Shared", "workspace": str(root.resolve()), "messages": []}))
        sessions = root / "sessions"
        session_dir = sessions / session_id
        session_dir.mkdir(parents=True)
        subprocess.run([sys.argv[2], str(session_dir), str(seed)], env=env, check=True, timeout=5)

        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
        service_path = root / "service.sock"
        service = stack.enter_context(daemon(["--remote-port", port, service_path, sessions], env))
        wait_for_socket(service_path, service)

        local_path = root / "idle.sock"
        idle = stack.enter_context(daemon([local_path, root / "idle-sessions"], env))
        wait_for_socket(local_path, idle)
        local_path = root / "local.sock"
        with daemon([local_path, root / "local-sessions"], env) as local:
            wait_for_socket(local_path, local)
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(3)
                client.connect(str(local_path))
                with client.makefile("rb") as stream:
                    check_ready(json.loads(stream.readline()))
            assert local.wait(timeout=3) == 0 and not local_path.exists()

        assert idle.wait(timeout=33) == 0, "local daemon did not exit at its startup idle deadline"
        assert service.poll() is None, "service exited without an integration"
        assert service_path.stat().st_mode & 0o777 == 0o600

        request = {"type": "session.list", "requestId": "inventory"}
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(3)
            client.connect(str(service_path))
            with client.makefile("rb") as stream:
                check_ready(json.loads(stream.readline()))
                client.sendall(json.dumps(request).encode() + b"\n")
                inventory = json.loads(stream.readline())
                assert inventory["type"] == "session.listed" and [s["id"] for s in inventory["sessions"]] == [session_id], inventory

        def connect():
            return socket.create_connection(("127.0.0.1", port), timeout=3)

        for invalid in (None, "b" * 64, expired_token):
            with connect() as client, client.makefile("rb") as stream:
                assert upgrade(port, client, stream, invalid) == 401
                assert stream.read() == b"", "application data leaked after rejection"

        def attach(client, stream):
            send_message(client, {"type": "session.attach", "sessionId": session_id, "requestId": "resume"})
            while True:
                reply = receive_message(stream)
                assert reply["type"] != "request.failed", reply
                if reply["type"] == "session.attached":
                    assert reply["requestId"] == "resume", reply
                    return

        with connect() as client, client.makefile("rb") as stream:
            assert upgrade(port, client, stream, expiring_token) == 101
            check_ready(receive_message(stream))

        with connect() as client, client.makefile("rb") as stream:
            assert upgrade(port, client, stream, TOKEN) == 101
            ready = receive_message(stream)
            check_ready(ready)
            assert Path(ready["info"]["workspace"]) == Path.cwd().resolve(), ready
            send_message(client, request)
            assert receive_message(stream)["sessions"] == inventory["sessions"]
            attach(client, stream)
            send_message(client, {"type": "integration.close"})
            assert stream.read() == b""

        with connect() as client, client.makefile("rb") as stream:
            assert upgrade(port, client, stream, TOKEN) == 101, "service did not accept clients after the last close"
            check_ready(receive_message(stream))
            attach(client, stream)
            # The oversized frame can be rejected from its header, without allocating its payload.
            client.sendall(struct.pack("!BBQ4s", 0x81, 0xff, 16 * 1024 * 1024 + 1, os.urandom(4)))
            opcode, payload = receive_frame(stream)
            assert opcode == 8 and struct.unpack("!H", payload[:2])[0] == 1009, (opcode, payload)

        replacement = store.with_suffix(".new")
        replacement.touch(mode=0o600)
        replacement.replace(store)
        with connect() as client, client.makefile("rb") as stream:
            assert upgrade(port, client, stream, TOKEN) == 401
            assert stream.read() == b""

        service.terminate()
        assert service.wait(timeout=3) == 0 and not service_path.exists()


if __name__ == "__main__":
    main()
