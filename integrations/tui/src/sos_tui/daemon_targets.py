"""Persist the last successful target without mixing credentials and preferences."""

from dataclasses import dataclass, field
import hashlib
import json
import os
from pathlib import Path
import stat
import tempfile
from urllib.parse import urlsplit


def xdg(name: str, fallback: str) -> Path:
    path = Path(os.environ.get(name, ""))
    return (path if path.is_absolute() else Path.home() / fallback) / "sos"


def remote_url(value: str) -> str:
    try:
        parsed = urlsplit(value)
        if (parsed.scheme != "wss" or not parsed.hostname or parsed.username is not None
                or parsed.password is not None or "?" in value or "#" in value
                or parsed.path not in ("", "/", "/sos") or parsed.port == 0
                or any(char.isspace() or ord(char) < 32 for char in value)):
            raise ValueError
        host = parsed.hostname
        if ":" in host:
            host = f"[{host}]"
        port = f":{parsed.port}" if parsed.port not in (None, 443) else ""
        return f"wss://{host}{port}/sos"
    except ValueError:
        raise ValueError("Enter a wss:// daemon URL without credentials, query or fragment") from None


def atomic_text(path: Path, text: str) -> None:
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            output.write(text)
            output.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


@dataclass
class DaemonTargets:
    socket_path: str
    state: Path = field(default_factory=lambda: xdg("XDG_STATE_HOME", ".local/state") / "daemon-target.json")
    credentials: Path = field(default_factory=lambda: xdg("XDG_DATA_HOME", ".local/share") / "daemon-client-tokens")
    endpoint: str = ""
    remote: bool = False

    def load(self) -> None:
        try:
            data = json.loads(self.state.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return
        if not isinstance(data, dict) or data.get("mode") not in ("local", "remote"):
            raise ValueError("Invalid saved daemon preference; use /daemon to select a target")
        if data.get("endpoint"):
            self.endpoint = remote_url(data["endpoint"])
        self.remote = data["mode"] == "remote"
        if self.remote and not self.endpoint:
            raise ValueError("Missing saved remote daemon URL")

    def token_path(self, endpoint: str) -> Path:
        return self.credentials / hashlib.sha256(endpoint.encode()).hexdigest()

    def token(self, endpoint: str) -> str:
        try:
            fd = os.open(self.token_path(endpoint), os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            with os.fdopen(fd, "r", encoding="ascii") as source:
                info = os.fstat(fd)
                if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o600:
                    raise ValueError
                token = source.read(128)
                if len(token) != 64 or any(char not in "0123456789abcdef" for char in token):
                    raise ValueError
                return token
        except (OSError, ValueError):
            raise ValueError("No usable saved daemon token; enter it in /daemon") from None

    def save(self, remote: bool, endpoint: str, token: str | None = None) -> None:
        endpoint = endpoint or self.endpoint
        if token is not None:
            atomic_text(self.token_path(endpoint), token)
        atomic_text(self.state, json.dumps({"mode": "remote" if remote else "local", "endpoint": endpoint}))
        self.remote, self.endpoint = remote, endpoint
