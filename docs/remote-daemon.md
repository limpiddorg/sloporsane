# Remote daemon service

For a local or trusted-network development setup with Docker Compose, see
[the development stack](../dev/README.md).
For a managed multi-account deployment, see the [Kubernetes chart](../deployment/k8s/README.md).

Start `sosd --remote-port 8765 [--workspace PATH] [socket-path] [sessions-directory]` to keep the
daemon running before the first connection and after the last disconnect. The
WebSocket listener binds only to `127.0.0.1:8765`, at `/sos`. Serve it to remote
clients through a TLS reverse proxy on the same host; do not expose plaintext
WebSocket or tunnel it over an untrusted link. Without `--remote-port`, startup
and idle shutdown are unchanged.

New remote sessions start in the directory where `sosd` was launched, or the
existing directory passed to `--workspace`. The client does not choose this
path. Resuming a session uses its saved workspace.

Both transports use the same session inventory and protocol. The Unix socket is
still available to the daemon user, for example `sos --socket /run/sos/sosd.sock`
on the server. Losing a WebSocket client does not cancel its accepted work or
approve a pending action. By default, detached work ends on daemon shutdown.
With `--remote-port`, a nonempty `SOS_SESSION_RECOVERY_EPOCH` enables one
background continuation of each eligible turn on restart with the same value.
The [Kubernetes portal](../deployment/k8s/README.md#session-recovery) sets this
per worker and rotates it on Stop/Start. It is not a credential. The daemon
does not reuse connection permissions or automatically replay old tool calls.

Local and remote clients can open the same session simultaneously. Each sees
the conversation, Activity and pending decisions live. After one client sends
or queues a message, the others can keep typing but must wait 10 seconds to
send. Another submission by the sender restarts the countdown. Closing that
client does not shorten it.

Use `/daemon` (or F2) in the TUI
to choose Local, enter a Remote URL and token, or retry the last successful
target. A new TUI opens without a session, even when it reconnects to the saved
daemon. Send a message to start a new conversation or use `/resume` for an
existing session. You can use `/resume` during a turn: selecting another session
leaves the previous turn running on the daemon and keeps the same connection.
A pending approval still waits for your reply. Return with `/resume` to see the
same Activity and pending decisions, or the result if the turn finished. Failed
or cancelled accepted turns are marked in history. Remote mode never starts a
local daemon.

## Use from another host

1. On the server, install and run `sosd` under its dedicated account, configure
   the TLS proxy, and provision a token for each integration. Put the repositories
   on the server and give the daemon account access to them.
2. On the client, open `/daemon` (or F2), enter the `wss://` URL and token, and
   choose **Remote**. The client verifies the certificate using its trust store.
3. Run `/resume` to open an existing session, or send a message (after `/new`
   if another session is open) to start in the daemon's configured workspace.
4. Start a turn and open the same session with `/resume` from another client.
   Switching sessions or closing one client leaves the others connected.

Switching daemons does not move sessions or files. Repositories, tools,
worktrees, configuration, and provider/MCP credentials remain on the daemon
host. To use OpenAI browser authorization or MCP browser OAuth, open a local
integration on that host as the daemon account, using its Unix socket, and
complete the browser callback there. OpenAI device authorization and API keys
can be configured remotely. An already-authorized MCP connection can be used
remotely without opening another browser flow.

For [voice dictation](daemon-protocol.md#voice-dictation), the microphone stays on
the client. Even with an on-daemon model, recordings cross the connection to
`sosd`. Use TLS and keep audio payloads out of proxy logs. Allow WebSocket
messages of at least 2.6 MB for one-minute recordings. All authenticated clients
share the selected model and language. Persist `$XDG_DATA_HOME/sos/models/voice`
and `$XDG_CONFIG_HOME/sos/voice.json` across restarts. Downloads require access to
Hugging Face and its file delivery hosts. Start with Base and an explicit language
on CPU-only hosts. Auto-detection costs an additional encoder pass and Turbo Q5
can take several minutes even for a short clip. The in-memory model and inference
buffers require more RAM than the download size.

## Credentials

Run the daemon as a dedicated OS account. An authenticated integration has the
same authority as a local integration, including the ability to ask the agent to
run commands as that account. Do not use the root account. Give each integration
its own token, created as 32 cryptographically random bytes encoded as lowercase
hex. The server stores only the SHA-256 digest of the **64-character token text**,
one lowercase hex digest per line, in `$XDG_DATA_HOME/sos/daemon-token-digests`
(`~/.local/share/sos/daemon-token-digests` by default). The file must be a regular
file owned by the daemon user with mode `0600`; service startup rejects a missing
or invalid store. An empty store denies all remote access.

Provision a token as the daemon user, in a trusted shell with tracing disabled:

```sh
umask 077
data_dir="${XDG_DATA_HOME:-$HOME/.local/share}/sos"
mkdir -p "$data_dir"
token=$(openssl rand -hex 32)
printf '%s' "$token" | openssl dgst -sha256 -r | cut -d ' ' -f 1 >> "$data_dir/daemon-token-digests"
# Transfer the token variable to the integration through a secure channel.
```

Send `Authorization: Bearer <token>` on the HTTP upgrade to
`wss://sos.example.com/sos`. Do not put tokens in URLs, logs or source files.
For revocation, remove the integration's digest using an atomic file replacement
that preserves the owner and mode. The daemon reopens the file on each upgrade;
revocation blocks new connections immediately but does not disconnect existing
WebSockets. Restart the service if existing connections must be closed as well.

## Deployment example

Example systemd unit, with the daemon and its bundled runtime installed at
`/opt/sos` and a dedicated `sos` user with a writable home and repository access:

```ini
[Unit]
Description=SOS daemon
After=network.target

[Service]
User=sos
RuntimeDirectory=sos
RuntimeDirectoryMode=0700
UMask=0077
ExecStart=/opt/sos/sosd --remote-port 8765 --workspace /srv/sos/workspace /run/sos/sosd.sock
Restart=on-failure

[Install]
WantedBy=multi-user.target
```

Example nginx virtual host. Replace the hostname and certificate paths. Do not
add the Authorization header to any proxy log format.

```nginx
server {
    listen 443 ssl;
    server_name sos.example.com;
    ssl_certificate /etc/nginx/tls/fullchain.pem;
    ssl_certificate_key /etc/nginx/tls/privkey.pem;

    location = /sos {
        access_log off;
        proxy_pass http://127.0.0.1:8765;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Authorization $http_authorization;
        proxy_read_timeout 75s;
    }
}
```
