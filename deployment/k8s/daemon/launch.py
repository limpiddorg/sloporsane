import errno
import os
from pathlib import Path
import signal
import socket
import stat
import subprocess
import tempfile


SOURCE = Path('/var/run/sos-tokens/digests')
HOME = Path('/data/home')
DESTINATION = HOME / '.local/share/sos/daemon-token-digests'
WORKSPACE = Path('/data/workspace')
DAEMON = '/usr/local/bin/sosd'
SOCKET_PATH = Path(os.environ.get('SOS_MANAGED_SOCKET', '/tmp/sosd.sock'))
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
    # In the pod's network namespace a bound stream socket may still be between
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


def main():
    os.umask(0o077)
    DESTINATION.parent.mkdir(parents=True, exist_ok=True)
    WORKSPACE.mkdir(exist_ok=True)
    contents = SOURCE.read_bytes()
    publish(contents)
    recover_socket(SOCKET_PATH)
    daemon = subprocess.Popen([DAEMON, '--remote-port', str(REMOTE_PORT), '--workspace',
                               str(WORKSPACE), str(SOCKET_PATH)], cwd=WORKSPACE)

    def stop(signum, _frame):
        if daemon.poll() is None:
            daemon.send_signal(signum)

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        while True:
            try:
                return daemon.wait(timeout=1)
            except subprocess.TimeoutExpired:
                updated = SOURCE.read_bytes()
                if updated != contents:
                    publish(updated)
                    contents = updated
    finally:
        if daemon.poll() is None:
            daemon.terminate()
            daemon.wait(timeout=10)


if __name__ == '__main__':
    raise SystemExit(main())
