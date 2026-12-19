import base64
from datetime import datetime
import hashlib
import hmac
import json
import re
import secrets
import time
from webapp import issue_worker_certificate
from vm import Machine, REQUEST_TIMEOUT, VM_POWER, VM_TRANSITION, WorkerError

from kubernetes import client, config
from kubernetes.client.exceptions import ApiException
from urllib3.exceptions import HTTPError


MAX_TOKENS = 64
MOBILE_LIFETIME = 30 * 86400
RESET = 'sos.dev/reset-volume-uid'
LOG_LINES = 200
LOG_BYTES = 64 * 1024

# Only return known daemon events. Exception text, child output and paths can contain private data.
LOG_EVENTS = {
    '[sosd] Listening on ': ('info', 'Listening on the local socket'),
    '[sosd] WebSocket listener on ': ('info', 'WebSocket listener started'),
    '[sosd] WebSocket listener failed to accept a connection': ('error', 'WebSocket listener failed to accept a connection'),
    '[sosd] Shutting down server': ('info', 'Shutting down server'),
    '[sosd] Integration heartbeat timed out': ('warning', 'Integration heartbeat timed out'),
    '[sosd] Client read error:': ('warning', 'Client read error'),
    '[sosd] Could not prepare review context:': ('warning', 'Could not prepare review context'),
    '[sosd] MCP restore notification failed:': ('warning', 'MCP restore notification failed'),
    'Cannot refresh session info cache:': ('warning', 'Cannot refresh session info cache'),
    'Cannot finalize undo snapshot:': ('error', 'Cannot finalize undo snapshot'),
    '[sosd] Resumed integration:': ('error', 'Resumed integration failed'),
    '[sosd] Session save failed:': ('error', 'Session save failed'),
}


def daemon_events(text):
    entries = []
    for line in text.splitlines()[-LOG_LINES:]:
        stamp, _, message = line.partition(' ')
        try:
            timestamp = datetime.fromisoformat(stamp)
        except ValueError:
            continue
        if not timestamp.tzinfo:
            continue
        if match := re.fullmatch(r'\[sosd\] (New connection #[0-9]{1,20}|Connection #[0-9]{1,20} closed)', message):
            level, label = 'info', match[1]
        elif match := re.match(r'\[sosd\] (Connection #[0-9]{1,20}):', message):
            level, label = 'error', f'{match[1]} failed'
        else:
            event = next((value for prefix, value in LOG_EVENTS.items() if message.startswith(prefix)), None)
            if not event:
                continue
            level, label = event
        entries.append({'timestamp': timestamp, 'level': level, 'message': label})
    return entries


class Workloads:
    def __init__(self, settings, core, apps, custom=None):
        self.settings = settings
        self.core = core
        self.apps = apps
        self.custom = custom

    @classmethod
    def in_cluster(cls, settings):
        config.load_incluster_config()
        custom = client.CustomObjectsApi()
        try:
            custom.get_api_resources('kubevirt.io', 'v1', _request_timeout=REQUEST_TIMEOUT)
        except ApiException as error:
            raise RuntimeError('The portal requires the KubeVirt v1 API. Check the cluster installation.') from error
        return cls(settings, client.CoreV1Api(), client.AppsV1Api(), custom)

    def worker(self, issuer, subject):
        # Never interpret a legacy pod data volume as a VM boot disk.
        identity = '\0'.join(('kubevirt', self.settings['RELEASE_NAME'], issuer, subject))
        return Worker(self, 'u-' + hashlib.sha256(identity.encode()).hexdigest()[:24])


