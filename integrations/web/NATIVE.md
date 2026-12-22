# Native browser architecture

The production Svelte browser uses the shared daemon's
[protocol 7](../../docs/daemon-protocol.md). It is not a terminal renderer. One
GHCR image, `ghcr.io/limpiddorg/sos-web`, contains compiled assets and a native
HTTP/WebSocket server. No Python, Node, nginx, daemon, provider credentials or
workspace checkout is required inside that image.

## Transport and ownership

```text
Browser -> loopback published HTTP/WebSocket port -> Docker web container
        -> mutually authenticated TLS -> native host relay -> Unix socket -> sosd
TUI ----------------------------------------------------> Unix socket -> sosd
```

When a tab selects Remote with `/daemon`, the container instead connects to the
daemon over WebSocket with a verified TLS certificate and an Authorization header.
The same-origin daemon selection request is separate from conversations and is
never replayed. Each tab keeps its target in server memory; browser storage only
keeps a remote-mode marker so a lost remote target does not fall back to Local.

Linux and macOS use the same path. The host relay is necessary across Docker's VM
boundary on macOS; Linux deliberately uses it too rather than maintain another
transport. Docker Desktop supplies `host.docker.internal`; the Linux launcher adds
its `host-gateway` mapping. A local Docker engine is required. Remote Docker
contexts are rejected. Rootless engines and custom Docker networking require
separate verification; there is no fallback to unauthenticated networking.

`src/sos_web/cli.py` retains the ordinary Textual dispatch for `sos`.
`src/sos_web/server.py` parses `sos web` and execs the bundled `sos-web-native`
launcher. Python does not remain as a web server or supervisor. Plain `sos` does
not require Docker and its startup/connection behavior is unchanged.

The native code is isolated under `src/web/`, using Boost.Asio/Beast, OpenSSL and
the existing JSON library. It does not link the agent runtime.
`launch.cpp` owns one uniquely named container and its temporary credentials.
`server.cpp` serves `/` and `/assets/`, accepts `/sos?client=UUID`, and proxies
the bounded `/host/update` control endpoint.
`bridge.cpp` owns protocol negotiation, browser integrations and bounded queues.
`relay.cpp` forwards bytes between authenticated TLS and Unix, without parsing
protocol messages. Global host paths come from `PathResolution`.

Bridge-owned runtime flags, session identities, prompt identities and execution
status use explicit C++ projections, decoded at the protocol boundary. Uninterpreted
daemon documents are retained as serialized forwarding data, not JSON-backed local
state. This preserves opaque extensions without duplicating the daemon's full schema.
Summary progress, retry deadlines, execution start time and pending authorization
IDs/links also use typed projections. Authorization data is transient; no bearer
tokens or API keys are retained in these restore projections.

One TLS/Unix connection is retained per browser-tab UUID, independently of the
browser socket. Refresh only detaches the browser sink. The bridge keeps reading
events and answering daemon heartbeats, then sends current live state and requests
`session.history` on reconnection, after any manual summary finishes, never
`session.attach` on that existing integration. History transfers still streaming
for the previous page are not forwarded to the new one. Accepted mutations are never replayed. A slow browser is disconnected
without blocking heartbeat processing. No offline event log is accumulated.

Pending `bash_prompt.requested` metadata uses the same `live.question` slot as
ordinary questions. Input values are sent once, never cached for restoration.
The bridge correlates `bash_prompt.answered` to its reply and adds `questionId`
for browsers reloaded before the acknowledgement; an older reply cannot clear
a newer prompt. A rejected reply leaves the current prompt available.

Release is explicit. `integration.close` releases only the requesting tab's
integration. Leaving or closing a connected tab asks through the browser's native
unload confirmation; after confirmation, `pagehide` sends `integration.close` with
`reason: "unload"`. The browser cannot distinguish a reload from a close, so the
server keeps that integration for a 10-second grace period: the same tab identity
returning within it resumes, otherwise it is released. Browsers show the native
confirmation only after user interaction with the page; without it, the release is
still sent. Shutdown closes the web-owned connections, never another client's
connection or the shared daemon process. The daemon still applies its own
attachment lease and cancellation rules. Duplicate concurrent tab identities are
rejected; at most 32 integrations are retained until release or shutdown. A tab
that crashes without unloading keeps its integration until shutdown. Loss of
the container/relay loses those integrations; it must not be presented as a
successful resume of an unacknowledged mutation.

