"""KubeVirt runs the user's OS. The worker Deployment only bridges its private SSH service."""
import base64
import json

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from kubernetes.client.exceptions import ApiException

REQUEST_TIMEOUT = 10
VM_POWER = 'sos.dev/vm-power'
VM_TRANSITION = 'sos.dev/vm-transition'


class WorkerError(ApiException):
    pass


def key_pair():
    key = Ed25519PrivateKey.generate()
    return (key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.OpenSSH,
                              serialization.NoEncryption()).decode(),
            key.public_key().public_bytes(serialization.Encoding.OpenSSH, serialization.PublicFormat.OpenSSH).decode())


def ssh_identity():
    host, host_public = key_pair()
    client, client_public = key_pair()
    # Only userdata goes to the guest. The SSH clients keep the private identity.
    config = {
        'ssh_keys': {'ed25519_private': host, 'ed25519_public': host_public},
        'ssh_pwauth': False, 'disable_root': True,
        'users': [{'name': 'sos', 'uid': 10001, 'homedir': '/data/home', 'shell': '/bin/bash',
                   'lock_passwd': True, 'sudo': 'ALL=(ALL) NOPASSWD:ALL',
                   'ssh_authorized_keys': [client_public]}],
        'package_update': True,
        'packages': ['ca-certificates', 'git', 'libcurl4t64', 'libpsl5t64', 'libssl3t64', 'libstdc++6',
                     'libxml2', 'python3-venv', 'ripgrep', 'docker.io', 'docker-compose-v2'],
        'runcmd': ['set -e', ['install', '-d', '-o', 'sos', '-g', 'sos', '/data/workspace'],
                   ['usermod', '-aG', 'docker', 'sos'], ['systemctl', 'enable', '--now', 'docker'],
                   ['docker', 'compose', 'version'],
                   # No display manager or graphical login at boot. Agents start private sessions on demand.
                   ['env', 'DEBIAN_FRONTEND=noninteractive', 'apt-get', 'install', '-y', '--no-install-recommends',
                    'tigervnc-standalone-server', 'xauth', 'dbus-x11', 'xfce4-session', 'xfwm4', 'xfce4-panel',
                    'xfdesktop4', 'xfce4-terminal', 'fonts-dejavu-core', 'libxcb-xtest0', 'libxkbcommon0', 'libpng16-16t64'],
                   ['touch', '/var/lib/sos-guest-ready']],
    }
    return {'userdata': '#cloud-config\n' + json.dumps(config), 'identity': client,
            'known_hosts': 'sos-guest ' + host_public + '\n'}


