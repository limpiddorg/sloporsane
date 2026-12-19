"""Exercise the Kubernetes launcher with a real daemon and a retained socket directory."""

import errno
import json
import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch


sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'deployment/k8s/daemon'))
import launch


DAEMON = str(Path(sys.argv.pop(1)).absolute())


class DaemonLauncherTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(dir='.')
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).absolute().relative_to(Path.cwd())
        self.socket_path = self.root / 'sosd.sock'
        self.source = self.root / 'tokens'
        self.source.write_bytes(b'""\n')
        self.data = self.root.absolute() / 'data'
        self.addCleanup(os.umask, os.umask(0o077))
        for signum in (signal.SIGTERM, signal.SIGINT):
            self.addCleanup(signal.signal, signum, signal.getsignal(signum))

    def wait_for_ready(self, process):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline and process.poll() is None:
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(2)
                try:
                    client.connect(str(self.socket_path))
                except (FileNotFoundError, ConnectionRefusedError):
                    time.sleep(0.01)
                    continue
                with client.makefile('rb') as stream:
                    self.assertEqual(json.loads(stream.readline())['type'], 'daemon.ready')
                return
        self.fail('sosd did not accept a Unix connection')

    def run_launcher(self, stop=None):
        with socket.socket() as reservation:
            reservation.bind(('127.0.0.1', 0))
            port = reservation.getsockname()[1]
        popen = subprocess.Popen

        def run_child(argv, **kwargs):
            # Keep the launcher's real argv and working directory. Intercept
            # process creation only to drive the child and bound the test.
            env = dict(os.environ, XDG_DATA_HOME=str(self.data), XDG_CONFIG_HOME=str(self.data / 'config'),
                       XDG_STATE_HOME=str(self.data / 'state'))
            with tempfile.TemporaryFile(dir=self.root) as log:
                process = popen(argv, **{**kwargs, 'env': env, 'stdout': log, 'stderr': subprocess.STDOUT})
                try:
                    if stop is not None:
                        self.wait_for_ready(process)
                        process.send_signal(stop)
                    process.wait(timeout=5)
                    return process
                except BaseException:
                    log.seek(0)
                    print(log.read().decode(errors='replace'), file=sys.stderr)
                    raise
                finally:
                    if process.poll() is None:
                        process.kill()
                        process.wait(timeout=5)

        with self.source.open('rb') as stream, \
             patch.multiple(launch, DESTINATION=self.data / 'sos/daemon-token-digests',
                            WORKSPACE=Path.cwd(), REMOTE_PORT=port, SOCKET_PATH=self.socket_path), \
             patch.object(launch.subprocess, 'Popen', side_effect=run_child):
            return launch.run(DAEMON, stream)

    def test_restarts_after_sigkill_in_the_same_directory(self):
        self.assertEqual(self.run_launcher(signal.SIGKILL), -signal.SIGKILL)
        self.assertTrue(self.socket_path.is_socket())
        with socket.socket(socket.AF_UNIX) as client, self.assertRaises(ConnectionRefusedError):
            client.connect(str(self.socket_path))
        self.assertEqual(self.run_launcher(signal.SIGTERM), 0)
        self.assertFalse(self.socket_path.exists())

    def test_preserves_an_active_listener(self):
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(str(self.socket_path))
            listener.listen(4)
            original = self.socket_path.lstat()
            self.assertEqual(self.run_launcher(), 1)
            self.assertEqual(self.socket_path.lstat(), original)
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(2)
                client.connect(str(self.socket_path))

    def test_preserves_a_bound_socket_before_listen(self):
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(f'./{self.socket_path}')
            original = self.socket_path.lstat()
            self.assertEqual(self.run_launcher(), 1)
            self.assertEqual(self.socket_path.lstat(), original)

    def test_preserves_an_unexpected_file(self):
        self.socket_path.write_bytes(b'do not remove')
        original = self.socket_path.lstat()
        self.assertEqual(self.run_launcher(), 1)
        self.assertEqual(self.socket_path.lstat(), original)
        self.assertEqual(self.socket_path.read_bytes(), b'do not remove')

    def test_does_not_follow_a_symlink_to_a_stale_socket(self):
        target = self.root / 'stale.sock'
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(str(target))
        self.socket_path.symlink_to(target.name)
        self.assertEqual(self.run_launcher(), 1)
        self.assertEqual(self.socket_path.readlink(), Path(target.name))
        self.assertTrue(target.is_socket())

    def test_preserves_a_socket_if_the_probe_is_inconclusive(self):
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(str(self.socket_path))
        original = self.socket_path.lstat()
        with patch.object(launch.socket.socket, 'connect', side_effect=OSError(errno.EACCES, 'access denied')):
            launch.recover_socket(self.socket_path)
        self.assertEqual(self.socket_path.lstat(), original)

    def test_preserves_a_path_replaced_after_the_probe(self):
        backup = self.root / 'original.sock'
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(str(self.socket_path))

        def replace(path):
            path.rename(backup)
            path.write_bytes(b'replacement')
            return False

        with patch.object(launch, 'socket_may_be_bound', side_effect=replace):
            launch.recover_socket(self.socket_path)
        self.assertEqual(self.socket_path.read_bytes(), b'replacement')
        self.assertTrue(backup.is_socket())


if __name__ == '__main__':
    unittest.main()
