"""Unit-test Docker orchestration with a command recorder, not a container substitute."""

import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest

from native_transport import ROOT, native_binary


class DockerLauncherTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory(prefix='launch-', dir=ROOT / 'build-ai')))
        self.commands = self.directory / 'commands.jsonl'
        self.docker = self.directory / 'docker'
        self.docker.write_text(f'#!{sys.executable}\n' + '''import json, os, signal, sys, time
from pathlib import Path
with open(os.environ['COMMAND_LOG'], 'a') as log:
    log.write(json.dumps(sys.argv[1:]) + '\\n')
if sys.argv[1] == 'info':
    print('test-engine')
elif sys.argv[1:3] == ['image', 'inspect']:
    print('sha256:' + 'a' * 64)
elif sys.argv[1] == 'run':
    Path(os.environ['RUN_READY']).touch()
    if 'RUN_EXIT' in os.environ:
        sys.exit(int(os.environ['RUN_EXIT']))
    while True:
        time.sleep(1)
elif sys.argv[1] == 'stop':
    sys.exit(1 if 'RUN_EXIT' in os.environ else 0)
else:
    sys.exit(2)
''')
        self.docker.chmod(0o700)
        self.env = dict(os.environ, PATH=str(self.directory), DOCKER_HOST='unix:///test/docker.sock',
                        XDG_STATE_HOME=str(self.directory / 'state'),
                        COMMAND_LOG=str(self.commands), RUN_READY=str(self.directory / 'running'))
        self.env.pop('DOCKER_CONTEXT', None)

    def start_launcher(self, log):
        process = subprocess.Popen([str(native_binary()), 'launch', '--image', 'sos-web:test',
                                    '--workspace', str(self.directory), '--socket', str(self.directory / 's.sock')],
                                   env=self.env, stdout=log, stderr=log)
        def stop():
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=15)
        self.addCleanup(stop)
        deadline = time.monotonic() + 10
        while not (self.directory / 'running').exists():
            self.assertIsNone(process.poll(), (self.directory / 'launcher.log').read_text())
            self.assertLess(time.monotonic(), deadline)
            time.sleep(.02)
        return process

    def test_one_private_container_and_cleanup_without_touching_shared_daemon(self):
        with (self.directory / 'launcher.log').open('w') as log:
            process = self.start_launcher(log)
            commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
            run = next(command for command in commands if command[0] == 'run')
            self.assertEqual(run.count('--mount'), 1)
            self.assertEqual(run[run.index('--publish') + 1], '127.0.0.1:8000:8000')
            self.assertEqual(run[run.index('--pull') + 1], 'never')
            self.assertIn('--read-only', run)
            self.assertIn('no-new-privileges', run)
            self.assertEqual(run[-4:], ['sha256:' + 'a' * 64, 'serve', '--config', '/run/sos-web/config.json'])
            mount = run[run.index('--mount') + 1]
            credentials = Path(mount.split('src=', 1)[1].split(',', 1)[0])
            self.assertEqual(set(path.name for path in credentials.iterdir()), {'cert.pem', 'key.pem', 'ca.pem', 'config.json'})
            self.assertEqual((credentials / 'key.pem').stat().st_mode & 0o777, 0o600)
            self.assertEqual(credentials.stat().st_mode & 0o777, 0o700)
            self.assertEqual(json.loads((credentials / 'config.json').read_text())['workspace'], str(self.directory))
            self.assertFalse((self.directory / 's.sock').exists(), 'No authenticated client has asked for a daemon yet')
            process.terminate()
            self.assertEqual(process.wait(timeout=15), 0)
            self.assertFalse(credentials.exists())
            commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
            stop = next(command for command in commands if command[0] == 'stop')
            self.assertEqual(stop[-1], run[run.index('--name') + 1])
            self.assertEqual(sum(command[0] == 'run' for command in commands), 1)

    def test_closing_the_terminal_stops_the_container(self):
        with (self.directory / 'launcher.log').open('w') as log:
            process = self.start_launcher(log)
            process.send_signal(signal.SIGHUP)
            self.assertEqual(process.wait(timeout=15), 0, (self.directory / 'launcher.log').read_text())
        commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
        run = next(command for command in commands if command[0] == 'run')
        self.assertIn(['stop', '--time', '3', run[run.index('--name') + 1]], commands)
        self.assertEqual(list((self.directory / 'state/sos/web').iterdir()), [])

    def test_failed_container_start_does_not_block_later_updates(self):
        # For example, Docker refuses an already allocated port and --rm removes the container.
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test', '--workspace', str(self.directory),
                                 '--socket', str(self.directory / 's.sock')], env=dict(self.env, RUN_EXIT='125'),
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 125, result.stderr)
        self.assertNotIn('Cannot confirm container shutdown', result.stderr)
        commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
        self.assertFalse(any(command[0] == 'stop' for command in commands))
        launches = self.directory / 'state/sos/web'
        self.assertEqual(list(launches.iterdir()) if launches.exists() else [], [])
        shutdown = subprocess.run([str(native_binary()), 'shutdown-web'], env=self.env, capture_output=True, text=True, timeout=30)
        self.assertEqual(shutdown.returncode, 0, shutdown.stderr)

    def test_remote_docker_is_rejected_before_provisioning_or_startup(self):
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test'],
                                env=dict(self.env, DOCKER_HOST='ssh://other-machine'), capture_output=True, text=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('local Docker engine', result.stderr)
        self.assertFalse(self.commands.exists())
        self.assertFalse((self.directory / 'state').exists())
