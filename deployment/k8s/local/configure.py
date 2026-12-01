import json
import os
from pathlib import Path
import secrets
import subprocess
import sys


state = Path(sys.argv[1])
namespace = os.environ['SOS_TEST_NAMESPACE']


def command(*args, **kwargs):
    return subprocess.check_output(args, text=True, **kwargs)


def kubectl(*args, **kwargs):
    return command('kubectl', '-n', namespace, *args, **kwargs)


def apply_secret(name, kind, *args):
    manifest = kubectl('create', 'secret', kind, name, *args, '--dry-run=client', '-o', 'json')
    kubectl('apply', '-f', '-', input=manifest)


def main():
    os.umask(0o077)
    kubectl('apply', '-f', '-', input=json.dumps({'apiVersion': 'v1', 'kind': 'Namespace', 'metadata': {'name': namespace}}))
    key, cert = state / 'tls.key', state / 'tls.crt'
    if not cert.exists():
        command('openssl', 'req', '-new', '-x509', '-nodes', '-newkey', 'rsa:2048', '-days', '30',
                '-subj', '/CN=SOS deployment test', '-addext', 'subjectAltName=DNS:portal.sos.test,DNS:*.workers.sos.test',
                '-keyout', str(key), '-out', str(cert), stderr=subprocess.DEVNULL)
    apply_secret('sos-test-tls', 'tls', '--key', str(key), '--cert', str(cert))

    credentials = state / 'credentials.json'
    if not credentials.exists():
        credentials.write_text(json.dumps({key: secrets.token_urlsafe(32) for key in ('session', 'alice', 'bob', 'excluded')}))
    values = json.loads(credentials.read_text())
    (state / 'session-key').write_text(values['session'])
    apply_secret('sos-identity', 'generic', '--from-file', str(state / 'session-key'))
    accounts = {f'{user}@example.test': values[user] for user in ('alice', 'bob')}
    accounts['admin'] = 'admin'
    hashes = command('docker', 'run', '--rm', '-i', '--network', 'none', '--entrypoint', 'python',
                     'sos-remote-portal:dev', '-c',
                     'import json, sys; from app import PASSWORDS; '
                     'print(json.dumps({name: PASSWORDS.hash(password) for name, password in json.load(sys.stdin).items()}))',
                     input=json.dumps(accounts))
    config = state / 'accounts.json'
    config.write_text(hashes)
    apply_secret('sos-test-accounts', 'generic', '--from-file', str(config))

    config_map = json.loads(command('kubectl', '-n', 'kube-system', 'get', 'cm', 'coredns', '-o', 'json'))
    rule = '    rewrite name exact id.sos.test traefik.sos-ingress.svc.cluster.local\n'
    corefile = config_map['data']['Corefile']
    if rule in corefile:
        command('kubectl', '-n', 'kube-system', 'patch', 'cm', 'coredns', '--type=merge',
                '-p', json.dumps({'data': {'Corefile': corefile.replace(rule, '', 1)}}))
        command('kubectl', '-n', 'kube-system', 'rollout', 'restart', 'deployment/coredns')
        command('kubectl', '-n', 'kube-system', 'rollout', 'status', 'deployment/coredns', '--timeout=90s')


if __name__ == '__main__':
    main()