## Host startup and security

The relay opens the selected Unix socket only after TLS client authentication.
If absent, it uses the same per-socket `flock` convention as the TUI to start the
bundled daemon. A stale socket may be removed; a regular file or symlink is never
replaced. An existing daemon is neither restarted nor switched into remote mode.
Its workspace configuration, local OAuth behavior and XDG stores remain local.
The host workspace is supplied by the launcher, never by browser input or a
container path. Repositories and provider/MCP credentials are not mounted.

Each launch generates a private ephemeral CA and separate server/client keys.
The signing key is never written. TLS 1.3, client certificates and server hostname
verification are mandatory. Only the client credentials and launch configuration
are mounted read-only. Secrets are not placed in command arguments, environment
variables, browser storage, images or logs. Launch directories are mode 0700 and
keys mode 0600 under `$XDG_STATE_HOME/sos/web/`. Normal shutdown removes them;
an uncatchable crash can leave private files there. Certificates expire after
seven days; restart `sos web` for new credentials rather than disable verification.

The relay and host update control listen on dedicated ephemeral IPv4 ports reachable
from Docker: `127.0.0.1` on macOS, where Docker Desktop and OrbStack forward
`host.docker.internal` to host loopback, and `0.0.0.0` on Linux, where containers
reach the bridge gateway. These are not plaintext or unauthenticated daemon ports:
connections lacking this launch's client certificate cannot reach the Unix socket.
The browser port is published only on `127.0.0.1`. The container is read-only,
uses the invoking user's UID/GID, drops capabilities and has no Docker socket.
Stopping the launcher stops only its own container; closing its terminal (SIGHUP)
stops it like Ctrl+C. Creation and attached startup are separate Docker operations.
The launch records its unique container name before creation. A stop during creation
waits for its acknowledged completion and removes the container without starting it.
An exited Docker CLI does not prove that its container stopped: the launcher still
requests engine-side stop/removal. Only a successful exact-name container listing
proving absence after confirmed creation permits cleanup. Otherwise credentials
and registration remain with `shutdown-failed`, blocking updates until manual cleanup.
A launcher killed with SIGKILL or crashing cannot clean up:
remove its `sos-web-*` container with `docker stop` before updating. Docker remains responsible
for enforcing its configured network/firewall policy.

Host and Origin are checked before WebSocket upgrade or daemon connection.
Lifecycle/configuration requests are server-owned, apart from explicit release.
Frames are limited to 16 MiB. Browser queues allow 1,024 queued frames and 32 MiB,
plus one frame in flight, with a five-second write timeout. Short tool/history
bursts can accumulate without being mistaken for a stalled browser; the byte limit
and write deadline still disconnect a genuinely slow peer without blocking daemon
heartbeats. Closure logs include a timestamp, cause and queue counts, never message
contents or credentials. The daemon write queue
is also bounded. Relay copies use fixed-size buffers and have bounded concurrent
connections and TLS handshake deadlines. Static serving rejects traversal,
symlinks and directory listing. CSP allows local scripts/connections only;
Markdown HTML remains disabled and remote images are not fetched.

Workspace previews use `workspace.image` for images and `workspace.preview` for documents on the existing browser WebSocket,
including through the managed portal. The bridge checks the tab's current `fileKey`,
attached session and allowed file extension. It uses the same private `workspace.file`
reads as local file navigation, rejecting changes to size, device, inode or mtime
between chunks. The 10 MiB limit keeps the base64 reply below the 16 MiB frame
limit. Only the requesting viewer receives the bytes, never conversation history.
Images use an `img` data URL, never inline SVG. The static `/assets/preview.html`
receiver requires a sandbox without same-origin access, a restrictive CSP and a
one-shot `MessageChannel` for self-contained HTML. The app does not receive
commands from the frame. The workspace-file HTTP route still serves inert text.

