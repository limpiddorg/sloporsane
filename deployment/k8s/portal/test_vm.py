import base64
import copy
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace as Record
import unittest
from unittest.mock import Mock

from kubernetes.client.exceptions import ApiException
from fastapi.testclient import TestClient

from app import create_app, PASSWORDS, NATIVE_ISSUER
from workloads import VM_POWER, VM_TRANSITION, WorkerError, Workloads


class VMWorkerTest(unittest.TestCase):
    def setUp(self):
        self.settings = {'POD_NAMESPACE': 'testing', 'RELEASE_NAME': 'test', 'DAEMON_DOMAIN': 'workers.test',
                         'DAEMON_IMAGE': 'sos:1', 'RELAY_IMAGE': 'relay', 'IMAGE_PULL_POLICY': 'IfNotPresent',
                         'PROXY_CONFIG': 'proxy', 'STORAGE_CLASS': 'csi', 'STORAGE_SIZE': '20Gi',
                         'SESSION_RECOVERY_ENABLED': 'true'}
        self.core, self.apps, self.api = Mock(), Mock(), Mock()
        self.settings = {**self.settings, 'KUBEVIRT_CONFIG': json.dumps({
            'sourcePVC': 'base', 'architecture': 'amd64', 'memory': '4Gi', 'memoryRequest': '2Gi',
            'cores': 2, 'cpuRequest': '100m'})}
        self.manager = Workloads(self.settings, self.core, self.apps, self.api)
        self.worker = self.manager.worker(NATIVE_ISSUER, 'alice')
        self.volume = Record(metadata=Record(uid='disk-id', labels=self.worker.labels, deletion_timestamp=None))
        self.core.read_namespaced_persistent_volume_claim.return_value = self.volume
        self.vm = self.worker.vm.manifest()
        self.vm['metadata']['resourceVersion'] = '12'
        self.vm['metadata']['annotations'] = {VM_TRANSITION: 'initial'}
        self.api.get_namespaced_custom_object.return_value = self.vm
        self.deployment = Record(metadata=Record(generation=1, resource_version='20', annotations={VM_POWER: 'Always'}),
                                 spec=Record(replicas=1), status=Record(observed_generation=1, replicas=1))
        self.apps.read_namespaced_deployment.return_value = self.deployment

    def apply_patch(self, name, namespace, body, **kwargs):
        self.deployment.metadata.annotations.update(body['metadata'].get('annotations', {}))
        self.deployment.spec.replicas = body['spec']['replicas']
        return self.deployment

    def stopped(self):
        self.deployment.spec.replicas = self.deployment.status.replicas = 0
        self.deployment.metadata.annotations[VM_POWER] = 'Halted'

    def test_first_boot_uses_cloned_disk_and_pinned_ssh_not_cluster_credentials(self):
        self.api.get_namespaced_custom_object.side_effect = [ApiException(status=404), self.vm]
        self.apps.read_namespaced_deployment.side_effect = [ApiException(status=404), self.deployment]
        self.worker.ensure()
        disk = self.core.create_namespaced_persistent_volume_claim.call_args.args[1]
        self.assertEqual(disk['spec']['dataSource'], {'kind': 'PersistentVolumeClaim', 'name': 'base'})
        machine = self.api.create_namespaced_custom_object.call_args.args[-1]
        guest = machine['spec']['template']['spec']
        self.assertEqual(guest['volumes'][0]['persistentVolumeClaim']['claimName'], disk['metadata']['name'])
        self.assertEqual(guest['volumes'][1]['cloudInitNoCloud']['secretRef']['name'], self.worker.vm.guest)
        self.assertEqual(guest['domain']['resources']['requests'], {'memory': '2Gi', 'cpu': '100m'})
        self.assertEqual(guest['domain']['memory']['guest'], '4Gi')
        self.assertEqual(guest['domain']['devices']['interfaces'][0]['ports'], [{'port': 22}])
        self.assertNotIn('PRIVATE KEY', str(machine))
        secret = self.core.create_namespaced_secret.call_args_list[0].args[1]['stringData']
        self.assertNotIn(secret['identity'], secret['userdata'])
        cloud = json.loads(secret['userdata'].split('\n', 1)[1])
        self.assertIn(cloud['ssh_keys']['ed25519_public'], secret['known_hosts'])
        self.assertIn('docker.io', cloud['packages'])
        installer = Path(__file__).with_name('install-desktop.sh').read_text()
        self.assertEqual(cloud['runcmd'][-2:], [['bash', '-c', installer], ['touch', '/var/lib/sos-guest-ready']])
        self.assertIn('signed-by=/etc/apt/keyrings/mozilla.asc', installer)
        self.assertIn('firefox/mozilla', installer)
        pod = self.apps.create_namespaced_deployment.call_args.args[1]['spec']['template']['spec']
        self.assertFalse(pod['automountServiceAccountToken'])
        self.assertNotIn('persistentVolumeClaim', str(pod))
        self.assertNotIn('userdata', str(pod))
        self.assertIn('bridge.py', str(pod['containers'][0]['command']))
        self.assertEqual(self.api.patch_namespaced_custom_object.call_args.args[-1]['spec']['runStrategy'], 'Always')

    def test_stopped_visit_does_not_recreate_or_start_worker(self):
        self.stopped()
        self.worker.ensure()
        self.api.patch_namespaced_custom_object.assert_not_called()
        self.core.create_namespaced_secret.assert_not_called()
        self.core.create_namespaced_persistent_volume_claim.assert_not_called()

    def test_stop_conflict_rechecks_desired_state_and_resource_version(self):
        self.apps.patch_namespaced_deployment.side_effect = self.apply_patch
        running = copy.deepcopy(self.vm)
        running['spec']['runStrategy'] = 'Always'
        updated = copy.deepcopy(running)
        updated['metadata']['resourceVersion'] = '15'
        self.api.get_namespaced_custom_object.side_effect = [running, updated]
        self.api.patch_namespaced_custom_object.side_effect = [ApiException(status=409), {}]
        self.worker.power_vm(False)
        self.assertEqual(self.deployment.spec.replicas, 0)
        patch = self.api.patch_namespaced_custom_object.call_args.args[-1]
        self.assertEqual(patch['metadata']['resourceVersion'], '15')
        self.assertEqual(patch['spec']['runStrategy'], 'Halted')

    def test_start_vm_alone_keeps_daemon_stopped(self):
        self.stopped()
        self.api.get_namespaced_custom_object.side_effect = [self.vm, ApiException(status=404), self.vm]
        self.apps.patch_namespaced_deployment.side_effect = self.apply_patch
        self.worker.power_vm(True)
        self.assertEqual(self.deployment.spec.replicas, 0)
        self.assertEqual(self.api.patch_namespaced_custom_object.call_args.args[-1]['spec']['runStrategy'], 'Always')

    def test_daemon_cycle_does_not_change_vm_or_disk_and_terminal_works_while_stopped(self):
        self.vm['spec']['runStrategy'] = 'Always'
        self.vm['status'] = {'ready': True}
        self.apps.patch_namespaced_deployment.side_effect = self.apply_patch
        self.worker.scale(False)
        self.assertEqual(self.deployment.spec.replicas, 0)
        self.deployment.status.replicas = 0
        self.worker.ensure()
        self.core.read_namespaced_secret.return_value = Record(metadata=Record(labels=self.worker.vm.guest_labels),
            data={'identity': base64.b64encode(b'client'), 'known_hosts': base64.b64encode(b'pinned')})
        self.assertEqual(self.worker.terminal_keys(), (b'client', b'pinned'))
        with self.assertRaises(WorkerError):
            self.worker.delete_volume()
        self.worker.scale(True)
        self.assertEqual(self.deployment.spec.replicas, 1)
        self.api.patch_namespaced_custom_object.assert_not_called()
        self.core.create_namespaced_persistent_volume_claim.assert_not_called()
        self.core.delete_namespaced_persistent_volume_claim.assert_not_called()

    def test_offline_vm_blocks_daemon_and_terminal(self):
        self.stopped()
        self.api.get_namespaced_custom_object.side_effect = [self.vm, ApiException(status=404)] * 2
        with self.assertRaises(WorkerError):
            self.worker.scale(True)
        with self.assertRaises(WorkerError):
            self.worker.terminal_keys()
        self.apps.patch_namespaced_deployment.assert_not_called()
        self.core.read_namespaced_secret.assert_not_called()

    def test_deletion_requires_stopped_vm_and_no_live_instance(self):
        self.stopped()
        self.core.list_namespaced_pod.return_value.items = []
        with self.assertRaises(WorkerError):
            self.worker.delete_volume()
        self.core.delete_namespaced_persistent_volume_claim.assert_not_called()
        self.api.get_namespaced_custom_object.side_effect = [self.vm, ApiException(status=404)]
        self.apps.patch_namespaced_deployment.return_value = self.deployment
        self.worker.delete_volume()
        self.assertEqual(self.core.delete_namespaced_persistent_volume_claim.call_args.kwargs['body'],
                         {'preconditions': {'uid': 'disk-id'}})

    def test_reject_foreign_vm(self):
        self.vm['metadata']['labels'] = {'sos.dev/worker': 'other'}
        with self.assertRaises(WorkerError):
            self.worker.ensure()
        self.api.patch_namespaced_custom_object.assert_not_called()

    def test_api_distinguishes_running_vm_from_stopped_daemon_and_protects_power(self):
        url = 'https://portal.example.test'
        with tempfile.TemporaryDirectory() as directory:
            accounts = Path(directory) / 'accounts.json'
            accounts.write_text(json.dumps({'alice': PASSWORDS.hash('test')}))
            self.settings.update(PORTAL_URL=url, SESSION_KEY='s' * 32, LOCAL_ACCOUNTS_FILE=str(accounts))
            client = TestClient(create_app(self.settings, self.manager), base_url=url)
        self.vm['spec']['runStrategy'] = 'Always'
        self.vm['status'] = {'ready': True}
        self.deployment.spec.replicas = self.deployment.status.replicas = 0
        self.deployment.spec.template = Record(spec=Record(containers=[Record(name='daemon', image='sos:1')]))
        self.volume.status = Record(capacity={'storage': '20Gi'})
        self.core.read_namespaced_secret.return_value = Record(data={'tokens': 'e30='})
        self.api.list_namespaced_custom_object.return_value = {'items': [{'containers': [
            {'name': 'compute', 'usage': {'memory': '330Mi'}}]}]}
        self.apps.patch_namespaced_deployment.side_effect = self.apply_patch
        self.assertEqual(client.post('/actions/stop-vm', data={'csrf': 'x'}).status_code, 401)
        self.assertEqual(client.post('/api/auth/login', headers={'Origin': url},
                                     data={'username': 'alice', 'password': 'test'}).status_code, 204)
        page = client.get('/api/daemon').json()
        self.assertEqual((page['vm_status'], page['status'], page['memory_used']), ('Ready', 'Stopped', '330Mi'))
        for action in ('start-vm', 'stop-vm'):
            self.assertEqual(client.post('/actions/' + action, data={'csrf': 'invalid'}).status_code, 403)
        self.api.patch_namespaced_custom_object.assert_not_called()
        self.assertEqual(client.post('/actions/stop-vm', data={'csrf': page['csrf']}).status_code, 204)
        self.assertEqual(self.api.patch_namespaced_custom_object.call_args.args[-1]['spec']['runStrategy'], 'Halted')

    def test_web_bridge_retains_shared_socket_without_exposing_ssh_key(self):
        self.settings['WEB_IMAGE'] = 'web'
        pod = self.worker.deployment({})['spec']['template']['spec']
        bridge, relay, web = pod['containers']
        self.assertIn('SOS_MANAGED_SOCKET', str(bridge['env']))
        self.assertNotIn('ssh', str([relay, web]))
        self.assertEqual(bridge['readinessProbe']['exec']['command'], ['test', '-f', '/tmp/guest-ready'])
