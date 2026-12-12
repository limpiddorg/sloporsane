# Remote daemon development stack

Docker Compose runs `sosd` and nginx; run the Textual client on your host. nginx
shares the daemon's network namespace so it can reach the loopback-only
WebSocket listener. Only nginx's TLS port is published, on host loopback by
default.

## Start locally

From the repository root, with Docker Compose and OpenSSL installed, run this in
a private terminal:

```sh
make daemon up
```

On first setup, this creates the local TLS certificate and provisions a dev
token. Every successful startup prints the WebSocket URL and the same bearer
token. Paste it into the masked TUI field. Keep this output out of logs and
shared terminals. The dev stack keeps a private copy of this token in its Docker
volume so it can print it again; the daemon's credential store still contains
only digests. An existing dev volume from before this change gets one additional
token on the first run; existing tokens remain valid.

To issue another token, run this from `dev/` with shell tracing off:

```sh
docker compose run -T --rm --no-deps --entrypoint bash sosd -euo pipefail -c '
  umask 077
  token=$(openssl rand -hex 32)
  digest=$(printf "%s" "$token" | openssl dgst -sha256 -r | cut -d " " -f 1)
  printf "%s\n" "$digest" >> "$HOME/.local/share/sos/daemon-token-digests"
  printf "%s\n" "$token"
'
```

## Connect from the TUI

1. With a TUI built from the same checkout available as `sos` on `PATH`, run
   `make daemon sos` from the repository root. It sets `SSL_CERT_FILE` to the dev
   certificate for that process only.
2. Open `/daemon → Remote`, enter `wss://localhost:8443/sos`, and paste the token.
3. Use `/connect` to configure your model provider on the daemon. For an OpenAI
   account, use device-code authorization. The daemon access token is not a
   provider credential.
4. Send a message to start in the daemon's workspace (`/workspaces` by default).
   To mount a test checkout as the workspace, set `SOS_DEV_WORKSPACES` to its
   absolute host path before `make daemon up`. If the mount contains multiple
   checkouts, set `SOS_DEV_WORKSPACE` to a container path such as
   `/workspaces/my-project` before starting the daemon. Use standalone clones,
   not linked Git worktrees that refer to paths outside the mount. On Linux,
   give the container user (`10001:10001`) access and ownership of the test
   checkout for Git and writes. `/resume` still uses the session's saved path.

From the repository root, `make daemon down` stops both services without deleting
the `sos-home` volume, which holds sessions, credentials, and daemon configuration.
Use `make daemon down` followed by `make daemon up` to rebuild and recreate the stack
so nginx joins the new daemon container's network namespace.

## Connect from the web app

From the repository root, run `make daemon web` after `make daemon up`.
Open the printed browser URL, then use `/daemon` to switch from Local to Remote
with the same WebSocket URL and token. `make web down` stops only the web app.

## Connect from another machine

On the Docker host, set `SOS_DEV_BIND` to the host's address on a trusted
network (keep the port firewalled to intended clients). Optionally set
`SOS_DEV_PORT` to change the published port. Set `SOS_DEV_HOST` when running
`make daemon up` to use your public hostname in the printed URL instead of
`localhost`. Use a TLS certificate for the
actual hostname used by the TUI, with a chain trusted by that client. Place
`cert.pem` and `key.pem` in `dev/.local/tls/` or set `SOS_DEV_TLS_DIR` to an
absolute directory containing them. Do not copy the TLS private key to the
client or disable client certificate verification.

See [Remote daemon service](../docs/remote-daemon.md) for protocol behavior and
service deployment outside this development stack.