`workspace.video` is a browser-only request on the same socket, with the same
tab key, session, relative path and 10 MiB checks. It returns one bounded MP4 or
WebM block at the requested offset. The client checks size and file identity
across reads. `/sos-video.js` is a static service worker. It handles only media
requests under `/sos-video/`, adapting the browser's byte ranges to reads from
the originating tab via a `MessageChannel`. The URL contains a random player ID,
not a workspace path or credential. No bytes are persisted, no file route is
opened to embeds, and closing the player detaches the responder. The portal
must serve this worker script from the app origin; it needs no file proxy.

## Browser state

`frontend/src/lib/daemon.ts` validates correlated history fragments and complete
transfers before replacing visible history. Fragments stay private until completion;
they do not notify UI subscribers. A failed or expired transfer is removed by request
ID, preserving the last complete history and drafts. Secondary read failures do not
block input; a failed blocking history requires explicit reconnect. Transfers have
a two-minute deadline in addition to the shorter connection-restoration deadline.
Incomplete transfers fail explicitly;
mutations reject on disconnection and are never automatically retried.
The connection dialog retains the WebSocket close code in the error tooltip.
Rejected background reads cannot overwrite that diagnosis or introduce stale
errors after reconnection.
A running container or daemon does not imply that a browser WebSocket is connected.

Unexpected socket loss retries automatically with the same tab UUID. The first
retry waits 500–1,000 ms; exponential backoff with jitter caps the delay at 30 s.
Only ten seconds of stable, restored connectivity reset the backoff. A single
attempt owns the socket and timers; `Retry` and returning to the foreground
replace a scheduled retry, never start a concurrent handshake. A connected tab
refreshes `session.list` on return and reconnects if the socket stays silent for
five seconds. Handshake and snapshot deadlines are 15 s and 30 s;
the bridge's wait for a manual summary is respected. Loopback recovery does not
depend on `navigator.onLine`. Release, page unload and disposal stop retries, as do
normal closure, explicit protocol/policy rejection and malformed snapshots.
Pre-upgrade HTTP failures are opaque to the WebSocket API and therefore remain
retryable transport failures; the browser cannot diagnose them as protocol errors.

The last snapshot and local drafts remain mounted while disconnected. Mutations
stay blocked until a complete correlated bridge snapshot (and, for Implement,
current review state) has arrived. Rejected pending requests are never queued or
replayed, including approvals, Bash input, undo/redo and messages. The bridge's
existing attachment takes precedence. If it has none, a visible tab requests
`session.attach` once for its previous session ID, also kept in sessionStorage
under the tab identity. A refusal keeps the old view non-actionable and offers
`Retry` to repeat just the attachment on the existing socket. A new chat, provider
or daemon switch, explicit disconnect or refused attachment clears the saved ID.

Undo/redo transfers must match the pending navigation request and attached session.
Their first record restores the draft and is excluded from displayed history;
captured images are validated before committing either view. Timeouts disconnect
rather than expose a stale usable history after a possible file mutation.
Step-review and revision-planning histories remain separate, with independent
status/error state. Acknowledgement is not response completion.

`LiveApp` owns navigation, drafts, attachments and the local next-message queue.
Permission, MCP, provider and model dialogs use existing daemon requests, never
new host command endpoints. MCP OAuth resumes by polling its frozen identity:
even listing MCPs is deliberately refused by the daemon while that flow is active.
Provider selection clears the attached browser session just as it detaches in sosd.
Conversation,
Activity, Implement and diff components retain their existing responsibilities.
Construction, read-only review and explicit human import remain distinct.
Historical views use daemon snapshots with no checkout fallback.
The bridge opts into lightweight implementation projections at configuration time.
Progress carries descriptors, not duplicated patch/snapshot contents. The browser
loads a selected archived version and individual diff only when opened, keeps a
bounded diff cache, and ignores late replies for another selection. Only the browser
requests `implementation.state` after reconnect history, not the bridge as well.

