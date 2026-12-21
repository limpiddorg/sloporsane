import json
import os
from pathlib import Path
import select
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from bridge import send_programs


# Stand in for sosd: verify the supervisor's environment and open the readiness socket.
FIXTURE = b'''#!/usr/bin/env python3
import os, signal, socket, sys
from pathlib import Path
assert Path(sys.argv[0]).with_name('sos-desktop-mcp').read_bytes() == b'control'
assert Path(sys.argv[0]).with_name('sos-desktop.sh').read_bytes() == b'launch'
assert os.environ['SOS_SESSION_RECOVERY_EPOCH'] == 'epoch'
assert sys.argv[1:4] == ['--remote-port', '8765', '--workspace']
sock = socket.socket(socket.AF_UNIX)
sock.bind(sys.argv[-1])
sock.listen()
signal.pause()
'''


class GuestTest(unittest.TestCase):
    def test_delivery_revocation_and_bridge_disconnect(self):
        build = Path(__file__).resolve().parents[3] / 'build-ai'
        build.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=build) as home:
            # Keep the test socket relative even in a deeply nested checkout.
            script = "import launch; launch.WORKSPACE = launch.HOME; launch.SOCKET_PATH = launch.Path('test.sock'); exit(launch.main())"
            env = dict(os.environ, HOME=home, PYTHONPATH=str(Path(__file__).resolve().parent))
            with subprocess.Popen([sys.executable, '-Bu', '-c', script], cwd=home, env=env,
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE) as guest:
                try:
                    for name, content in [('sosd', FIXTURE), ('sos-desktop-mcp', b'control'), ('sos-desktop.sh', b'launch')]:
                        (Path(home) / name).write_bytes(content)
                    digest = 'a' * 64 + ' 2000000000\n'
                    with patch.dict(os.environ, SOS_SESSION_RECOVERY_EPOCH='epoch'):
                        send_programs(guest.stdin, Path(home))
                    guest.stdin.write(json.dumps(digest).encode() + b'\n')
                    guest.stdin.flush()
                    self.assertTrue(select.select([guest.stdout], [], [], 5)[0])
                    self.assertEqual(guest.stdout.readline(), b'ready\n')
                    store = Path(home) / '.local/share/sos/daemon-token-digests'
                    self.assertEqual(store.read_text(), digest)
                    self.assertEqual(store.stat().st_mode & 0o777, 0o600)
                    guest.stdin.write(b'\n""\n')
                    guest.stdin.close()
                    self.assertEqual(guest.wait(timeout=5), 0)
                    self.assertEqual(store.read_bytes(), b'')
                finally:
                    if guest.poll() is None:
                        guest.kill()
