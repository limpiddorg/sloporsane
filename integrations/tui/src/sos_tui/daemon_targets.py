"""Persist named daemon targets without mixing credentials and preferences."""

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
    profiles: dict[str, str] = field(default_factory=dict)

    def load(self) -> None:
        try:
            data = json.loads(self.state.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return
        if not isinstance(data, dict) or data.get("mode") not in ("local", "remote"):
            raise ValueError("Invalid saved daemon preference; use /daemon to select a target")
        remote = data["mode"] == "remote"
        endpoint = remote_url(data["endpoint"]) if data.get("endpoint") else ""
        saved = data.get("profiles")
        if "profiles" not in data:
            profiles = {endpoint: urlsplit(endpoint).netloc} if endpoint else {}
        else:
            if not isinstance(saved, dict) or any(not isinstance(name, str) or not name.strip() for name in saved.values()):
                raise ValueError("Invalid saved daemon connections")
            profiles = {remote_url(url): name for url, name in saved.items()}
        if remote and endpoint not in profiles:
            raise ValueError("Missing saved remote daemon URL")
        self.remote, self.endpoint, self.profiles = remote, endpoint if remote else "", profiles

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

    def profile_name(self, endpoint: str, name: str) -> str:
        name = name.strip()
        if not name or len(name) > 80 or not name.isprintable():
            raise ValueError("Enter a connection name of 1 to 80 printable characters")
        if name.casefold() in {"local", "add remote daemon connection"} or any(
                url != endpoint and saved.casefold() == name.casefold() for url, saved in self.profiles.items()):
            raise ValueError("Choose a different daemon connection name")
        return name

    def save(self, remote: bool, endpoint: str, token: str | None = None, *, name: str | None = None) -> None:
        endpoint = remote_url(endpoint) if remote else ""
        profiles = self.profiles.copy()
        if remote:
            profiles[endpoint] = self.profile_name(endpoint, name) if name is not None else profiles.get(endpoint, urlsplit(endpoint).netloc)
        if token is not None:
            atomic_text(self.token_path(endpoint), token)
        self._write_preferences(remote, endpoint, profiles)
        self.remote, self.endpoint, self.profiles = remote, endpoint, profiles

    def _write_preferences(self, remote: bool, endpoint: str, profiles: dict[str, str]) -> None:
        atomic_text(self.state, json.dumps({"mode": "remote" if remote else "local", "endpoint": endpoint, "profiles": profiles}))

    def delete(self, endpoint: str) -> None:
        if endpoint not in self.profiles:
            raise ValueError("Daemon connection is no longer saved")
        profiles = self.profiles.copy()
        del profiles[endpoint]
        active = self.remote and self.endpoint == endpoint
        remote, selected = (False, "") if active else (self.remote, self.endpoint)
        self._write_preferences(remote, selected, profiles)
        try:
            self.token_path(endpoint).unlink(missing_ok=True)
        except OSError:
            self._write_preferences(self.remote, self.endpoint, self.profiles)
            raise
        self.remote, self.endpoint, self.profiles = remote, selected, profiles