Tab identity and update-return metadata live in sessionStorage. Drafts and attachment bytes remain in
page memory: leaving or reloading a connected tab asks for native confirmation. Ordinary socket disconnection does not.
Sending clears only the acknowledged draft, not subsequent typing. Review drafts
survive tab switches. Saved image metadata remains escaped filename/type labels.
Discussion sends offer Undo for the daemon's remaining five-second window.
On `message.retracted`, clear cached live state and restore the sender's drafts.
Daemon-queued input joins the next safe tool boundary or continues as a new turn
after a successful reply. Never resend a consumed pending message. Client-only
queued drafts wait for success and history restoration; failures restore the draft.
Recap idle periods use a monotonic client timer, not saved timestamps.

Historical syntax runs in a short-lived worker with whole-document lexical state,
size/time bounds and a plain-text fallback. `highlight.js` escapes source before
producing markup; source HTML is never trusted. It reads no current-checkout files
and makes no network requests. Highlighting changes colors, not line geometry.
Replacing a diff object with equal path/content does not restart the worker. Large
side-by-side files initially render hunks and context, with full preserved plain text
available explicitly instead of hundreds of thousands of line/gutter elements.

## Host updates

Public web update offers remain disabled behind `WEB_UPDATES_VERIFIED` until the
public installer serves protocol 1 and a real release-to-release upgrade is verified.
The transport and handoff below remain covered by isolated tests, not offered as a
validated public update path.

`host_control.cpp` belongs to the native launcher, not to the daemon or its
conversation protocol. It uses a separate ephemeral port with the same per-launch
TLS 1.3 mutual authentication. The HTTP proxy requires the exact Host and Origin,
a JSON POST and a 4 KiB body limit. Only `update.status` and
`update.start { offerId }` cross the browser boundary. No URL, executable, arguments,
workspace or installation destination is accepted from the browser.

A packaged one-shot helper reuses Textual's stable release discovery. The native
launcher stores an offer identity and private restart configuration outside its
temporary credentials directory. The helper execs Bash before running the existing
installer so installation survives shutdown of SOS processes. Repeated starts for
the same offer return its state, without rerunning the installer. Lost replies
lead to bounded status polling, never mutation replay.

The installer prepares the verified host archive and pinned web image first. Its
activation marker prevents new web launches; sosd itself refuses new integrations
and startup during switching, for the TUI and the web alike. Registered launchers in the current XDG state profile are stopped over
authenticated control, never by signalling a stored PID. Shutdown waits for their
containers; an unconfirmed container shutdown blocks activation and leaves explicit
manual-cleanup diagnostics. A container that already exited, for example because its
port was taken, does not block updates once Docker confirms its absence (`--rm`). If an
interrupted installer leaves the activation marker, startup errors name the
`.install.lock` directory to remove once no installation is running. The installer then stops the user's exact `sos`/`sosd`
process names and atomically switches the launcher. Only the initiating web launch
is restarted. Separate custom XDG profiles are not enumerated as web launchers.

The browser retains drafts until an explicit reload, with discard confirmation.
After the fresh bridge is connected, update-return metadata can attach the saved
session once. This is not bridge restoration: no accepted generation or tool is
replayed, and ordinary refresh still uses `session.history` on an existing bridge.
Failures are recorded under `$XDG_STATE_HOME/sos/updates/` with an update log; previous
bundle files are retained. The source-only gallery does not call host control.

## Distribution and checks

CMake bundles the TUI, shared daemon, native host helper and `WEB_IMAGE` reference.
The assets live only in the image. Release CI tests both image architectures, then
publishes their manifest and binds the host archives to that exact GHCR digest
before creating the draft release. Development builds require an explicit image
override; they never guess a floating `latest` tag.

Native protocol tests run actual C++ server/relay processes against a controlled
Unix peer; Bash prompt Chromium regressions use that same boundary to control
reload and delayed acknowledgement. The broader Chromium workflows use the real
daemon and deterministic local provider.
`browser_smoke.py --native-only` checks packaged native binaries without claiming
Docker coverage. `container_smoke.py` and the default packaged browser smoke
require a real Docker engine and fail if it is unavailable. Galleries/fixtures stay
in source-only development/tests and are excluded from production assets.
