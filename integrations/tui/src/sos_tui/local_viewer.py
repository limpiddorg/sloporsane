"""Open a private local copy, never a path or a bearer URL from the daemon."""

from pathlib import Path
import tempfile
from threading import Timer
import webbrowser


def open_private_file(name: str, data: bytes) -> bool:
    directory = tempfile.TemporaryDirectory(prefix="sos-viewer-")
    opened = False
    try:
        path = Path(directory.name) / name
        path.write_bytes(data)
        path.chmod(0o600)
        opened = webbrowser.open(path.as_uri())
        return opened
    finally:
        if opened:
            # Keep the private directory alive for asynchronous launchers, at most until exit.
            cleanup = Timer(60, directory.cleanup)
            cleanup.daemon = True
            cleanup.start()
        else:
            directory.cleanup()
