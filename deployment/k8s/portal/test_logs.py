from datetime import datetime, timezone
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace as Record
import unittest
from unittest.mock import Mock

from fastapi.testclient import TestClient
from kubernetes.client.exceptions import ApiException

from app import NATIVE_ISSUER, PASSWORDS, create_app
from workloads import Workloads


class DaemonLogsTest(unittest.TestCase):
    def setUp(self):
        url = 'https://portal.example.test'
        self.core = Mock()
        with tempfile.TemporaryDirectory() as directory:
            accounts = Path(directory) / 'accounts.json'
            accounts.write_text(json.dumps({'alice': PASSWORDS.hash('test')}))
            settings = {'PORTAL_URL': url, 'SESSION_KEY': 's' * 32, 'LOCAL_ACCOUNTS_FILE': str(accounts), 'KUBEVIRT_CONFIG': '{}',
                        'RELEASE_NAME': 'test', 'POD_NAMESPACE': 'sos', 'DAEMON_DOMAIN': 'workers.example.test'}
            manager = Workloads(settings, self.core, Mock())
            self.client = TestClient(create_app(settings, manager), base_url=url)
        self.worker = manager.worker(NATIVE_ISSUER, 'alice')
        self.pod = Record(metadata=Record(name='alice-pod', labels=self.worker.labels.copy(), deletion_timestamp=None))
        self.core.list_namespaced_pod.return_value.items = [self.pod]
        self.read = self.core.read_namespaced_pod_log
        self.assertEqual(self.client.get('/api/daemon/logs').status_code, 401)
        response = self.client.post('/api/auth/login', headers={'Origin': url}, data={'username': 'alice', 'password': 'test'})
        self.assertEqual(response.status_code, 204)

    def test_scoped_bounded_log_read_omits_private_output(self):
        self.read.return_value = '\n'.join('2026-01-02T03:04:05.123456789Z ' + line for line in (
            '[sosd] New connection #42', '[sosd] Integration heartbeat timed out',
            '[sosd] Session save failed: private prompt', '[sosd] Connection #42: private payload',
            '[sosd] private token', 'private child output', '[sosd] Connection #42 closed'))
        for source in ('current', 'previous'):
            response = self.client.get('/api/daemon/logs', params={'source': source})
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.headers['cache-control'], 'no-store')
            self.assertNotIn('private', response.text)
            self.assertEqual([row['level'] for row in response.json()], ['info', 'warning', 'error', 'error', 'info'])
            self.assertEqual(response.json()[0]['message'], 'New connection #42')
            self.assertIn(f'sos.dev/worker={self.worker.name}', self.core.list_namespaced_pod.call_args.kwargs['label_selector'])
            self.read.assert_called_with('alice-pod', 'sos', container='daemon', timestamps=True,
                                         previous=source == 'previous', tail_lines=200, limit_bytes=65536, _request_timeout=5)

    def test_rejects_target_overrides_and_ambiguous_pods(self):
        for query in ('pod=bob', 'container=relay', 'source=previous&source=current', 'source=other'):
            self.assertIn(self.client.get('/api/daemon/logs?' + query).status_code, (400, 422))
        self.core.list_namespaced_pod.assert_not_called()
        for pods in ([], [self.pod, self.pod]):
            self.core.list_namespaced_pod.return_value.items = pods
            self.assertEqual(self.client.get('/api/daemon/logs').status_code, 409)
        self.pod.metadata.labels['sos.dev/worker'] = 'another-account'
        self.core.list_namespaced_pod.return_value.items = [self.pod]
        self.assertEqual(self.client.get('/api/daemon/logs').status_code, 409)
        self.read.assert_not_called()

    def test_crash_evidence_survives_missing_previous_logs(self):
        finished = datetime(2026, 1, 2, tzinfo=timezone.utc)
        last = Record(finished_at=finished, exit_code=137, reason='OOMKilled', message='private details')
        daemon = Record(name='daemon', restart_count=2, state=Record(running=None), last_state=Record(terminated=last))
        self.pod.status = Record(container_statuses=[Record(name='relay'), daemon])
        self.read.side_effect = ApiException(status=400, reason='private Kubernetes error')
        response = self.client.get('/api/daemon/logs?source=previous')
        self.assertEqual(response.status_code, 409)
        self.assertNotIn('private', response.text)
        self.assertEqual(self.worker._runtime(), {'started_at': None, 'restart_count': 2, 'last_exit': {
            'finished_at': finished, 'reason': 'OOMKilled', 'exit_code': 137}})
        self.core.list_namespaced_pod.side_effect = ApiException(status=503)
        self.assertIsNone(self.worker._runtime())
