import base64
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import time
from types import SimpleNamespace as Record
import unittest
from unittest.mock import Mock, patch

from fastapi.testclient import TestClient
from kubernetes.client.exceptions import ApiException

from app import NATIVE_ISSUER, PASSWORDS, create_app
from workloads import MOBILE_LIFETIME, Worker, Workloads


class MobilePairingTest(unittest.TestCase):
    def setUp(self):
        url = 'https://portal.example.test'
        self.core = Mock()
        with tempfile.TemporaryDirectory() as directory:
            accounts = Path(directory) / 'accounts.json'
            accounts.write_text(json.dumps({'alice': PASSWORDS.hash('test'), 'bob': PASSWORDS.hash('other')}))
            settings = {'PORTAL_URL': url, 'SESSION_KEY': 's' * 32, 'LOCAL_ACCOUNTS_FILE': str(accounts), 'KUBEVIRT_CONFIG': '{}',
                        'RELEASE_NAME': 'test', 'POD_NAMESPACE': 'sos', 'DAEMON_DOMAIN': 'workers.example.test'}
            manager = Workloads(settings, self.core, Mock())
            self.client = TestClient(create_app(settings, manager), base_url=url)
        self.worker = manager.worker(NATIVE_ISSUER, 'alice')
        self.deployment = Record(metadata=Record(generation=1, annotations={}), spec=Record(replicas=1),
                                 status=Record(observed_generation=1, available_replicas=1, updated_replicas=1,
                                               unavailable_replicas=0, replicas=1))
        manager.apps.read_namespaced_deployment.return_value = self.deployment
        self.secrets = {}
        self.core.read_namespaced_secret.side_effect = lambda name, *args, **kwargs: copy.deepcopy(
            self.secrets.get(name, Record(data={'tokens': 'e30=', 'digests': ''})))
        self.core.replace_namespaced_secret.side_effect = self.replace
        response = self.client.post('/api/auth/login', headers={'Origin': url}, data={'username': 'Alice', 'password': 'test'})
        self.assertEqual(response.status_code, 204)
        with patch.object(Worker, 'ensure'), patch.object(Worker, 'details', return_value={
                'vm_status': 'Ready', 'status': 'Ready', 'image': 'daemon', 'images': [],
                'volume': 'Present', 'reset_pending': False, 'runtime': None, 'memory_limit': None,
                'memory_used': None, 'disk_capacity': None}):
            self.csrf = self.client.get('/api/daemon').json()['csrf']
        self.form = {'csrf': self.csrf, 'name': 'SOS Mobile', 'expires_in': '30', 'mobile': '1'}

    def replace(self, name, namespace, secret, **kwargs):
        self.secrets[name] = secret

    def pair(self):
        response = self.client.post('/actions/issue', data=self.form)
        self.assertEqual(response.status_code, 201)
        self.assertEqual(response.headers['cache-control'], 'no-store')
        return response.json()

    def request(self, key, action='connect', **fields):
        return self.client.post('/api/mobile/' + action, data={'username': 'alice', **fields},
                                headers={'Authorization': 'Bearer ' + key})

    def test_expiry_rotates_only_the_daemon_key_even_after_logout(self):
        regular = self.worker.issue('Desktop')
        issued = self.pair()
        key = issued['device_key']
        self.client.post('/actions/logout', data={'csrf': self.csrf})
        entry = self.worker.tokens()[1]
        self.assertTrue(entry['renewable'])
        self.assertAlmostEqual(entry['expires_at'] - time.time(), MOBILE_LIFETIME, delta=5)
        metadata = base64.b64decode(self.secrets[self.worker.name].data['tokens']).decode()
        for secret in (key, issued['token'], regular):
            self.assertNotIn(secret, metadata)
        self.assertNotIn('device_digest', str(self.worker.tokens()))
        self.assertEqual(self.request(key).json()['token'], issued['token'])
        with patch('workloads.time.time', return_value=entry['expires_at']):
            renewed = self.request(key).json()
            self.assertNotEqual(issued['token'], renewed['token'])
            self.assertEqual(renewed, self.request(key).json())
        self.assertEqual(renewed['endpoint'], self.worker.endpoint)
        self.assertEqual(renewed['status'], 'Ready')
        self.assertEqual([row['name'] for row in self.worker.tokens()], ['Desktop', 'SOS Mobile'])
        self.assertEqual(self.worker.tokens()[1]['id'], entry['id'])
        self.assertEqual(self.core.replace_namespaced_secret.call_count, 3)
        projected = base64.b64decode(self.secrets[self.worker.name].data['digests']).decode()
        self.assertEqual(projected.splitlines(), [hashlib.sha256(regular.encode()).hexdigest(),
                         f"{hashlib.sha256(renewed['token'].encode()).hexdigest()} {entry['expires_at'] + MOBILE_LIFETIME}"])
        self.assertEqual(self.client.get('/api/daemon').status_code, 401)

    def test_device_is_scoped_and_can_only_start_its_worker_and_revoke_itself(self):
        for invalid in ({'csrf': 'wrong'}, {'expires_in': 'never'}):
            self.assertIn(self.client.post('/actions/issue', data={**self.form, **invalid}).status_code, (400, 403))
        key = self.pair()['device_key']
        self.deployment.spec.replicas = self.deployment.status.replicas = 0
        with patch.object(Worker, 'scale', autospec=True) as start:
            self.assertEqual(self.request(key, username='bob').status_code, 401)
            self.assertEqual(self.request(key, worker='other').status_code, 400)
            self.assertEqual(self.request(self.worker.issue('Other')).status_code, 401)
            self.assertEqual(self.request(key, 'stop').status_code, 422)
            start.assert_not_called()
            self.assertEqual(self.request(key).json()['status'], 'Starting')
            start.assert_called_once()
            self.assertEqual(start.call_args.args[0].name, self.worker.name)
            self.assertTrue(start.call_args.args[1])
            self.assertEqual(self.request(key, 'revoke').status_code, 204)
            self.assertEqual(self.request(key).status_code, 401)
            self.assertEqual(start.call_count, 1)
        self.assertEqual([row['name'] for row in self.worker.tokens()], ['Other'])

    def test_revoke_cannot_be_undone_by_concurrent_renewal(self):
        key = self.pair()['device_key']
        entry = self.worker.tokens()[0]

        def revoke(*args, **kwargs):
            self.core.replace_namespaced_secret.side_effect = self.replace
            self.worker.revoke(entry['id'])
            raise ApiException(status=409)

        self.core.replace_namespaced_secret.side_effect = revoke
        with patch('workloads.time.time', return_value=entry['expires_at'] + 1):
            self.assertEqual(self.request(key).status_code, 401)
        self.assertEqual(self.worker.tokens(), [])
        self.assertEqual(self.request(key).status_code, 401)
