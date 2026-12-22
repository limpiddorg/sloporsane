"""One TLS proxy and one real worker for the hosted Mac test. EOF stops both."""

import asyncio
import hashlib
from pathlib import Path
import socket
import ssl
import subprocess
import sys


async def main():
    root = Path.cwd()
    workspace = root / 'Server workspace'
    workspace.mkdir()
    digests = root / '.local/share/sos/daemon-token-digests'
    digests.parent.mkdir(parents=True)
    digests.touch(mode=0o600)
    digests.write_text(hashlib.sha256(b'a' * 64).hexdigest() + '\n')
    (root / 'tls.cnf').write_text('''[req]
prompt = no
distinguished_name = dn
x509_extensions = extensions
[dn]
CN = localhost
[extensions]
subjectAltName = IP:127.0.0.1
basicConstraints = critical,CA:TRUE
extendedKeyUsage = serverAuth
''')
    subprocess.run(['/usr/bin/openssl', 'req', '-newkey', 'rsa:2048', '-nodes', '-x509', '-sha256',
                    '-days', '1', '-config', 'tls.cnf', '-keyout', 'key.pem', '-out', 'cert.pem'],
                   check=True, timeout=10, stderr=subprocess.DEVNULL)
    (root / 'cert.der').write_bytes(ssl.PEM_cert_to_DER_cert((root / 'cert.pem').read_text()))
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain('cert.pem', 'key.pem')
    with socket.socket() as reservation:
        reservation.bind(('127.0.0.1', 0))
        port = reservation.getsockname()[1]
    daemon = await asyncio.create_subprocess_exec(sys.argv[1], '--remote-port', str(port), '--workspace',
                                                  str(workspace), 's', 'sessions', stdin=subprocess.DEVNULL,
                                                  stdout=subprocess.DEVNULL)

    async def forward(reader, writer):
        try:
            while data := await reader.read(65536):
                writer.write(data)
                await writer.drain()
        finally:
            writer.close()

    async def proxy(reader, writer):
        request = await reader.readuntil(b'\r\n\r\n')
        if not request.startswith(b'GET /sos '):
            (root / 'followed').touch()
            writer.close()
            return
        if b'Bearer ' + b'c' * 64 in request:
            writer.write(b'HTTP/1.1 307 Temporary Redirect\r\nLocation: /trap\r\nContent-Length: 0\r\n\r\n')
            await writer.drain()
            writer.close()
            return
        upstream, out = await asyncio.open_connection('127.0.0.1', port)
        out.write(request)
        reply = await upstream.readuntil(b'\r\n\r\n')
        if reply.startswith(b'HTTP/1.1 401 '):
            (root / 'rejected').touch()
        writer.write(reply)
        await asyncio.gather(forward(reader, out), forward(upstream, writer), return_exceptions=True)

    try:
        for _ in range(100):
            if (root / 's').exists():
                break
            if daemon.returncode is not None:
                raise RuntimeError('sosd failed to start')
            await asyncio.sleep(.05)
        else:
            raise TimeoutError('No daemon socket')
        async with await asyncio.start_server(proxy, '127.0.0.1', 0, ssl=tls) as server:
            print(server.sockets[0].getsockname()[1], flush=True)
            await asyncio.to_thread(sys.stdin.buffer.read, 1)
    finally:
        if daemon.returncode is None:
            daemon.terminate()
            await daemon.wait()


asyncio.run(main())
