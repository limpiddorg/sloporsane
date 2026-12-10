"""Unit-test Docker orchestration with a command recorder, not a container substitute."""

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

from native_transport import ROOT, free_port, native_binary


class DockerLauncherTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory(prefix='launch-', dir=ROOT / 'build-ai')))
        self.commands = self.directory / 'commands.jsonl'
        self.docker = self.directory / 'docker'
        self.docker.write_text(f'#!{sys.executable}\n' + '''import json, os, signal, sys, time
from pathlib import Path
with open(os.environ['COMMAND_LOG'], 'a') as log:
    log.write(json.dumps(sys.argv[1:]) + '\\n')
container = Path(os.environ['RUN_READY']).with_name('container')
if sys.argv[1] == 'info':
    print('test-engine')
elif sys.argv[1:3] == ['image', 'inspect']:
    print('sha256:' + 'a' * 64)
elif sys.argv[1] == 'create':
    Path(os.environ['RUN_READY']).with_name('creating').write_text(str(os.getpid()))
    while 'CREATE_WAIT' in os.environ and not Path(os.environ['CREATE_WAIT']).exists():
        time.sleep(.02)
    if 'WEB_READY_GATE' in os.environ:
        mount = sys.argv[sys.argv.index('--mount') + 1]
        source = Path(mount.split('src=', 1)[1].split(',', 1)[0])
        Path(os.environ['WEB_READY_GATE']).with_name('serve.json').write_text((source / 'config.json').read_text())
    container.write_text(sys.argv[sys.argv.index('--name') + 1])
elif sys.argv[1] == 'start':
    Path(os.environ['RUN_READY']).write_text(str(os.getpid()))
    if 'RUN_EXIT' in os.environ:
        sys.exit(int(os.environ['RUN_EXIT']))
    assert sys.argv[-1] == container.read_text()
    if 'CLIENT_EXIT' in os.environ:
        sys.exit(int(os.environ['CLIENT_EXIT']))
    if 'WEB_READY_GATE' in os.environ:
        from http.server import BaseHTTPRequestHandler, HTTPServer
        gate = Path(os.environ['WEB_READY_GATE'])
        config = json.loads(gate.with_name('serve.json').read_text())
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header('X-SOS-Web-Launch', config['launchId'] if gate.exists() else 'another-launch')
                self.send_header('Content-Length', '0')
                self.end_headers()
                gate.with_name('probed').touch()
        HTTPServer(('127.0.0.1', int(config['origin'].rsplit(':', 1)[1])), Handler).serve_forever()
    while True:
        time.sleep(1)
elif sys.argv[1] == 'stop':
    if 'STOP_FAIL' in os.environ or not container.exists():
        sys.exit(1)
    assert sys.argv[-1] == container.read_text()
elif sys.argv[1] == 'rm':
    if 'REMOVE_FAIL' in os.environ:
        sys.exit(1)
    container.unlink(missing_ok=True)
elif sys.argv[1:3] == ['container', 'ls']:
    if 'LIST_FAIL' in os.environ:
        sys.exit(1)
    if container.exists():
        assert sys.argv[sys.argv.index('--filter') + 1] == 'name=^/' + container.read_text() + '$'
        print('test-container-id')
else:
    sys.exit(2)
''')
        self.docker.chmod(0o700)
        self.env = dict(os.environ, PATH=str(self.directory), DOCKER_HOST='unix:///test/docker.sock',
                        XDG_STATE_HOME=str(self.directory / 'state'),
                        COMMAND_LOG=str(self.commands), RUN_READY=str(self.directory / 'running'))
        self.env.pop('DOCKER_CONTEXT', None)

    def start_launcher(self, log, ready='running', options=()):
        process = subprocess.Popen([str(native_binary()), 'launch', '--image', 'sos-web:test',
                                     '--workspace', str(self.directory), '--socket', str(self.directory / 's.sock'), *options],
                                   env=self.env, stdout=log, stderr=log)
        def stop():
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=15)
        self.addCleanup(stop)
        deadline = time.monotonic() + 10
        while not (self.directory / ready).exists():
            self.assertIsNone(process.poll(), (self.directory / 'launcher.log').read_text())
            self.assertLess(time.monotonic(), deadline)
            time.sleep(.02)
        return process

    def test_one_private_container_and_cleanup_without_touching_shared_daemon(self):
        port = free_port()
        with (self.directory / 'launcher.log').open('w') as log:
            process = self.start_launcher(log, options=['--port', str(port)])
            commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
            run = next(command for command in commands if command[0] == 'create')
            self.assertEqual(run.count('--mount'), 1)
            self.assertEqual(run[run.index('--publish') + 1], f'127.0.0.1:{port}:8000')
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
            self.assertEqual(sum(command[0] == 'create' for command in commands), 1)
            self.assertEqual(sum(command[0] == 'start' for command in commands), 1)

    def test_default_skips_a_busy_loopback_port(self):
        with socket.socket() as occupied, (self.directory / 'launcher.log').open('w') as log:
            try:
                occupied.bind(('127.0.0.1', 8000))
                occupied.listen()
            except OSError as error:
                if error.errno != errno.EADDRINUSE:
                    raise
            process = self.start_launcher(log)
            launch = next((self.directory / 'state/sos/web').glob('launch-*'))
            port = int(json.loads((launch / 'client/config.json').read_text())['origin'].rsplit(':', 1)[1])
            self.assertIn(port, range(8001, 8100))
            process.terminate()
            self.assertEqual(process.wait(timeout=15), 0)

    def test_busy_explicit_port_does_not_start_docker(self):
        with socket.socket() as occupied:
            occupied.bind(('127.0.0.1', 0))
            occupied.listen()
            port = occupied.getsockname()[1]
            result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test', '--port', str(port)],
                                    env=self.env, capture_output=True, text=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(f'Port {port} is already in use', result.stderr)
        self.assertFalse(self.commands.exists())

    def test_browser_waits_for_this_launch_and_opens_once(self):
        gate = self.directory / 'web-ready'
        self.env['WEB_READY_GATE'] = str(gate)
        opener = self.directory / ('open' if sys.platform == 'darwin' else 'xdg-open')
        opened = self.directory / 'opened'
        opener.write_text(f'#!{sys.executable}\nimport sys\nwith open({str(opened)!r}, "a") as log: print(sys.argv[1], file=log)\nsys.exit(1)\n')
        opener.chmod(0o700)
        log_path = self.directory / 'launcher.log'
        port = free_port()
        with log_path.open('w') as log:
            process = self.start_launcher(log, options=['--port', str(port), '--open-browser', 'true'])
            deadline = time.monotonic() + 10
            while not (self.directory / 'probed').exists():
                self.assertIsNone(process.poll(), log_path.read_text())
                self.assertLess(time.monotonic(), deadline)
                time.sleep(.02)
            self.assertFalse(opened.exists())
            self.assertNotIn('SOS Web is ready', log_path.read_text())
            gate.touch()
            while 'Could not open the browser' not in log_path.read_text():
                self.assertIsNone(process.poll(), log_path.read_text())
                self.assertLess(time.monotonic(), deadline)
                time.sleep(.02)
            self.assertIsNone(process.poll(), log_path.read_text())
            process.terminate()
            self.assertEqual(process.wait(timeout=15), 0)
        url = f'http://127.0.0.1:{port}/'
        self.assertEqual(opened.read_text().splitlines(), [url])
        self.assertIn(f'SOS Web is ready at {url}', log_path.read_text())

    def test_closing_the_terminal_stops_the_container(self):
        with (self.directory / 'launcher.log').open('w') as log:
            process = self.start_launcher(log)
            process.send_signal(signal.SIGHUP)
            self.assertEqual(process.wait(timeout=15), 0, (self.directory / 'launcher.log').read_text())
        commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
        run = next(command for command in commands if command[0] == 'create')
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
        self.assertTrue(any(command[0] == 'stop' for command in commands))
        self.assertTrue(any(command[:3] == ['container', 'ls', '--all'] for command in commands))
        launches = self.directory / 'state/sos/web'
        self.assertEqual(list(launches.iterdir()) if launches.exists() else [], [])
        shutdown = subprocess.run([str(native_binary()), 'shutdown-web'], env=self.env, capture_output=True, text=True, timeout=30)
        self.assertEqual(shutdown.returncode, 0, shutdown.stderr)

    def test_dead_docker_client_does_not_leave_its_container_running(self):
        with (self.directory / 'launcher.log').open('w') as log:
            process = self.start_launcher(log)
            deadline = time.monotonic() + 5
            while not (self.directory / 'container').exists():
                self.assertLess(time.monotonic(), deadline)
                time.sleep(.02)
            os.kill(int((self.directory / 'running').read_text()), signal.SIGKILL)
            self.assertEqual(process.wait(timeout=20), 1)
        self.assertFalse((self.directory / 'container').exists())
        self.assertEqual(list((self.directory / 'state/sos/web').iterdir()), [])
        commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
        run = next(command for command in commands if command[0] == 'create')
        self.assertIn(['stop', '--time', '3', run[run.index('--name') + 1]], commands)

    def test_failed_stop_preserves_registration_and_blocks_updates(self):
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test', '--workspace', str(self.directory)],
                                env=dict(self.env, CLIENT_EXIT='1', STOP_FAIL='1'), capture_output=True, text=True, timeout=30)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue((self.directory / 'container').exists())
        launch = next((self.directory / 'state/sos/web').iterdir())
        self.assertTrue((launch / 'owner.json').exists())
        self.assertTrue((launch / 'client/key.pem').exists())
        self.assertTrue((launch / 'shutdown-failed').exists())
        self.assertIn(str(launch), result.stderr)
        shutdown = subprocess.run([str(native_binary()), 'shutdown-web'], env=self.env, capture_output=True, timeout=10)
        self.assertNotEqual(shutdown.returncode, 0)

    def test_successful_client_exit_still_requires_container_shutdown(self):
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test', '--workspace', str(self.directory)],
                                env=dict(self.env, CLIENT_EXIT='0'), capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn('SOS Web did not become ready', result.stderr)
        self.assertFalse((self.directory / 'container').exists())
        self.assertEqual(list((self.directory / 'state/sos/web').iterdir()), [])
        self.assertTrue(any(json.loads(line)[0] == 'stop' for line in self.commands.read_text().splitlines()))

    def test_failed_engine_query_is_not_treated_as_an_absent_container(self):
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test', '--workspace', str(self.directory)],
                                env=dict(self.env, RUN_EXIT='125', LIST_FAIL='1'), capture_output=True, text=True, timeout=30)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Cannot confirm container shutdown', result.stderr)
        launch = next((self.directory / 'state/sos/web').iterdir())
        self.assertTrue((launch / 'owner.json').exists())
        self.assertTrue((launch / 'shutdown-failed').exists())

    def test_remote_docker_is_rejected_before_provisioning_or_startup(self):
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test'],
                                env=dict(self.env, DOCKER_HOST='ssh://other-machine'), capture_output=True, text=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('local Docker engine', result.stderr)
        self.assertFalse(self.commands.exists())
        self.assertFalse((self.directory / 'state').exists())

    def test_shutdown_during_creation_waits_for_engine_then_removes_without_starting(self):
        gate = self.directory / 'finish-create'
        self.env['CREATE_WAIT'] = str(gate)
        with (self.directory / 'launcher.log').open('w') as log:
            process = self.start_launcher(log, ready='creating')
            launch = next((self.directory / 'state/sos/web').iterdir())
            metadata = json.loads((launch / 'owner.json').read_text())
            self.assertTrue(metadata['container'].startswith('sos-web-'))
            with subprocess.Popen([str(native_binary()), 'shutdown-web'], env=self.env, stdout=log, stderr=log) as shutdown:
                try:
                    # The stop is acknowledged by the real control server, but cannot
                    # complete while the engine is still processing creation.
                    time.sleep(.3)
                    self.assertIsNone(shutdown.poll())
                    self.assertIsNone(process.poll())
                    self.assertTrue((launch / 'owner.json').exists())
                finally:
                    gate.touch()
                self.assertEqual(shutdown.wait(timeout=15), 0)
            self.assertEqual(process.wait(timeout=15), 0)
        commands = [json.loads(line) for line in self.commands.read_text().splitlines()]
        self.assertFalse(any(command[0] == 'start' for command in commands))
        self.assertTrue(any(command[0] == 'rm' for command in commands))
        self.assertFalse((self.directory / 'container').exists())
        self.assertFalse(launch.exists())

    def test_successful_stop_without_confirmed_removal_blocks_updates(self):
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test', '--workspace', str(self.directory)],
                                env=dict(self.env, CLIENT_EXIT='0', REMOVE_FAIL='1'), capture_output=True, text=True, timeout=30)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue((self.directory / 'container').exists())
        launch = next((self.directory / 'state/sos/web').iterdir())
        self.assertTrue((launch / 'owner.json').exists())
        self.assertTrue((launch / 'shutdown-failed').exists())

    def test_dead_create_client_cannot_prove_that_creation_will_not_finish_later(self):
        self.env['CREATE_WAIT'] = str(self.directory / 'never-create')
        with (self.directory / 'launcher.log').open('w') as log:
            process = self.start_launcher(log, ready='creating')
            os.kill(int((self.directory / 'creating').read_text()), signal.SIGKILL)
            self.assertNotEqual(process.wait(timeout=15), 0)
        self.assertFalse((self.directory / 'container').exists())
        launch = next((self.directory / 'state/sos/web').iterdir())
        self.assertTrue((launch / 'owner.json').exists())
        shutdown = subprocess.run([str(native_binary()), 'shutdown-web'], env=self.env, capture_output=True, timeout=10)
        self.assertNotEqual(shutdown.returncode, 0)

    def test_dead_launcher_registration_does_not_authorize_an_update(self):
        launch = self.directory / 'state/sos/web/launch-stale'
        launch.mkdir(parents=True)
        (launch / 'owner.json').write_text(json.dumps({'pid': 2147483647, 'controlPort': 12345, 'container': 'sos-web-stale'}))
        result = subprocess.run([str(native_binary()), 'shutdown-web'], env=self.env, capture_output=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue((launch / 'owner.json').exists())
