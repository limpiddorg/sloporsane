"""Run sosd inside the guest for the lifetime of the authenticated SSH relay."""
import errno
import fcntl
import json
import os
from pathlib import Path
import select
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time


HOME = Path.home()
DESTINATION = HOME / '.local/share/sos/daemon-token-digests'
WORKSPACE = Path('/data/workspace')
SOCKET_PATH = HOME / '.sosd.sock'
REMOTE_PORT = 8765


def publish(contents):
    with tempfile.NamedTemporaryFile(dir=DESTINATION.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            output.write(contents)
            output.close()
            temporary.replace(DESTINATION)
        finally:
            temporary.unlink(missing_ok=True)


def socket_may_be_bound(path):
    # In the guest a bound stream socket may still be between
    # bind() and listen(), in which case connect() also returns ECONNREFUSED.
    address = os.fsencode(path.absolute())
    basename = os.path.basename(address)
    try:
        with open('/proc/net/unix', 'rb') as sockets:
            for entry in sockets:
                fields = entry.rstrip(b'\n').split(maxsplit=7)
                if len(fields) != 8:
                    continue
                bound = fields[7]
                if os.path.isabs(bound):
                    if os.path.normpath(bound) == address:
                        return True
                elif os.path.basename(bound) == basename:
                    # The kernel does not give a cwd for relative addresses.
                    return True
    except OSError:
        return True  # Cannot rule out a socket that is still starting.
    return False


def recover_socket(path):
    try:
        original = path.lstat()
    except FileNotFoundError:
        return
    if not stat.S_ISSOCK(original.st_mode) or original.st_uid != os.geteuid() or original.st_nlink != 1:
        return

    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.25)
        try:
            probe.connect(str(path))
        except OSError as error:
            if error.errno != errno.ECONNREFUSED:
                return
        else:
            return

    if socket_may_be_bound(path):
        return
    try:
        current = path.lstat()
        # Refuse to remove a replacement or a socket that changed during the probe.
        if current == original and current.st_ctime_ns == original.st_ctime_ns:
            path.unlink()
    except FileNotFoundError:
        pass


def run(executable, stream):
    DESTINATION.parent.mkdir(parents=True, exist_ok=True)
    WORKSPACE.mkdir(exist_ok=True)
    publish(json.loads(stream.readline()).encode('ascii'))
    recover_socket(SOCKET_PATH)
    daemon = subprocess.Popen([executable, '--remote-port', str(REMOTE_PORT), '--workspace',
                               str(WORKSPACE), str(SOCKET_PATH)], cwd=WORKSPACE,
                              stdin=subprocess.DEVNULL, stdout=sys.stderr)

    def stop(signum, _frame):
        if daemon.poll() is None:
            daemon.send_signal(signum)

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        ready = False
        # A lost node must not leave the old supervisor holding the lock forever.
        received = time.monotonic()
        while daemon.poll() is None and time.monotonic() - received < 30:
            if not ready and SOCKET_PATH.is_socket():
                print('ready', flush=True)
                ready = True
            if select.select([stream], [], [], 0.5)[0]:
                line = stream.readline()
                if not line:
                    break
                received = time.monotonic()
                if line != b'\n':
                    publish(json.loads(line).encode('ascii'))
        return daemon.poll() or 0
    finally:
        if daemon.poll() is None:
            daemon.terminate()
            try:
                daemon.wait(timeout=10)
            except subprocess.TimeoutExpired:
                daemon.kill()
                daemon.wait()


def main():
    os.umask(0o077)
    # Use an unbuffered stream so select also sees consecutive digest updates.
    stream = sys.stdin.buffer.raw
    header = json.loads(stream.readline())
    os.environ['SOS_SESSION_RECOVERY_EPOCH'] = header['epoch']
    os.environ['PATH'] = f'{HOME}/.local/bin:' + os.environ['PATH']
    with (HOME / '.sosd.lock').open('a') as lock, tempfile.TemporaryDirectory(dir=HOME) as directory:
        fcntl.flock(lock, fcntl.LOCK_EX)
        for name, size in zip(('sosd', 'sos-desktop-mcp', 'sos-desktop.sh'), header['sizes'], strict=True):
            executable = Path(directory) / name
            if not isinstance(size, int) or size <= 0:
                raise ValueError('Invalid program length')
            with executable.open('xb') as output:
                while size:
                    block = stream.read(min(size, 65536))
                    if not block:
                        raise EOFError('Incomplete program delivery')
                    output.write(block)
                    size -= len(block)
            executable.chmod(0o700)
        return run(Path(directory) / 'sosd', stream)


if __name__ == '__main__':
    raise SystemExit(main())
