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


def apply_secret(name, *args):
    manifest = kubectl('create', 'secret', *args[:1], name, *args[1:], '--dry-run=client', '-o', 'json')
    kubectl('apply', '-f', '-', input=manifest)


def main():
    os.umask(0o077)
    kubectl('apply', '-f', '-', input=json.dumps({'apiVersion': 'v1', 'kind': 'Namespace', 'metadata': {'name': namespace}}))
    key, cert = state / 'tls.key', state / 'tls.crt'
    if not cert.exists():
        command('openssl', 'req', '-new', '-x509', '-nodes', '-newkey', 'rsa:2048', '-days', '30',
                '-subj', '/CN=SOS deployment test', '-addext', 'subjectAltName=DNS:portal.sos.test,DNS:id.sos.test,DNS:*.workers.sos.test',
                '-keyout', str(key), '-out', str(cert), stderr=subprocess.DEVNULL)
    apply_secret('sos-test-tls', 'tls', '--key', str(key), '--cert', str(cert))
    apply_secret('sos-test-ca', 'generic', '--from-file', f'ca.crt={cert}')

    credentials = state / 'credentials.json'
    if not credentials.exists():
        credentials.write_text(json.dumps({key: secrets.token_urlsafe(32) for key in ('session', 'client', 'alice', 'bob', 'excluded')}))
    values = json.loads(credentials.read_text())
    for key, secret_key in [('session', 'session-key'), ('client', 'oidc-client-secret')]:
        (state / secret_key).write_text(values[key])
    apply_secret('sos-identity', 'generic', '--from-file', str(state / 'session-key'), '--from-file', str(state / 'oidc-client-secret'))
    users = []
    accounts = [(user, f'{user}@example.test', values[user]) for user in ('alice', 'bob', 'excluded')]
    accounts.append(('admin', 'admin', 'admin'))
    for user, login, password in accounts:
        password_hash = command('htpasswd', '-niBC', '10', user, input=password + '\n').strip().split(':', 1)[1]
        users.append({'email': login, 'username': user, 'userID': user, 'hash': password_hash})
    config = state / 'identity.json'
    config.write_text(json.dumps({'issuer': 'https://id.sos.test:18443', 'storage': {'type': 'memory'},
                                  'web': {'http': '0.0.0.0:5556'}, 'enablePasswordDB': True,
                                  'oauth2': {'skipApprovalScreen': True}, 'staticPasswords': users,
                                  'staticClients': [{'id': 'sos-test', 'name': 'SOS test', 'secret': values['client'],
                                                     'redirectURIs': ['https://portal.sos.test:18443/oidc/callback']}]}))
    apply_secret('test-identity-config', 'generic', '--from-file', f'config.yaml={config}')
    config_map = json.loads(command('kubectl', '-n', 'kube-system', 'get', 'cm', 'coredns', '-o', 'json'))
    rule = '    rewrite name exact id.sos.test traefik.sos-ingress.svc.cluster.local\n'
    corefile = config_map['data']['Corefile']
    if rule not in corefile:
        corefile = corefile.replace('.:53 {\n', '.:53 {\n' + rule, 1)
        command('kubectl', '-n', 'kube-system', 'patch', 'cm', 'coredns', '--type=merge',
                '-p', json.dumps({'data': {'Corefile': corefile}}))
        command('kubectl', '-n', 'kube-system', 'rollout', 'restart', 'deployment/coredns')
        command('kubectl', '-n', 'kube-system', 'rollout', 'status', 'deployment/coredns', '--timeout=90s')


if __name__ == '__main__':
    main()
