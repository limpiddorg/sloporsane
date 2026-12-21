"""Keep the existing loopback and managed-web endpoints outside the guest."""
import json
import os
from pathlib import Path
import select
import shlex
import shutil
import signal
import subprocess
import sys
import time

DAEMON = '/usr/local/bin/sosd'
SOCKET_PATH = os.environ.get('SOS_MANAGED_SOCKET')
SOURCE = Path('/var/run/sos-tokens/digests')
READY = Path('/tmp/guest-ready')
KEY = Path('/tmp/guest-key')
SSH_DIR = Path('/run/sos-ssh')


def ssh(*options):
    return ['ssh', '-F', '/dev/null', '-i', str(KEY), '-o', 'IdentitiesOnly=yes', '-o', 'BatchMode=yes',
            '-o', 'HostKeyAlias=sos-guest', '-o', 'StrictHostKeyChecking=yes', '-o', 'UpdateHostKeys=no',
            '-o', f'UserKnownHostsFile={SSH_DIR}/known_hosts', '-o', 'GlobalKnownHostsFile=/dev/null',
            '-o', 'EscapeChar=none', '-o', 'ConnectTimeout=5', '-o', 'ServerAliveInterval=5', '-o', 'ServerAliveCountMax=3',
            *options, 'sos@' + os.environ['SOS_GUEST']]


def send_programs(stream, directory):
    programs = [directory / name for name in ('sosd', 'sos-desktop-mcp', 'sos-desktop.sh')]
    header = {'sizes': [path.stat().st_size for path in programs], 'epoch': os.environ.get('SOS_SESSION_RECOVERY_EPOCH', '')}
    stream.write(json.dumps(header).encode() + b'\n')
    for path in programs:
        with path.open('rb') as binary:
            shutil.copyfileobj(binary, stream)


def serve():
    os.umask(0o077)
    READY.unlink(missing_ok=True)
    KEY.write_bytes((SSH_DIR / 'identity').read_bytes())
    # Wait for the first boot package installation, then open a fresh login for docker group membership.
    while subprocess.run([*ssh(), 'test -f /var/lib/sos-guest-ready && test -d /data/workspace'],
                         stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
        time.sleep(3)
    options = ['-o', 'ExitOnForwardFailure=yes', '-L', '127.0.0.1:8765:127.0.0.1:8765']
    if SOCKET_PATH:
        options += ['-o', 'StreamLocalBindUnlink=yes', '-L', f'{SOCKET_PATH}:/data/home/.sosd.sock']
    program = Path(__file__).with_name('launch.py').read_text()
    command = [*ssh(*options), 'exec python3 -u -c ' + shlex.quote(program)]
    session = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    try:
        send_programs(session.stdin, Path(DAEMON).parent)
        last = None
        sent = 0
        while session.poll() is None:
            digests = SOURCE.read_bytes()
            if digests != last or time.monotonic() - sent >= 5:
                payload = json.dumps(digests.decode('ascii')).encode() if digests != last else b''
                session.stdin.write(payload + b'\n')
                session.stdin.flush()
                last = digests
                sent = time.monotonic()
            if select.select([session.stdout], [], [], 1)[0]:
                if session.stdout.readline(32) != b'ready\n':
                    break
                READY.touch()
        return session.wait(timeout=10)
    finally:
        READY.unlink(missing_ok=True)
        try:
            session.stdin.close()
            session.wait(timeout=12)
        except (BrokenPipeError, subprocess.TimeoutExpired):
            session.kill()
            session.wait()
        session.stdout.close()


if __name__ == '__main__':
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    raise SystemExit(serve())