class Worker:
    def __init__(self, manager, name):
        self.manager = manager
        self.name = name
        self.settings = manager.settings
        self.vm = Machine(manager, name)
        self.namespace = self.settings['POD_NAMESPACE']
        self.labels = {'app.kubernetes.io/instance': self.settings['RELEASE_NAME'],
                       'app.kubernetes.io/component': 'daemon', 'sos.dev/worker': name}
        port = self.settings.get('PUBLIC_PORT', '443')
        authority = f'{name}.{self.settings["DAEMON_DOMAIN"]}'
        self.endpoint = 'wss://' + authority + (f':{port}' if port != '443' else '') + '/sos'

    def ensure(self):
        self.vm.ensure(self._create)
        self._ensure_bridge()
        self.vm.sync_power(self._read_deployment)

    def _ensure_bridge(self):
        core, apps = self.manager.core, self.manager.apps
        name = self.name
        try:
            apps.read_namespaced_deployment(name, self.namespace, _request_timeout=REQUEST_TIMEOUT)
            return
        except ApiException as error:
            if error.status != 404:
                raise
        metadata = {'name': name, 'labels': self.labels}
        self._ensure_volume()
        self._create(core.create_namespaced_secret, {'metadata': metadata, 'type': 'Opaque',
                                                    'stringData': {'digests': '', 'tokens': '{}'}})
        self._create(core.create_namespaced_service, {'metadata': metadata, 'spec': {
            'selector': self.labels, 'ports': [{'port': 8080, 'targetPort': 'websocket'}]}})
        if self.settings.get('WEB_IMAGE'):
            self._ensure_web()
        self._create(apps.create_namespaced_deployment, self.deployment({**metadata, 'annotations': {VM_POWER: 'Always'}}))

    @property
    def web_host(self):
        return f'{self.name}-web.{self.namespace}.svc.{self.settings["CLUSTER_DOMAIN"]}'

    def _ensure_web(self):
        core = self.manager.core
        metadata = {'name': f'{self.name}-web', 'labels': self.labels}
        try:
            existing = core.read_namespaced_secret(metadata['name'], self.namespace, _request_timeout=REQUEST_TIMEOUT)
            if any((existing.metadata.labels or {}).get(key) != value for key, value in self.labels.items()):
                raise WorkerError(status=409, reason='The web certificate is not owned by this daemon.')
        except ApiException as error:
            if error.status != 404:
                raise
            self._create(core.create_namespaced_secret, {'metadata': metadata, 'type': 'Opaque',
                                                        'stringData': issue_worker_certificate(self.web_host)})
        self._create(core.create_namespaced_service, {'metadata': metadata, 'spec': {'selector': self.labels,
            'ports': [{'port': 8444, 'targetPort': 'managed-web'}]}})

    def web_status(self):
        try:
            deployment = self._read_deployment()
        except ApiException as error:
            if error.status != 404:
                raise
            return 'Start your daemon from Overview first.'
        status = self._status(deployment)
        if status != 'Ready':
            return f'Daemon status: {status}.'
        if not any(item.name == 'web' for item in deployment.spec.template.spec.containers):
            return 'Stop and start your daemon from Overview to enable the web app.'
        return 'Ready'

    def _ensure_volume(self):
        claim = {'accessModes': ['ReadWriteOnce'], 'resources': {'requests': {'storage': self.settings['STORAGE_SIZE']}}}
        claim['dataSource'] = {'kind': 'PersistentVolumeClaim', 'name': self.vm.config['sourcePVC']}
        if self.settings['STORAGE_CLASS']:
            claim['storageClassName'] = self.settings['STORAGE_CLASS']
        self._create(self.manager.core.create_namespaced_persistent_volume_claim,
                     {'metadata': {'name': self.name, 'labels': self.labels}, 'spec': claim})
        volume = self._volume()
        if not volume or volume.metadata.deletion_timestamp:
            raise WorkerError(status=409, reason='Wait for the VM disk to become available.')

    def _volume(self):
        try:
            volume = self.manager.core.read_namespaced_persistent_volume_claim(
                self.name, self.namespace, _request_timeout=REQUEST_TIMEOUT)
        except ApiException as error:
            if error.status == 404:
                return None
            raise
        if any((volume.metadata.labels or {}).get(key) != value for key, value in self.labels.items()):
            raise WorkerError(status=409, reason='The volume is not owned by this daemon.')
        return volume

    def _create(self, operation, body):
        try:
            operation(self.namespace, body, _request_timeout=REQUEST_TIMEOUT)
        except ApiException as error:
            if error.status != 409:
                raise

    def _recovery_env(self):
        # A pod replacement keeps the Deployment template. Only an explicit
        # Start after Stop gets a fresh epoch, even if the old pod was killed.
        enabled = self.settings.get('SESSION_RECOVERY_ENABLED') == 'true'
        return {'name': 'SOS_SESSION_RECOVERY_EPOCH', 'value': secrets.token_hex(16) if enabled else ''}

    def deployment(self, metadata):
        sandbox = {'allowPrivilegeEscalation': False, 'readOnlyRootFilesystem': True,
                   'capabilities': {'drop': ['ALL']}}
        relay_mounts = [{'name': 'config', 'mountPath': '/etc/nginx/nginx.conf', 'subPath': 'relay.conf', 'readOnly': True},
                        {'name': 'relay-tmp', 'mountPath': '/tmp'}]
        deployment = {'metadata': metadata, 'spec': {'replicas': 1, 'strategy': {'type': 'Recreate'},
            'selector': {'matchLabels': self.labels}, 'template': {'metadata': {'labels': self.labels}, 'spec': {
                'automountServiceAccountToken': False, 'enableServiceLinks': False, 'terminationGracePeriodSeconds': 30,
                'nodeSelector': {'kubernetes.io/arch': self.vm.config['architecture']},
                'securityContext': {'runAsNonRoot': True, 'runAsUser': 10001, 'runAsGroup': 10001, 'fsGroup': 10001,
                                    'seccompProfile': {'type': 'RuntimeDefault'}},
                'containers': [
                    {'name': 'daemon', 'image': self.settings['DAEMON_IMAGE'], 'imagePullPolicy': self.settings['IMAGE_PULL_POLICY'],
                     'command': ['python3', '/usr/local/lib/sos/bridge.py'],
                     'env': [self._recovery_env(), {'name': 'SOS_GUEST', 'value': self.vm.guest}],
                     'securityContext': sandbox, 'resources': {'requests': {'cpu': '10m', 'memory': '32Mi'},
                                                             'limits': {'cpu': '500m', 'memory': '128Mi'}},
                     'volumeMounts': [{'name': 'ssh', 'mountPath': '/run/sos-ssh', 'readOnly': True},
                                      {'name': 'tmp', 'mountPath': '/tmp'},
                                       {'name': 'digests', 'mountPath': '/var/run/sos-tokens', 'readOnly': True}],
                     'readinessProbe': {'exec': {'command': ['test', '-f', '/tmp/guest-ready']}, 'periodSeconds': 2}},
                    {'name': 'relay', 'image': self.settings['RELAY_IMAGE'], 'imagePullPolicy': self.settings['IMAGE_PULL_POLICY'],
                     'command': ['nginx', '-g', 'daemon off;'], 'securityContext': sandbox,
                     'resources': {'requests': {'cpu': '10m', 'memory': '16Mi'},
                                   'limits': {'cpu': '200m', 'memory': '64Mi'}},
                     'ports': [{'name': 'websocket', 'containerPort': 8080}], 'volumeMounts': relay_mounts,
                     'readinessProbe': {'tcpSocket': {'port': 'websocket'}, 'periodSeconds': 2}},
                ],
                'volumes': [{'name': 'ssh', 'secret': {'secretName': self.vm.guest, 'defaultMode': 0o440,
                             'items': [{'key': key, 'path': key} for key in ('identity', 'known_hosts')]}},
                            {'name': 'digests', 'secret': {'secretName': self.name, 'items': [{'key': 'digests', 'path': 'digests'}]}},
                            {'name': 'config', 'configMap': {'name': self.settings['PROXY_CONFIG']}},
                            {'name': 'tmp', 'emptyDir': {'sizeLimit': '256Mi'}},
                            {'name': 'relay-tmp', 'emptyDir': {'sizeLimit': '32Mi'}}],
            }}}}
        if self.settings.get('WEB_IMAGE'):
            self._configure_web(deployment['spec']['template']['spec'])
        return deployment

    def _configure_web(self, pod):
        sandbox = {'allowPrivilegeEscalation': False, 'readOnlyRootFilesystem': True, 'capabilities': {'drop': ['ALL']}}
        daemon, relay = pod['containers'][:2]
        socket_mount = {'name': 'web-socket', 'mountPath': '/run/sos-daemon'}
        daemon['env'].append({'name': 'SOS_MANAGED_SOCKET', 'value': '/run/sos-daemon/sosd.sock'})
        daemon['volumeMounts'].append(socket_mount)
        relay['volumeMounts'].extend([
            {'name': 'config', 'mountPath': '/etc/nginx/conf.d/sos-web.conf', 'subPath': 'managed-web.conf', 'readOnly': True},
            {'name': 'web-tls', 'mountPath': '/run/sos-worker-tls', 'readOnly': True}])
        relay['ports'].append({'name': 'managed-web', 'containerPort': 8444})
        pod['volumes'].extend([{'name': 'web-socket', 'emptyDir': {'sizeLimit': '1Mi'}},
                               {'name': 'web-tls', 'secret': {'secretName': f'{self.name}-web', 'defaultMode': 0o440}}])
        pod['containers'].append({'name': 'web', 'image': self.settings['WEB_IMAGE'],
            'imagePullPolicy': self.settings['IMAGE_PULL_POLICY'], 'securityContext': sandbox,
            'args': ['serve-managed', '--socket', '/run/sos-daemon/sosd.sock'],
            'volumeMounts': [dict(socket_mount, readOnly=True)],
            'resources': {'requests': {'cpu': '20m', 'memory': '32Mi'}, 'limits': {'cpu': '500m', 'memory': '256Mi'}}})

    def power_vm(self, running):
        deployment = self._read_deployment()
        self._check_reset(deployment)
        if running:
            if self.vm.status(deployment) != 'Stopped' or self._status(deployment) != 'Stopped':
                raise WorkerError(status=409, reason='Wait for the VM and daemon to stop before starting the VM.')
            self._ensure_volume()
        self._patch(deployment, annotations={VM_POWER: 'Always' if running else 'Halted',
                                             VM_TRANSITION: secrets.token_hex(8)}, spec={'replicas': 0})
        self.vm.sync_power(self._read_deployment)

    def scale(self, running):
        deployment = self._read_deployment()
        self._check_reset(deployment)
        if running and self.vm.status(deployment) != 'Ready':
            raise WorkerError(status=409, reason='Start the VM and wait for it to be running before starting the daemon.')
        spec = {'replicas': int(running)}
        if running and self.settings.get('WEB_IMAGE') and self._status(deployment) == 'Stopped':
            self._ensure_web()
            template = self.deployment({'labels': self.labels})['spec']['template']
            template['spec']['containers'][0]['image'] = next(c.image for c in deployment.spec.template.spec.containers if c.name == 'daemon')
            spec['template'] = template
        elif running and not deployment.spec.replicas:
            spec['template'] = {'spec': {'containers': [{'name': 'daemon', 'env': [self._recovery_env()]}]}}
        self._patch(deployment, spec=spec)

    def _read_deployment(self):
        return self.manager.apps.read_namespaced_deployment(self.name, self.namespace, _request_timeout=REQUEST_TIMEOUT)

    def _pods(self, timeout=REQUEST_TIMEOUT):
        return self.manager.core.list_namespaced_pod(
            self.namespace, label_selector=','.join(f'{key}={value}' for key, value in self.labels.items()),
            _request_timeout=timeout).items

    def _daemon_pod(self):
        # A crashing daemon may never be Ready. Never guess during a replacement.
        pods = [pod for pod in self._pods(timeout=2) if not pod.metadata.deletion_timestamp]
        if len(pods) != 1 or not self.labels.items() <= (pods[0].metadata.labels or {}).items():
            return None
        return pods[0]

    def _runtime(self):
        try:
            pod = self._daemon_pod()
        except (ApiException, HTTPError):
            return None
        if not pod or not pod.status:
            return None
        daemon = next((item for item in pod.status.container_statuses or [] if item.name == 'daemon'), None)
        if not daemon:
            return None
        running = daemon.state and daemon.state.running
        last = daemon.last_state and daemon.last_state.terminated
        return {'started_at': running.started_at if running else None, 'restart_count': daemon.restart_count,
                'last_exit': {'finished_at': last.finished_at, 'reason': last.reason or 'Unknown',
                              'exit_code': last.exit_code} if last else None}

    def logs(self, previous):
        try:
            pod = self._daemon_pod()
            if not pod:
                raise WorkerError(status=409, reason='No daemon pod is available yet.')
            text = self.manager.core.read_namespaced_pod_log(
                pod.metadata.name, self.namespace, container='daemon', previous=previous,
                timestamps=True, tail_lines=LOG_LINES, limit_bytes=LOG_BYTES, _request_timeout=5)
        except ApiException as error:
            if error.status in (400, 404):
                reason = 'No previous logs are available for this pod.' if previous else 'Current logs are not available yet.'
                raise WorkerError(status=409, reason=reason) from None
            raise
        except (HTTPError, UnicodeDecodeError):
            raise WorkerError(status=503, reason='Could not read daemon logs. Try again shortly.') from None
        return daemon_events(text or '')

    def terminal_keys(self):
        deployment = self._read_deployment()
        self._check_reset(deployment)
        return self.vm.terminal_keys(deployment)

    def _patch(self, deployment, *, annotations=None, spec=None):
        metadata = {'resourceVersion': deployment.metadata.resource_version}
        if annotations is not None:
            metadata['annotations'] = annotations
        body = {'metadata': metadata}
        if spec is not None:
            body['spec'] = spec
        return self.manager.apps.patch_namespaced_deployment(self.name, self.namespace, body,
                                                              _request_timeout=REQUEST_TIMEOUT)

    @staticmethod
    def _check_reset(deployment):
        if (deployment.metadata.annotations or {}).get(RESET):
            raise WorkerError(status=409, reason='Finish deleting the volume before changing the daemon.')

    @staticmethod
    def _status(deployment):
        status = deployment.status
        observed = status and (status.observed_generation or 0) >= deployment.metadata.generation
        if deployment.spec.replicas == 0:
            return 'Stopped' if observed and not status.replicas else 'Stopping'
        if observed:
            if status.available_replicas and status.updated_replicas and not status.unavailable_replicas:
                return 'Ready'
            if any((condition.type == 'ReplicaFailure' and condition.status == 'True') or
                   condition.reason == 'ProgressDeadlineExceeded' for condition in status.conditions or []):
                return 'Error'
        return 'Starting'

    def details(self):
        deployment = self._read_deployment()
        daemon = next(container for container in deployment.spec.template.spec.containers
                      if container.name == 'daemon')
        machine = self.vm.read()
        vm_status = self.vm.status(deployment, machine)
        domain = machine['spec']['template']['spec']['domain']
        volume = self._volume()
        capacity = (volume.status.capacity or {}) if volume and volume.status else {}
        status = self._status(deployment)
        return {'status': status, 'vm_status': vm_status, 'image': daemon.image,
                'runtime': self._runtime() if status != 'Stopped' else None,
                'images': list(dict.fromkeys([daemon.image, *self._allowed_images()])),
                'memory_limit': domain['memory']['guest'], 'disk_capacity': capacity.get('storage'),
                'memory_used': self._memory_used() if vm_status == 'Ready' else None,
                'volume': 'Deleting' if volume and volume.metadata.deletion_timestamp else
                          'Present' if volume else 'Missing',
                'reset_pending': bool((deployment.metadata.annotations or {}).get(RESET))}

    def _memory_used(self):
        try:
            result = self.manager.custom.list_namespaced_custom_object(
                'metrics.k8s.io', 'v1beta1', self.namespace, 'pods',
                label_selector=','.join(f'{key}={value}' for key, value in self.vm.guest_labels.items()),
                _request_timeout=2)
        except (ApiException, HTTPError):
            return None
        pods = result.get('items', [])
        if len(pods) != 1:
            return None
        return next((container.get('usage', {}).get('memory') for container in pods[0].get('containers', [])
                      if container['name'] == 'compute'), None)

    def _allowed_images(self):
        return [self.settings['DAEMON_IMAGE'], *json.loads(self.settings.get('DAEMON_IMAGE_OPTIONS', '[]'))]

    def restart(self):
        deployment = self._read_deployment()
        self._check_reset(deployment)
        if not deployment.spec.replicas:
            raise WorkerError(status=409, reason='Start the daemon before restarting it.')
        self._patch(deployment, spec={'template': {'metadata': {'annotations': {'sos.dev/restart': secrets.token_hex(8)}}}})

    def change_image(self, image):
        if image not in self._allowed_images():
            raise WorkerError(status=400, reason='Choose an allowed daemon image.')
        deployment = self._read_deployment()
        self._check_reset(deployment)
        self._patch(deployment, spec={'template': {'spec': {'containers': [{'name': 'daemon', 'image': image}]}}})

    def delete_volume(self):
        deployment = self._read_deployment()
        if self._status(deployment) != 'Stopped' or self.vm.status(deployment) != 'Stopped':
            raise WorkerError(status=409, reason='Stop the VM and daemon before deleting the VM disk.')
        if self._pods():
            raise WorkerError(status=409, reason='Wait for the daemon pod to exit before deleting its volume.')
        volume = self._volume()
        uid = (deployment.metadata.annotations or {}).get(RESET)
        if not uid:
            if volume is None or volume.metadata.deletion_timestamp:
                return
            uid = volume.metadata.uid
            # Fence concurrent Start with the same Deployment resource version.
            deployment = self._patch(deployment, annotations={RESET: uid})
        if volume and volume.metadata.uid == uid and not volume.metadata.deletion_timestamp:
            try:
                self.manager.core.delete_namespaced_persistent_volume_claim(
                    self.name, self.namespace, body={'preconditions': {'uid': uid}}, _request_timeout=REQUEST_TIMEOUT)
            except ApiException as error:
                if error.status != 404:
                    raise
        self._patch(deployment, annotations={RESET: None})

    def _read_tokens(self):
        secret = self.manager.core.read_namespaced_secret(self.name, self.namespace, _request_timeout=REQUEST_TIMEOUT)
        return secret, json.loads(base64.b64decode(secret.data['tokens']))

    def tokens(self):
        _, tokens = self._read_tokens()
        return [{'id': key, 'name': value['name'], 'prefix': value.get('prefix'),
                 'expires_at': value.get('expires_at'), 'renewable': 'device_digest' in value}
                for key, value in tokens.items()]

    def issue(self, name, days=None):
        token = secrets.token_hex(32)
        key = secrets.token_hex(12)
        digest = hashlib.sha256(token.encode()).hexdigest()

        def add(tokens):
            if len(tokens) >= MAX_TOKENS:
                raise ApiException(status=409, reason='Token limit reached')
            tokens[key] = {'name': name, 'digest': digest, 'prefix': token[:6],
                           'expires_at': int(time.time()) + days * 86400 if days else None}

        self._update_tokens(add)
        return token

    def revoke(self, key):
        self._update_tokens(lambda tokens: tokens.pop(key, None))

    def pair_mobile(self, name):
        device_key = 'sosm_' + secrets.token_hex(32)
        token = self._mobile_token(device_key, enroll=name)
        return {'token': token, 'device_key': device_key}

    def _mobile_token(self, device_key, *, enroll=None, revoke=False):
        # A device occupies one revocable slot. Only the short-lived daemon
        # digest is projected into the pod, never the device credential.
        digest = hashlib.sha256(device_key.encode()).hexdigest()
        key = digest[:24]

        def verify(tokens):
            entry = tokens.get(key, {})
            if not hmac.compare_digest(entry.get('device_digest', ''), digest):
                raise WorkerError(status=401, reason='Sign in again to connect this device.')
            return entry

        def derive(expiry):
            # A lost renewal response must be retryable without another rotation
            # or storing either plaintext credential in the Secret.
            message = f'sos-mobile-daemon-v1:{self.name}:{expiry}'.encode()
            return hmac.digest(device_key.encode(), message, 'sha256').hex()

        if enroll is None and not revoke:
            entry = verify(self._read_tokens()[1])
            if entry['expires_at'] > time.time():
                return derive(entry['expires_at'])

        def update(tokens):
            # Recheck on every resource-version conflict: revocation wins over renewal.
            if enroll is not None:
                if key in tokens or len(tokens) >= MAX_TOKENS:
                    raise ApiException(status=409, reason='Token limit reached')
                entry = tokens[key] = {'name': enroll, 'device_digest': digest, 'expires_at': 0}
            else:
                entry = verify(tokens)
            if revoke:
                del tokens[key]
                return None
            now = int(time.time())
            if entry['expires_at'] <= now:
                entry['expires_at'] = now + MOBILE_LIFETIME
            token = derive(entry['expires_at'])
            entry.update(prefix=token[:6], digest=hashlib.sha256(token.encode()).hexdigest())
            return token

        return self._update_tokens(update)

    def mobile_connect(self, device_key):
        token = self._mobile_token(device_key)
        deployment = self._read_deployment()
        self._check_reset(deployment)
        status = self._status(deployment)
        if status == 'Stopped':
            self.scale(True)
            status = 'Starting'
        return {'endpoint': self.endpoint, 'status': status, 'token': token}

    def mobile_revoke(self, device_key):
        self._mobile_token(device_key, revoke=True)

    def _update_tokens(self, update):
        for _ in range(5):
            secret, tokens = self._read_tokens()
            result = update(tokens)
            digest_file = ''.join(value['digest'] + (f" {value['expires_at']}" if value.get('expires_at') else '')
                                  + '\n' for value in tokens.values())
            secret.data = {key: base64.b64encode(value.encode()).decode() for key, value in
                           {'digests': digest_file, 'tokens': json.dumps(tokens)}.items()}
            try:
                self.manager.core.replace_namespaced_secret(self.name, self.namespace, secret, _request_timeout=REQUEST_TIMEOUT)
                return result
            except ApiException as error:
                if error.status != 409:
                    raise
        raise ApiException(status=409, reason='Token store changed concurrently')
