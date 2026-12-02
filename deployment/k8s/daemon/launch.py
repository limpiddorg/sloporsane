import os
from pathlib import Path
import signal
import subprocess
import tempfile


SOURCE = Path('/var/run/sos-tokens/digests')
HOME = Path('/data/home')
DESTINATION = HOME / '.local/share/sos/daemon-token-digests'
WORKSPACE = Path('/data/workspace')


def publish(contents):
    with tempfile.NamedTemporaryFile(dir=DESTINATION.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            output.write(contents)
            output.close()
            temporary.replace(DESTINATION)
        finally:
            temporary.unlink(missing_ok=True)


def main():
    os.umask(0o077)
    DESTINATION.parent.mkdir(parents=True, exist_ok=True)
    WORKSPACE.mkdir(exist_ok=True)
    contents = SOURCE.read_bytes()
    publish(contents)
    daemon = subprocess.Popen(['/usr/local/bin/sosd', '--remote-port', '8765', '--workspace',
                               str(WORKSPACE), '/tmp/sosd.sock'], cwd=WORKSPACE)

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