class Machine:
    def __init__(self, manager, name):
        self.manager = manager
        self.name = name
        self.namespace = manager.settings['POD_NAMESPACE']
        self.config = json.loads(manager.settings['KUBEVIRT_CONFIG'])
        self.guest = name + '-vm'
        self.guest_labels = {'sos.dev/guest': manager.settings['RELEASE_NAME'], 'sos.dev/worker': name}
        self.api = manager.custom
        self.resource = ('kubevirt.io', 'v1', self.namespace, 'virtualmachines')

    def manifest(self):
        config = self.config
        domain = {
            'cpu': {'cores': int(config['cores'])},
            'memory': {'guest': config['memory']},
            'resources': {'requests': {'cpu': config['cpuRequest'],
                                       'memory': config.get('memoryRequest') or config['memory']}},
            'devices': {'autoattachGraphicsDevice': False,
                        'interfaces': [{'name': 'default', 'masquerade': {}, 'ports': [{'port': 22}]}],
                        'disks': [{'name': name, 'disk': {'bus': 'virtio'}} for name in ('root', 'seed')]},
        }
        spec = {'domain': domain, 'nodeSelector': {'kubernetes.io/arch': config['architecture']},
                'readinessProbe': {'tcpSocket': {'port': 22}, 'periodSeconds': 5},
                'networks': [{'name': 'default', 'pod': {}}],
                'volumes': [{'name': 'root', 'persistentVolumeClaim': {'claimName': self.name}},
                            {'name': 'seed', 'cloudInitNoCloud': {'secretRef': {'name': self.guest}}}]}
        return {'apiVersion': 'kubevirt.io/v1', 'kind': 'VirtualMachine',
                'metadata': {'name': self.guest, 'labels': self.guest_labels},
                'spec': {'runStrategy': 'Halted', 'template': {'metadata': {'labels': self.guest_labels}, 'spec': spec}}}

    def read(self):
        vm = self.api.get_namespaced_custom_object(*self.resource, self.guest, _request_timeout=REQUEST_TIMEOUT)
        if not self.guest_labels.items() <= vm['metadata'].get('labels', {}).items():
            raise WorkerError(status=409, reason='The VM is not owned by this worker.')
        return vm

    def ensure(self, create):
        try:
            self.read()
        except ApiException as error:
            if error.status != 404:
                raise
            metadata = {'name': self.guest, 'labels': self.guest_labels}
            core = self.manager.core
            create(core.create_namespaced_secret, {'metadata': metadata, 'immutable': True,
                                                   'stringData': ssh_identity()})
            create(core.create_namespaced_service, {'metadata': metadata, 'spec': {
                'selector': self.guest_labels, 'ports': [{'port': 22}]}})
            try:
                self.api.create_namespaced_custom_object(*self.resource, self.manifest(), _request_timeout=REQUEST_TIMEOUT)
            except ApiException as conflict:
                if conflict.status == 404:
                    raise WorkerError(status=503, reason='The KubeVirt v1 API is unavailable. Check the cluster installation.') from None
                if conflict.status != 409:
                    raise
                self.read()

    def sync_power(self, read_deployment):
        # VM intent and daemon replicas change atomically on the Deployment.
        # Read it after the VM version to fence concurrent portal actions.
        for _ in range(4):
            vm = self.read()
            deployment = read_deployment()
            desired = deployment.metadata.annotations[VM_POWER]
            transition = deployment.metadata.annotations.get(VM_TRANSITION, 'initial')
            # Even a Stop overtaking a not-yet-applied Start must change the VM
            # resource version, so that the stale Start cannot resurrect it.
            if (vm['spec']['runStrategy'] == desired and
                    vm['metadata'].get('annotations', {}).get(VM_TRANSITION) == transition):
                return
            patch = {'metadata': {'resourceVersion': vm['metadata']['resourceVersion'],
                                  'annotations': {VM_TRANSITION: transition}},
                     'spec': {'runStrategy': desired}}
            try:
                self.api.patch_namespaced_custom_object(*self.resource, self.guest, patch,
                                                        _request_timeout=REQUEST_TIMEOUT)
                return
            except ApiException as error:
                if error.status != 409:
                    raise
        raise WorkerError(status=409, reason='VM power changed concurrently. Refresh and retry.')

    def status(self, deployment, vm=None):
        vm = vm or self.read()
        status = vm.get('status', {})
        if deployment.metadata.annotations[VM_POWER] == 'Always':
            if vm['spec']['runStrategy'] != 'Always':
                return 'Starting'
            if status.get('ready'):
                return 'Ready'
            if status.get('printableStatus') in ('CrashLoopBackOff', 'ErrorUnschedulable', 'ErrImagePull',
                                                 'ImagePullBackOff', 'ErrorPvcNotFound', 'DataVolumeError'):
                return 'Error'
            return 'Starting'
        if (vm['spec']['runStrategy'] != 'Halted' or status.get('created') or
                vm['metadata'].get('annotations', {}).get(VM_TRANSITION) != deployment.metadata.annotations.get(VM_TRANSITION, 'initial')):
            return 'Stopping'
        try:
            self.api.get_namespaced_custom_object('kubevirt.io', 'v1', self.namespace, 'virtualmachineinstances',
                                                  self.guest, _request_timeout=REQUEST_TIMEOUT)
        except ApiException as error:
            if error.status == 404:
                return 'Stopped'
            raise
        return 'Stopping'

    def terminal_keys(self, deployment):
        if self.status(deployment) != 'Ready':
            raise WorkerError(status=409, reason='The VM must be running to open a terminal.')
        secret = self.manager.core.read_namespaced_secret(self.guest, self.namespace, _request_timeout=REQUEST_TIMEOUT)
        if not self.guest_labels.items() <= (secret.metadata.labels or {}).items():
            raise WorkerError(status=409, reason='The SSH identity does not belong to this VM.')
        return base64.b64decode(secret.data['identity']), base64.b64decode(secret.data['known_hosts'])
