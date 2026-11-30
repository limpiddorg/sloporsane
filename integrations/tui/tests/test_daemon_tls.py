import asyncio
import hashlib
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

from sos_tui.client import DaemonClient


BUILD = Path.cwd() / "build-ai"


@unittest.skipUnless((BUILD / "bin/sosd").exists() and shutil.which("openssl"), "Build sosd and provide openssl")
class DaemonTlsTest(unittest.IsolatedAsyncioTestCase):
    async def test_tls_proxy_forwards_bearer_and_requires_trust(self):
        with tempfile.TemporaryDirectory(dir=BUILD) as directory:
            root = Path(directory)
            token = "b" * 64
            store = root / "sos" / "daemon-token-digests"
            store.parent.mkdir()
            store.touch(mode=0o600)
            store.write_text(hashlib.sha256(token.encode()).hexdigest() + "\n")
            cert, key = root / "cert.pem", root / "key.pem"
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                            "-keyout", str(key), "-out", str(cert), "-subj", "/CN=localhost",
                            "-addext", "subjectAltName=DNS:localhost"], check=True, capture_output=True, timeout=10)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(cert, key)
            with socket.socket() as reservation:
                reservation.bind(("127.0.0.1", 0))
                daemon_port = reservation.getsockname()[1]
            workspace = root / "project"
            workspace.mkdir()
            daemon = await asyncio.create_subprocess_exec(str(BUILD / "bin/sosd"), "--remote-port", str(daemon_port),
                                                          "--workspace", workspace.name,
                                                          "sosd.sock", "sessions", cwd=root,
                                                          env=dict(os.environ, XDG_DATA_HOME=directory, XDG_CONFIG_HOME=directory),
                                                          stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
            try:
                async with asyncio.timeout(5):
                    while True:
                        line = await daemon.stdout.readline()
                        self.assertTrue(line, "Daemon failed to start")
                        if b"WebSocket listener" in line:
                            break

                async def proxy(reader, writer):
                    upstream, target = await asyncio.open_connection("127.0.0.1", daemon_port)

                    async def forward(source, destination):
                        while chunk := await source.read(65536):
                            destination.write(chunk)
                            await destination.drain()

                    pipes = [asyncio.create_task(forward(reader, target)), asyncio.create_task(forward(upstream, writer))]
                    try:
                        await asyncio.wait(pipes, return_when=asyncio.FIRST_COMPLETED)
                    finally:
                        for task in pipes:
                            task.cancel()
                        await asyncio.gather(*pipes, return_exceptions=True)
                        target.close()
                        writer.close()

                async with await asyncio.start_server(proxy, "127.0.0.1", 0, ssl=context) as server:
                    endpoint = f"wss://localhost:{server.sockets[0].getsockname()[1]}/sos"
                    client = DaemonClient("unused", endpoint=endpoint, token=token)
                    with patch("sos_tui.client.connect_or_start", new=AsyncMock()) as local:
                        with self.assertRaisesRegex(ConnectionError, "TLS certificate could not be verified"):
                            await client.connect()
                        with patch.dict(os.environ, SSL_CERT_FILE=str(cert)):
                            await client.connect()
                            try:
                                self.assertEqual(client.info["workspace"], str(workspace.resolve()))
                                await client.send({"type": "session.list", "requestId": "tls"})
                                reply = await asyncio.wait_for(client.receive(), timeout=5)
                                self.assertEqual((reply["type"], reply["requestId"]), ("session.listed", "tls"))
                            finally:
                                await client.close()
                            with self.assertRaisesRegex(ConnectionError, "rejected the bearer token"):
                                await DaemonClient("unused", endpoint=endpoint, token="a" * 64).connect()
                        local.assert_not_awaited()
            finally:
                if daemon.returncode is None:
                    daemon.terminate()
                await asyncio.wait_for(daemon.wait(), timeout=5)
