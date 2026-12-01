import base64
import hashlib
import json
import secrets

from kubernetes import client, config
from kubernetes.client.exceptions import ApiException


REQUEST_TIMEOUT = 10
MAX_TOKENS = 64


class Workloads:
    def __init__(self, settings, core, apps):
        self.settings = settings
        self.core = core
        self.apps = apps

    @classmethod
    def in_cluster(cls, settings):
        config.load_incluster_config()
        return cls(settings, client.CoreV1Api(), client.AppsV1Api())

    def worker(self, issuer, subject):
        identity = '\0'.join((self.settings['RELEASE_NAME'], issuer, subject))
        return Worker(self, 'u-' + hashlib.sha256(identity.encode()).hexdigest()[:24])


class Worker:
    def __init__(self, manager, name):
        self.manager = manager
        self.name = name
        self.settings = manager.settings
        self.namespace = self.settings['POD_NAMESPACE']
        self.labels = {'app.kubernetes.io/instance': self.settings['RELEASE_NAME'],
                       'app.kubernetes.io/component': 'daemon', 'sos.dev/worker': name}
        port = self.settings.get('PUBLIC_PORT', '443')
        authority = f'{name}.{self.settings["DAEMON_DOMAIN"]}'
        self.endpoint = 'wss://' + authority + (f':{port}' if port != '443' else '') + '/sos'

    def ensure(self):
        core, apps = self.manager.core, self.manager.apps
        name = self.name
        try:
            apps.read_namespaced_deployment(name, self.namespace, _request_timeout=REQUEST_TIMEOUT)
            return
        except ApiException as error:
            if error.status != 404:
                raise
        metadata = {'name': name, 'labels': self.labels}
        claim = {'accessModes': ['ReadWriteOnce'], 'resources': {'requests': {'storage': self.settings['STORAGE_SIZE']}}}
        if self.settings['STORAGE_CLASS']:
            claim['storageClassName'] = self.settings['STORAGE_CLASS']
        self._create(core.create_namespaced_persistent_volume_claim, {'metadata': metadata, 'spec': claim})
        self._create(core.create_namespaced_secret, {'metadata': metadata, 'type': 'Opaque',
                                                    'stringData': {'digests': '', 'tokens': '{}'}})
        self._create(core.create_namespaced_service, {'metadata': metadata, 'spec': {
            'selector': self.labels, 'ports': [{'port': 8080, 'targetPort': 'websocket'}]}})
        self._create(apps.create_namespaced_deployment, self.deployment(metadata))

    def _create(self, operation, body):
        try:
            operation(self.namespace, body, _request_timeout=REQUEST_TIMEOUT)
        except ApiException as error:
            if error.status != 409:
                raise

    def deployment(self, metadata):
        sandbox = {'allowPrivilegeEscalation': False, 'readOnlyRootFilesystem': True,
                   'capabilities': {'drop': ['ALL']}}
        relay_mounts = [{'name': 'config', 'mountPath': '/etc/nginx/nginx.conf', 'subPath': 'relay.conf', 'readOnly': True},
                        {'name': 'relay-tmp', 'mountPath': '/tmp'}]
        return {'metadata': metadata, 'spec': {'replicas': 1, 'strategy': {'type': 'Recreate'},
            'selector': {'matchLabels': self.labels}, 'template': {'metadata': {'labels': self.labels}, 'spec': {
                'automountServiceAccountToken': False, 'enableServiceLinks': False, 'terminationGracePeriodSeconds': 30,
                'securityContext': {'runAsNonRoot': True, 'runAsUser': 10001, 'runAsGroup': 10001, 'fsGroup': 10001,
                                    'seccompProfile': {'type': 'RuntimeDefault'}},
                'containers': [
                    {'name': 'daemon', 'image': self.settings['DAEMON_IMAGE'], 'imagePullPolicy': self.settings['IMAGE_PULL_POLICY'],
                     'securityContext': sandbox, 'resources': json.loads(self.settings['DAEMON_RESOURCES']),
                     'volumeMounts': [{'name': 'data', 'mountPath': '/data'}, {'name': 'tmp', 'mountPath': '/tmp'},
                                      {'name': 'digests', 'mountPath': '/var/run/sos-tokens', 'readOnly': True}],
                     'readinessProbe': {'exec': {'command': ['test', '-S', '/tmp/sosd.sock']}, 'periodSeconds': 2}},
                    {'name': 'relay', 'image': self.settings['RELAY_IMAGE'], 'imagePullPolicy': self.settings['IMAGE_PULL_POLICY'],
                     'command': ['nginx', '-g', 'daemon off;'], 'securityContext': sandbox,
                     'resources': {'requests': {'cpu': '10m', 'memory': '16Mi'},
                                   'limits': {'cpu': '200m', 'memory': '64Mi'}},
                     'ports': [{'name': 'websocket', 'containerPort': 8080}], 'volumeMounts': relay_mounts,
                     'readinessProbe': {'tcpSocket': {'port': 'websocket'}, 'periodSeconds': 2}},
                ],
                'volumes': [{'name': 'data', 'persistentVolumeClaim': {'claimName': self.name}},
                            {'name': 'digests', 'secret': {'secretName': self.name, 'items': [{'key': 'digests', 'path': 'digests'}]}},
                            {'name': 'config', 'configMap': {'name': self.settings['PROXY_CONFIG']}},
                            {'name': 'tmp', 'emptyDir': {'sizeLimit': '256Mi'}},
                            {'name': 'relay-tmp', 'emptyDir': {'sizeLimit': '32Mi'}}],
            }}}}

    def scale(self, running):
        self.manager.apps.patch_namespaced_deployment_scale(
            self.name, self.namespace, {'spec': {'replicas': int(running)}}, _request_timeout=REQUEST_TIMEOUT)

    def status(self):
        deployment = self.manager.apps.read_namespaced_deployment(self.name, self.namespace, _request_timeout=REQUEST_TIMEOUT)
        status = deployment.status
        if deployment.spec.replicas == 0:
            return 'Stopping' if status and status.replicas else 'Stopped'
        if status:
            if status.available_replicas:
                return 'Ready'
            if any((condition.type == 'ReplicaFailure' and condition.status == 'True') or
                   condition.reason == 'ProgressDeadlineExceeded' for condition in status.conditions or []):
                return 'Error'
        return 'Starting'

    def _read_tokens(self):
        secret = self.manager.core.read_namespaced_secret(self.name, self.namespace, _request_timeout=REQUEST_TIMEOUT)
        return secret, json.loads(base64.b64decode(secret.data['tokens']))

    def tokens(self):
        _, tokens = self._read_tokens()
        return [(key, value['name']) for key, value in tokens.items()]

    def issue(self, name):
        token = secrets.token_hex(32)
        key = secrets.token_hex(12)
        digest = hashlib.sha256(token.encode()).hexdigest()

        def add(tokens):
            if len(tokens) >= MAX_TOKENS:
                raise ApiException(status=409, reason='Token limit reached')
            tokens[key] = {'name': name, 'digest': digest}

        self._update_tokens(add)
        return token

    def revoke(self, key):
        self._update_tokens(lambda tokens: tokens.pop(key, None))

    def _update_tokens(self, update):
        for _ in range(5):
            secret, tokens = self._read_tokens()
            update(tokens)
            digest_file = ''.join(value['digest'] + '\n' for value in tokens.values())
            secret.data = {key: base64.b64encode(value.encode()).decode() for key, value in
                           {'digests': digest_file, 'tokens': json.dumps(tokens)}.items()}
            try:
                self.manager.core.replace_namespaced_secret(self.name, self.namespace, secret, _request_timeout=REQUEST_TIMEOUT)
                return
            except ApiException as error:
                if error.status != 409:
                    raise
        raise ApiException(status=409, reason='Token store changed concurrently')
