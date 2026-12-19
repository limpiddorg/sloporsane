"""Seed the three kind test disks. kind's local-path storage cannot clone PVCs."""
import hashlib
import json
import subprocess
import sys


SEED = '''
set -eu
apt-get update -qq
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends qemu-utils curl ca-certificates
base=https://cloud-images.ubuntu.com/noble/current
image=noble-server-cloudimg-$1.img
curl -fsS --retry 3 "$base/SHA256SUMS" -o sums
curl -fsS --retry 3 "$base/$image" -o "$image"
grep " [*]$image$" sums | sha256sum -c -
for mount in /disk/*; do
    if [ ! -e "$mount/disk.img" ]; then
        qemu-img convert -f qcow2 -O raw "$image" "$mount/new.img"
        chown 107:107 "$mount/new.img"
        mv "$mount/new.img" "$mount/disk.img"
    fi
done
'''


def kubectl(*args, body=None):
    return subprocess.check_output(['kubectl', '-n', 'sos-deployment', *args], text=True,
                                   input=json.dumps(body) if body else None).strip()


def main(arch):
    if arch not in ('amd64', 'arm64') or kubectl('config', 'current-context') != 'kind-sos-deployment-test':
        raise SystemExit('Expected the disposable SOS kind cluster on amd64 or arm64.')
    mounts, volumes = [], []
    for user in ('admin', 'alice@example.test', 'bob@example.test'):
        identity = 'kubevirt\0sos\0urn:sos:local-account\0' + user
        name = 'u-' + hashlib.sha256(identity.encode()).hexdigest()[:24]
        if kubectl('get', 'pvc', name, '--ignore-not-found', '-o', 'name'):
            continue
        labels = {'sos.dev/worker': name, 'app.kubernetes.io/instance': 'sos', 'app.kubernetes.io/component': 'daemon'}
        kubectl('create', '-f', '-', body={'apiVersion': 'v1', 'kind': 'PersistentVolumeClaim',
                'metadata': {'name': name, 'labels': labels},
                'spec': {'accessModes': ['ReadWriteOnce'], 'resources': {'requests': {'storage': '10Gi'}}}})
        mounts.append({'name': name, 'mountPath': '/disk/' + name})
        volumes.append({'name': name, 'persistentVolumeClaim': {'claimName': name}})
    if not volumes:
        return
    name = kubectl('create', '-f', '-', '-o', 'name', body={'apiVersion': 'v1', 'kind': 'Pod',
        'metadata': {'generateName': 'seed-disks-'},
        'spec': {'automountServiceAccountToken': False, 'restartPolicy': 'Never', 'volumes': volumes,
                 'containers': [{'name': 'seed', 'image': 'ubuntu:24.04', 'volumeMounts': mounts,
                                 'command': ['sh', '-c', SEED, 'seed', arch]}]}})
    try:
        kubectl('wait', '--for=jsonpath={.status.phase}=Succeeded', name, '--timeout=600s')
    except subprocess.CalledProcessError:
        print(kubectl('logs', name), file=sys.stderr)
        raise SystemExit('Disk preparation failed. Recreate the test cluster with make chart down and make chart up.')
    kubectl('delete', name)


if __name__ == '__main__':
    main(sys.argv[1])
