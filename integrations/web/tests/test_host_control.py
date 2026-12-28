"""Exercise the real host TLS control and HTTP proxy with inert Docker/helper recorders."""
import json
import os
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import time
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from native_transport import free_port, native_binary, ROOT
import test_docker_launcher


class HostControlTest(test_docker_launcher.DockerLauncherTest):
    # Inherit the same isolated command recorder, not its unrelated test cases.
    test_one_private_container_and_cleanup_without_touching_shared_daemon = None
    test_busy_port_is_rejected_if_explicit_and_skipped_by_default = None
    test_remote_docker_is_rejected_before_provisioning_or_startup = None
    test_failed_container_start_does_not_block_later_updates = None
    test_closing_the_terminal_stops_the_container = None
    test_dead_docker_client_does_not_leave_its_container_running = None
    test_failed_stop_preserves_registration_and_blocks_updates = None
    test_failed_engine_query_is_not_treated_as_an_absent_container = None
    test_successful_client_exit_still_requires_container_shutdown = None
    test_shutdown_during_creation_waits_for_engine_then_removes_without_starting = None
    test_successful_stop_without_confirmed_removal_blocks_updates = None
    test_dead_launcher_registration_does_not_authorize_an_update = None
    test_dead_create_client_cannot_prove_that_creation_will_not_finish_later = None

    def setUp(self):
        super().setUp()
        self.env['XDG_DATA_HOME'] = str(self.directory / 'data')
        self.helper = self.directory / 'helper'
        self.helper.write_text(f'#!{sys.executable}\n' + '''import json, sys
from pathlib import Path
config = json.loads(Path(sys.argv[3]).read_text())
state = Path(config['state'])
if sys.argv[2] == 'check':
    (state / 'offer.json').write_text(json.dumps({'available': 'v1.0.1', 'offerId': 'accepted-offer'}))
else:
    with (state / 'starts').open('a') as log: log.write('start\\n')
    (state / 'phase').write_text('pulling-image\\n')
''')
        self.helper.chmod(0o700)
        self.processes = []
        self.addCleanup(self.cleanup_processes)
        self.origin = f'http://127.0.0.1:{free_port()}'
        log = self.enterContext((self.directory / 'host.log').open('w'))
        self.launcher = subprocess.Popen([str(native_binary()), 'launch', '--image', 'sos-web:test', '--version', 'v1.0.0',
                                          '--update-helper', str(self.helper), '--workspace', str(self.directory), '--port', self.origin.rsplit(':', 1)[1]],
                                         env=self.env, stdout=log, stderr=log)
        self.processes.append(self.launcher)
        deadline = time.monotonic() + 10
        while not (self.directory / 'running').exists():
            self.assertIsNone(self.launcher.poll(), (self.directory / 'host.log').read_text())
            self.assertLess(time.monotonic(), deadline)
            time.sleep(.02)
        self.launch = next((self.directory / 'state/sos/web').glob('launch-*'))
        self.owner = json.loads((self.launch / 'owner.json').read_text())
        config = json.loads((self.launch / 'client/config.json').read_text())
        config.update(credentials=str(self.launch / 'client'), assets=str(ROOT / 'build-ai/web-dist'), bind='127.0.0.1',
                      port=int(self.origin.rsplit(':', 1)[1]), relayHost='127.0.0.1')
        server_config = self.directory / 'serve.json'
        server_config.write_text(json.dumps(config))
        self.processes.append(subprocess.Popen([str(native_binary()), 'serve', '--config', str(server_config)], env=self.env, stdout=log, stderr=log))
        self.state = next((self.directory / 'state/sos/updates').glob('launch-*'))
        while True:
            try:
                self.assertEqual(self.request({'type': 'update.status'})['offerId'], 'accepted-offer')
                break
            except (OSError, KeyError):
                self.assertLess(time.monotonic(), deadline)
                time.sleep(.02)

    def cleanup_processes(self):
        for process in reversed(self.processes):
            if process.poll() is None:
                process.terminate()
            process.wait(timeout=20)

    def request(self, operation, *, origin=True):
        headers = {'Content-Type': 'application/json'}
        if origin:
            headers['Origin'] = self.origin
        with urlopen(Request(self.origin + '/host/update', json.dumps(operation).encode(), headers=headers), timeout=8) as response:
            return json.load(response)

    def test_release_without_an_offer_is_read_only(self):
        (self.state / 'offer.json').write_text(json.dumps({'available': 'v1.0.2', 'offerId': ''}))
        status = self.request({'type': 'update.status'})
        self.assertFalse(status['enabled'])
        self.assertEqual(status['available'], 'v1.0.2')
        for identity in ('', 'accepted-offer'):
            self.assertIn('error', self.request({'type': 'update.start', 'offerId': identity}))
        self.assertEqual(self.request({'type': 'update.status'})['phase'], 'idle')
        self.assertFalse((self.state / 'starts').exists())

    def test_explicit_offer_idempotency_origin_and_no_generic_host_execution(self):
        for operation in [{'type': 'launcher.stop'}, {'type': 'update.start', 'offerId': 'accepted-offer', 'command': 'bad'},
                          {'type': 'update.status', 'url': 'https://other.invalid'}]:
            with self.assertRaises(HTTPError) as error:
                self.request(operation)
            self.assertEqual(error.exception.code, 400)
            error.exception.close()
        with self.assertRaises(HTTPError) as error:
            self.request({'type': 'update.start', 'offerId': 'accepted-offer'}, origin=False)
        self.assertEqual(error.exception.code, 403)
        error.exception.close()
        self.assertIn('error', self.request({'type': 'update.start', 'offerId': 'stale'}))
        for _ in range(2):
            self.assertIn(self.request({'type': 'update.start', 'offerId': 'accepted-offer'})['phase'], ('preparing', 'pulling-image'))
        deadline = time.monotonic() + 5
        while not (self.state / 'starts').exists():
            self.assertLess(time.monotonic(), deadline)
            time.sleep(.02)
        self.assertEqual((self.state / 'starts').read_text(), 'start\n')
        self.assertFalse(any(path.name == 'starts' for path in (self.launch / 'client').iterdir()))

    def test_control_requires_mutual_tls_and_shutdown_is_authenticated(self):
        tls = ssl.create_default_context(cafile=str(self.launch / 'client/ca.pem'))
        with socket.create_connection(('127.0.0.1', self.owner['controlPort']), timeout=2) as raw:
            try:
                with tls.wrap_socket(raw, server_hostname='sos-web-relay') as stream:
                    stream.sendall(b'{"type":"update.status"}\n')
                    self.assertEqual(stream.recv(4096), b'')
            except ssl.SSLError:
                pass
        result = subprocess.run([str(native_binary()), 'shutdown-web'], env=self.env, capture_output=True, timeout=25)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.launcher.wait(timeout=5), 0)
        self.assertFalse(self.launch.exists())
        self.assertTrue(self.state.exists(), 'Operation state survives launch cleanup')

    def test_log_failure_does_not_start_or_leave_false_progress(self):
        (self.state / 'update.log').mkdir()
        self.assertIn('error', self.request({'type': 'update.start', 'offerId': 'accepted-offer'}))
        self.assertEqual(self.request({'type': 'update.status'})['phase'], 'failed')
        self.assertFalse((self.state / 'starts').exists())
        self.assertIsNone(self.launcher.poll())

    def test_activation_guard_rejects_launch_before_docker_and_stale_failed_shutdown_blocks(self):
        lock = self.directory / 'data/sos/app/.install.lock'
        lock.mkdir(parents=True)
        (lock / 'activating').touch()
        before = self.commands.read_text()
        result = subprocess.run([str(native_binary()), 'launch', '--image', 'sos-web:test'], env=self.env, capture_output=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(b'updating', result.stderr)
        self.assertEqual(before, self.commands.read_text())
        (self.launch / 'shutdown-failed').write_text('test-container')
        result = subprocess.run([str(native_binary()), 'shutdown-web'], env=self.env, capture_output=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
