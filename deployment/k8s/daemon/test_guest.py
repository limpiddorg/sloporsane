import json
import os
from pathlib import Path
import select
import subprocess
import sys
import tempfile
import unittest


# Stand in for sosd: verify the supervisor's environment and open the readiness socket.
FIXTURE = b'''#!/usr/bin/env python3
import os, signal, socket, sys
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
                    header = json.dumps({'size': len(FIXTURE), 'epoch': 'epoch'}).encode()
                    digest = 'a' * 64 + ' 2000000000\n'
                    guest.stdin.write(header + b'\n' + FIXTURE + json.dumps(digest).encode() + b'\n')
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
