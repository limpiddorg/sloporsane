"""Start or stop the checkout's web app using the normal native launcher."""

import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / 'build-ai'
STATE = BUILD / 'web-dev'
CID = STATE / 'container.id'
LOG = STATE / 'launcher.log'
READY = re.compile(r'^SOS Web is ready at (http://127\.0\.0\.1:[0-9]+/)$', re.MULTILINE)


def run(*args, cwd=ROOT, capture=False, timeout=None):
    return subprocess.run(args, cwd=cwd, check=True, text=True, capture_output=capture, timeout=timeout).stdout


def container_id():
    if not CID.exists():
        return None
    identity = CID.read_text().strip()
    if not re.fullmatch(r'[0-9a-f]{64}', identity):
        raise RuntimeError(f'Invalid Docker container ID in {CID}.')
    running = run('docker', 'container', 'ls', '-aq', '--no-trunc', '--filter', f'id={identity}', capture=True, timeout=10)
    return identity if identity in running.splitlines() else None


def dev_remote(profile):
    if profile == 'daemon':
        dev = ROOT / 'dev'
        cert = dev / (os.environ.get('SOS_DEV_TLS_DIR') or '.local/tls') / 'cert.pem'
        if not cert.is_file():
            raise RuntimeError(f'Cannot read {cert}. Run make daemon up first.')
        container = run('docker', 'compose', 'ps', '-q', 'sosd', cwd=dev, capture=True, timeout=10).strip()
        if not container:
            raise RuntimeError('The Compose daemon is not running. Run make daemon up first.')
        binding = run('docker', 'compose', 'port', 'sosd', '8443', cwd=dev, capture=True, timeout=10).strip()
        host, port = os.environ.get('SOS_DEV_HOST', 'localhost'), binding.rsplit(':', 1)[-1]
        connect_host, connect_port = 'sosd', '8443'
    else:
        cert = BUILD / 'k8s/tls.crt'
        if not cert.is_file():
            raise RuntimeError(f'Cannot read {cert}. Run make chart up first.')
        container = connect_host = 'sos-deployment-test-control-plane'
        host, port, connect_port = '.workers.sos.test', '18443', '30443'
    networks = json.loads(run('docker', 'inspect', '--format', '{{json .NetworkSettings.Networks}}', container,
                              capture=True, timeout=10))
    if len(networks) != 1:
        raise RuntimeError(f'Expected a single Docker network for {profile}.')
    return {'network': next(iter(networks)), 'remote': {'certificate': str(cert.resolve()),
            'host': host, 'port': port, 'connectHost': connect_host, 'connectPort': connect_port}}


def up(profile):
    if container_id():
        raise RuntimeError('The development web app is already running. Run make web down first.')
    CID.unlink(missing_ok=True)
    settings = {'containerId': str(CID), **(dev_remote(profile) if profile != 'local' else {})}
    version = hashlib.sha256(os.fsencode(ROOT)).hexdigest()[:12]
    image = f'sos-web-dev:{version}'
    run('docker', 'info', '--format', '{{.ServerVersion}}', capture=True, timeout=10)
    run('cmake', '-S', str(ROOT), '-B', str(BUILD), '-DSOS_BUILD_TEXTUAL=ON')
    run('cmake', '--build', str(BUILD), '--target', 'sosd', 'sos-web-native', '--parallel', '4')
    run('docker', 'build', '-f', 'integrations/web/Dockerfile', '-t', image, '.')
    config = STATE / 'launch.json'
    config.write_text(json.dumps(settings))
    args = [BUILD / 'bin/sos-web-native', 'launch', '--image', image, '--daemon', BUILD / 'bin/sosd',
            '--workspace', ROOT, '--dev-config', config, '--open-browser', 'true' if sys.stdout.isatty() else 'false']
    if port := os.environ.get('SOS_WEB_PORT'):
        args.extend(('--port', port))
    if socket := os.environ.get('SOS_WEB_SOCKET'):
        args.extend(('--socket', socket))
    with LOG.open('w') as log:
        process = subprocess.Popen(args, cwd=ROOT, stdin=subprocess.DEVNULL, stdout=log, stderr=log, start_new_session=True)
    try:
        deadline = time.monotonic() + 55
        while time.monotonic() < deadline and process.poll() is None:
            if match := READY.search(LOG.read_text()):
                print(f'SOS Web: {match[1]}')
                if profile != 'local':
                    route = settings['remote']
                    host = '*' + route['host'] if route['host'].startswith('.') else route['host']
                    print(f'Starts in Local. Use /daemon → Remote with wss://{host}:{route["port"]}/sos and its bearer token.')
                print('Stop the web app with make web down.')
                return
            time.sleep(.1)
        raise RuntimeError(f'The web app did not become ready. See {LOG}.\n{LOG.read_text()[-4000:]}')
    except BaseException:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=45)
        raise


def down():
    if identity := container_id():
        run('docker', 'stop', '--time', '3', identity, capture=True, timeout=15)
        if container_id():
            raise RuntimeError(f'Could not confirm shutdown of container {identity}.')
        print('Stopped the development web app.')
    else:
        print('The development web app is not running.')
    CID.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='command', required=True)
    sub.add_parser('up').add_argument('profile', choices=('local', 'daemon', 'chart'))
    sub.add_parser('down')
    args = parser.parse_args()
    os.umask(0o077)
    STATE.mkdir(parents=True, exist_ok=True)
    with (STATE / 'lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError('A development web command is already running.') from None
        if args.command == 'up':
            up(args.profile)
        else:
            down()


if __name__ == '__main__':
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        print(f'SOS web: {error}', file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError) and error.stderr:
            print(error.stderr.strip(), file=sys.stderr)
        sys.exit(1)
