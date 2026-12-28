# SOS remote deployment

This chart installs a portal and a WebSocket gateway. The portal provisions
one daemon per authorized account. Each daemon has its own persistent volume,
internal Service and integration token store. The TUI does not need Kubernetes
credentials or a browser login: use `/daemon → Remote` with the URL and token
issued by the portal.

Android reply notifications use a [shared push relay](push/README.md). Neither
the portal nor workers need their own relay or Firebase credentials.

Each account runs inside a persistent KubeVirt VM with `sudo`, systemd and
Docker. **KubeVirt and a boot disk template are required**. Prepare the
[VM infrastructure](#kubevirt-workers) before installing the chart.

The portal image builds the SvelteKit dashboard and serves it from FastAPI on
the same origin as sign-in. No separate frontend deployment is needed. The dashboard
shows independent VM and daemon power controls and provides copy controls
for the endpoint and newly created integration tokens. The dashboard API is
described at `/openapi.json`; its operations require the portal session cookie,
and mutations require the CSRF value returned by `GET /api/daemon`.

## Install on an existing cluster

Use a Kubernetes namespace dedicated to this release, a NetworkPolicy-capable
CNI, a WebSocket-capable Ingress controller and a `ReadWriteOnce` storage class
that supports PVC cloning. The portal also needs a dedicated 1 GiB volume for
[portal sessions](#portal-sessions). Keep the Kubernetes API and worker Services
private. The chart does not install an identity provider, an ingress controller,
DNS records, a storage driver or a certificate issuer.

1. Choose a published chart version. Release charts use the matching portal and
   daemon images by default (`linux/amd64` and `linux/arm64`). Leave `images` out
   of your values file unless you intentionally want to override the defaults.

2. To enable SSO, configure an OIDC confidential client with the redirect URI
   `https://portal.example.net/oidc/callback`, authorization code flow and PKCE
   (`S256`). The ID token must include `sub`, `email` and `email_verified`. Keep
   the issuer stable; changing the issuer or subject makes the account a
   different identity. `identity.allowedEmails` lists the verified accounts
   permitted to sign in. Use an issuer where only administrators can create or
   reassign the allowed account identities.
   For native sign-in instead of or alongside SSO, point
   `identity.localAccountsSecret` at a Secret with an `accounts.json` key. The
   file maps lowercase usernames (or e-mail addresses) to Argon2id password
   hashes. Provision accounts outside the portal, use strong unique passwords,
   and rate-limit `POST /api/auth/login` at the ingress before enabling password
   sign-in on an exposed deployment. Restart the portal after changing the file.
   Native and OIDC accounts remain separate even if their names match.
3. Point `portal.example.net` and `*.workers.example.net` at the ingress
   controller. Supply a TLS Secret covering both names. Configure the controller
   to redirect HTTP to HTTPS, preserve WebSocket upgrades and keep connections
   open for at least 75 seconds. The client must trust the TLS certificate.
4. Provision the identity Secret in the same namespace as the release, through
   your usual secret manager or from private files. `session-key` should be a
   cryptographically random value of at least 32 characters. The
   `oidc-client-secret` is only needed with OIDC. Keep secrets out of Helm values
   and Git.

   ```sh
   kubectl create namespace sos
   kubectl -n sos create secret generic sos-identity \
     --from-file=oidc-client-secret=/secure/path/oidc-client-secret \
     --from-file=session-key=/secure/path/session-key
   kubectl -n sos create secret tls sos-tls \
     --cert=/secure/path/tls.crt --key=/secure/path/tls.key
   ```

5. Copy `values.example.yaml` and replace the example values. Set the ingress
   and DNS pod selectors to match your cluster. Review pod, node and Service
   CIDRs against `daemonEgress.except`. Install with Helm:

   ```sh
   helm upgrade --install sos oci://ghcr.io/limpiddorg/charts/sos-remote \
     --version 0.3.0 --namespace sos -f values.yaml --wait
   ```

   Replace `0.3.0` with the published version you want. To upgrade, keep the same
   release name, namespace and values file, and change `--version`. For a private
   OIDC CA, optionally set `identity.caSecret` to a Secret containing `ca.crt`.

## KubeVirt workers

Upgrading from a pod-based release is **not an in-place migration**. Use a
separate release, namespace and hostnames. Old workloads are not stopped or
migrated, and old data volumes are never treated as boot disks. Back up the
old data and stop the old workers before retiring the old release. Re-pair
clients using the new endpoint and keys.

Before installing in the VM namespace:

1. Install [KubeVirt](https://kubevirt.io/user-guide/cluster_admin/installation/)
   separately. Check `kubectl get crd virtualmachines.kubevirt.io` and
   `kubectl get nodes -o custom-columns='NODE:.metadata.name,KVM:.status.allocatable.devices\.kubevirt\.io/kvm'`.
   At least one matching node needs hardware virtualization and available KVM
   devices. Check `/dev/kvm` on the **node**, not inside the portal pod.
2. Use a CSI driver supporting same-namespace PVC cloning. Prepare an offline,
   bound `Filesystem` PVC with a pristine Ubuntu 24.04 cloud image matching the
   worker architecture. The volume must contain a writable raw `disk.img` owned
   by UID 107 at its root, not a qcow2 file. For example, on a preparation
   machine verify the official Noble cloud image checksum and signature, then
   use `qemu-img convert -O raw noble-server-cloudimg-amd64.img /mnt/base/disk.img`
   and `chown 107:107 /mnt/base/disk.img` on the mounted source volume. Unmount
   it before use. Never boot or customize that disk with user data. Set
   `storage.size` to the source PVC size and use the same storage class.
3. Allow public Ubuntu package mirrors (including Universe), HTTPS to
   `packages.mozilla.org` and DNS from the guest. Keep the LAN, node addresses,
   API and metadata endpoints blocked.
   Verify CNI enforcement for KubeVirt masquerade networking. The VM's only
   forwarded port is private SSH from relay pods and, when Terminal is enabled,
   the portal. Do not expose it via ingress.

Add this to the normal release values, replacing the PVC and class names:

```yaml
kubevirt:
  sourcePVC: ubuntu-noble-base
  architecture: amd64
  cores: 2
  cpuRequest: 100m
  memory: 2Gi
storage:
  className: my-cloning-csi
  size: 20Gi
terminal:
  enabled: true
```

CPUs are shared. Guest memory is reserved by default, plus KubeVirt overhead.
An explicit `kubevirt.memoryRequest` below `memory` enables overcommit with a
risk of VM eviction or termination during peaks. VM settings apply to newly
provisioned machines.

The first login clones the system disk and starts a VM. Cloud-init creates
`sos` with **passwordless sudo**, installs Docker and Compose, and configures
per-worker SSH keys. Treat all agent commands as capable of administering that
VM. The guest has no portal or cluster credential. Keep its immutable `-vm`
Secret with the disk. Changing guest SSH access or its host key can prevent
reconnection. Maintain guest OS updates separately from SOS releases.

The worker Deployment runs a non-root relay, not the user's code. It pins the
guest host key, transfers `sosd` from the selected daemon image, forwards the
local transports and streams token digest changes. Use compatible daemon
images containing the bridge scripts. Terminal opens in the VM. Logs and
restart counts describe the supervised connection, not guest kernel events.
RAM usage is the KubeVirt compute container including overhead; the displayed
capacity is guest RAM. `GET /api/daemon` returns `vm_status` for the machine
and `status` for the daemon. The first visit starts both. After that:

- **Stop daemon** (`POST /actions/stop`) closes SOS connections and stops
  `sosd`, leaving Linux, Terminal and independent services running. **Start
  daemon** (`/actions/start`) requires a running VM. **Restart** and image
  changes restart the daemon, not Linux.
- **Stop VM** (`/actions/stop-vm`) stops the daemon, terminal and guest services.
  **Start VM** (`/actions/start-vm`) boots only Linux. Opening the dashboard or
  terminal does not restart a stopped daemon. A paired mobile client may request
  daemon startup on a running VM, but cannot power on a stopped VM.
- **Delete VM disk** requires both to be fully stopped and removes the entire
  disk. The next VM start clones a fresh disk. Stop VMs before uninstalling;
  worker resources are not Helm-owned.

To verify on a test account, watch `kubectl -n sos-vm get vm,vmi,pvc,pods`
during first login. Allow several minutes for package installation. In Terminal,
check `sudo -n id`, `docker info` and `docker compose version`. Create a marker
with `sudo touch /etc/sos-persistence-test`, stop the daemon and confirm the
terminal still works. Stop the VM, wait for the VMI to disappear, start the VM
and verify the marker remains. Start SOS and verify a remote connection with a fresh
integration key and rejection on a new connection after revocation propagates.

### Agent desktops

Cloud-init installs Xvnc, XFCE, the applications and capture tools in **new
guests**, not in the relay container. The worker delivers `sos-desktop-mcp` and
`sos-desktop.sh` alongside `sosd`. No display manager, desktop session, MCP
connection or VNC port starts at login. The X server uses local cookie
authentication, no TCP or RFB listener and no VNC input.

The [guest installer](portal/install-desktop.sh) checks the SHA-256 of Mozilla's
APT key, scopes it to Mozilla's signed repository and pins native Firefox rather
than Ubuntu's Snap transition package. If installation fails, cloud-init does
not mark the guest ready. Inspect `/var/log/cloud-init-output.log`; on a key
rotation verify the replacement independently before updating the checksum.
Maintain guest packages, including Firefox, separately from SOS upgrades.

An **existing** Ubuntu 24.04 VM does not rerun cloud-init on a daemon upgrade.
From a trusted checkout of the matching release inside that guest, run once:

```sh
sudo apt-get update
sudo bash deployment/k8s/portal/install-desktop.sh
```

Run `bash deployment/k8s/daemon/smoke-desktop.sh` as the non-root guest user
from that checkout to test a real display, launchers, default handlers and
keyboard input to a local page in Firefox. No external website or model is
required. The test uses a disposable workspace under `build-ai/`.

With a vision-capable model in Slop, ask the agent to start its desktop, inspect
the screen, test an application and stop. The terminal starts in the workspace.
The XFCE panel offers the terminal, Thunar, Firefox (HTTP, HTTPS and HTML),
Mousepad (text), Ristretto (images) and Atril (PDFs). The desktop gets a
temporary home, XDG directories and Firefox profile. Welcome prompts and data
submission are disabled without recording consent to terms. Save files you want
to keep in the workspace before stopping. The desktop also closes at the end of
the agent's turn or after 10 minutes without a desktop MCP call, even with the
viewer open. The desktop retains the VM user's
filesystem access, network and privileges; it is **not a sandbox**. Keep
secrets off screen: agent captures go to the model and session history. Web and
mobile users can select **Desktop is open** in the conversation to watch without
taking control. Live frames stay out of chat and history. No VNC port or public
viewer URL is exposed. See [desktop MCP lifecycle](../../docs/mcp.md#agent-desktop).

## Release publishing

A `vX.Y.Z` Git tag publishes the images
`sos-remote-portal` and `sos-remote-daemon` and the OCI chart `charts/sos-remote`
under `ghcr.io/limpiddorg`, all with version `X.Y.Z`. The GitHub release draft
requires successful publication of these packages, not a kind cluster smoke test.

On the first publication, mark all three packages **Public** in their GitHub
package settings. No separate Helm repository or `helm repo add` is needed.

## Development images

In GitHub Actions, choose **Publish dev images** → **Run workflow** on `main`.
It uses the repository's `GITHUB_TOKEN` to publish Linux AMD64 and ARM64 images
to the same public GHCR packages. It does not create a Git tag, GitHub release
or Helm chart, or connect to a cluster.

The run summary lists a `dev-<short SHA>` tag shared by all three images. Use
that tag to pin a build or roll back. The floating `dev` tag is updated only
after all three commit tags have been verified. With `IfNotPresent`, a node
may reuse a cached `dev` image even after a restart.

To opt in with a compatible chart, override the three image values together
in your own Helm values file. Replace `abcdef0` with the seven characters from
the run summary:

```yaml
images:
  portal: ghcr.io/limpiddorg/sos-remote-portal:dev-abcdef0
  daemon: ghcr.io/limpiddorg/sos-remote-daemon:dev-abcdef0
  web: ghcr.io/limpiddorg/sos-web:dev-abcdef0
```

Helm does not upgrade existing workers. Update their daemon and web images
explicitly when ready to interrupt active runs.

## Lifecycle and isolation

### Portal sessions

Password sign-in keeps the browser signed in for one week of inactivity by
default. Authenticated use of the portal or managed web app renews that window.
Background dashboard polls and WebSocket heartbeats do not count as activity.
Signing out revokes that login and closes its web app and terminal connections.
Set `identity.sessionDurationSeconds`
to an integer from `1` to `34560000` (the 400-day browser cookie limit); the
default is `604800`. OIDC sessions keep their fixed one-hour lifetime. This
setting does not change mobile device keys or integration token lifetimes.

The chart sets `SESSION_DURATION_SECONDS` and stores the portal's SQLite database
at `SESSION_DB_PATH` (`/var/lib/sos/sessions.sqlite`). Only the portal mounts the
release's `<release>-sos-sessions` PVC, even when managed web is disabled. Use a
`storage.className` (or cluster default) that supports SQLite file locking and
allows writes by the portal's `fsGroup` 10001. Keep one portal process and one
replica with the `Recreate` strategy. Preserve both the PVC and the identity
Secret's `session-key` across restarts and upgrades to keep logins valid.
The first upgrade from an in-memory portal requires a fresh sign-in.

### Mobile connections

[SOS Mobile](../../integrations/mobile/README.md#connect-and-verify) can pair
with a local password account. It uses the dashboard session and CSRF token to
request a 30-day integration token (`POST /actions/issue` with `mobile=1` and
`expires_in=30`). Each pairing occupies one token slot, including after renewal.
Only the daemon token digest and expiry are projected into the worker.

The app receives a separate device key for `POST /api/mobile/connect` and
`POST /api/mobile/revoke`. These requests use the device key as a bearer token
and a URL-encoded `username`, not the dashboard cookie. The key can start that
account's stopped daemon on a running VM, retrieve or renew its own token, or revoke itself.
It cannot establish a dashboard session. Keep the `Authorization` header out of
logs and rate-limit these routes at the ingress.

The device key remains valid until revoked, independently of password changes,
portal logout and daemon token expiry. To unpair a lost device, revoke its
**SOS Mobile** entry under **Connection**. This prevents renewal immediately;
existing daemon connections and Secret propagation follow the rules below.
Disconnect or revoke paired devices before stopping a worker that must stay
stopped: a reconnecting app can start it again.

### Session recovery

Set `sessionRecovery.enabled: true` to let a replacement daemon continue active
turns in the background without waiting for a client. This is off by default:
resuming can use provider credits and run tools under the current permissions.
Use a compatible daemon image. After changing the Helm value, **Stop** and
**Start** existing workers in Overview to apply it; Helm does not own those
Deployments. This first Stop ends any work already running.

- A crash, eviction, **Restart** or image change keeps the same recovery epoch
  on the worker Deployment. **Stop** followed by **Start** changes it, so even
  a forced shutdown cannot resume work from before the Stop.
- The daemon continues from the session journal, not by resending the last user
  message or replaying tool calls. An interrupted tool may have partial effects.
  Unverified edits block automatic recovery. Implement resumes through its normal
  construction checks and still requires human validation.
- Idle, cancelled and finished turns do not run. Work waiting for approval, a
  question or a Bash prompt stays paused for manual continuation. Old prompts
  and temporary grants are not restored. Queued drafts, reviews, BTW chats and
  terminal processes are not restarted.
- Each accepted turn gets one automatic recovery attempt. After another crash
  during the same turn, or if its workspace or provider is unavailable, reopen
  the session and inspect it before continuing manually.

### Managed web app

Set `webapp.enabled: true` and `webapp.tlsSecret` to a Secret in the chart's
namespace. The browser opens **Open webapp** below **Terminal** in a new tab at
`/webapp/` on the portal origin. No Integration Key, worker DNS entry or separate
browser certificate is required. The portal uses the signed-in account to select
the worker. Logout and session expiry close the web integrations for that login;
this can stop active web work, but does not revoke external Integration Keys.

Preserve `Sec-WebSocket-Protocol` on `/webapp/ws`. The page uses a random
in-memory ID and increasing attempt number to replace its own stale connection
without allowing a duplicated tab to displace it. Portal logs correlate attempts
with an opaque ID and report rejection reasons, connection lifetimes and close
codes. Keep WebSocket headers and query strings out of ingress logs.

Use the matching release versions of `images.portal`, `images.web`, and the daemon
images. For a worker created before managed web, choose a compatible daemon image
if necessary, then stop and start the worker explicitly from Overview. This updates
the worker template without deleting volumes, sessions or existing Integration Keys.
Enabling the Helm setting does not restart existing worker deployments.

Provide these Secret keys:

| Key | Purpose |
| --- | --- |
| `workers-ca.pem`, `workers-ca-key.pem` | Dedicated CA and signing key used by the portal to issue a server certificate for each worker's private Service DNS name. |
| `portal-ca.pem` | Separate dedicated trust root used by workers to authenticate the portal client. Do not issue other clients from this CA. |
| `portal.crt`, `portal.key` | Portal client certificate (clientAuth) and private key. |

Use an unencrypted PEM signing key in that Secret. Keep both CAs dedicated to a
single release, manage expiry and rotation as deployment operations, and restrict
access to these Secrets. The portal does not put internal credentials in the
browser. Serve the portal and web app as one browser trust boundary; assets come
from the chart's trusted web image, not from user worker pods. Portal restarts
interrupt WebSocket connections but preserve valid [portal sessions](#portal-sessions).
The local kind setup generates its own test-only certificates automatically.

- The first authorized visit starts the daemon. A visit after explicit Stop
  does not start it again. Stop ends current connections and executions, but
  keeps the workspace, saved sessions and daemon settings on the volume. Closing
  a TUI does not stop the daemon.
- Overview can restart the daemon or change its image without deleting data.
  Set `images.daemonOptions` to the additional trusted image references users may
  select; `images.daemon` is always allowed. Changing the image or restarting
  interrupts active runs. Use compatible image versions for existing volumes.
- **Logs** shows uptime, restarts, RAM (when metrics are available) and the last
  container exit in the current pod. Overview links to **Previous** after an
  abnormal exit. `OOMKilled` comes from Kubernetes, not an inference from exit
  code 137. Replacing or deleting the pod resets this history.
- `GET /api/daemon/logs?source=current` reads up to 200 lines (64 KiB) from the
  signed-in account's `daemon` container. **Current** refreshes every five seconds
  while visible unless paused; `source=previous` requests the last terminated
  container if Kubernetes still retains it. The portal returns timestamped, known
  daemon events only, not raw exceptions, tool output or conversation text. It
  stores no log archive. Upgrade the chart with the portal image to grant its
  namespaced `get` on `pods/log`; this does not require Terminal or `pods/exec`.
- Set `terminal.enabled: true` to add the **Terminal** tab. The portal uses
  SSH with the signed-in account's pinned guest host key, not `pods/exec`.
  The shell opens in `/data/workspace` or the guest home during initial setup.
  The connection ends when you leave the tab, the VM stops, or the session expires.
- **Delete VM disk** requires explicit confirmation. It deletes the PVC.
  Integration tokens and the selected image are unchanged. Physical storage
  cleanup is governed by the storage class's reclaim policy.
- Integration tokens are shown only on creation. The portal stores token labels,
  masked prefixes, expiry timestamps and SHA-256 digests, not full bearer tokens.
  Existing tokens keep their original unlimited lifetime. Expiration blocks new
  connections without disconnecting an already connected client. Before issuing
  a token with an expiry, restart the worker with an image that supports expiry;
  older daemon binaries reject a token store containing any timed entries.
  Revocation is eventual because it waits
  for the projected Secret to update. It blocks new connections, not an already
  connected client. Stop the daemon to disconnect all integrations immediately.
- Removing an address from `identity.allowedEmails` blocks access to the portal
  once its deployment restarts with the new list; it does not revoke existing
  daemon tokens. To suspend a user immediately, also stop their Deployment. To
  remove access before restarting it, replace its token Secret with an empty
  store (`digests` empty, `tokens` set to `{}`).
- Relay pods run non-root, without Kubernetes API tokens or host mounts.
  The daemon listens on the VM's loopback; the SSH relay forwards that port
  to the gateway. NetworkPolicy allows cluster DNS and public
  IPv4 egress from workers by default, not the configured private networks.
  Verify enforcement and node/API/metadata isolation on the destination CNI.
  Ingress-to-relay hops use plain HTTP/WebSocket inside the trusted cluster.
- The portal has namespaced permission to create workloads and manage their
  token Secrets. Keep unrelated workloads and credentials out of its namespace.
  The portal does not use cluster-wide permissions.
- Worker workloads and volumes are not Helm-owned. `helm uninstall` removes
  the portal, its session PVC and the gateway, not the workers or their data.
  The daemon NetworkPolicy is retained so remaining workers stay isolated. Stop
  workers before uninstalling, and use the `sos.dev/worker` label to identify
  per-user resources for administration. Deleting the namespace or a PVC may
  delete user data. Keep the release name, issuer and daemon domain stable.
  To roll existing daemon instances to a new image, update their Deployments
  explicitly; changing chart values updates the image used for new instances.

## Local end-to-end verification

Prerequisites: Docker, `kind` v0.31 or later, Helm 3, `kubectl`, Python 3,
OpenSSL, `curl` and `uv`. The Make targets also look in
`build-ai/k8s/bin/` for locally installed tools. Run from the repository root:

```sh
make chart up
UV_PROJECT_ENVIRONMENT="$PWD/build-ai/tui-venv" \
  uv sync --project integrations/tui --frozen --no-default-groups
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=integrations/tui/src \
  build-ai/tui-venv/bin/python deployment/k8s/local/smoke.py
```

The setup installs the actual chart in a dedicated `kind` cluster with KubeVirt,
Traefik, native password sign-in and a TLS certificate on loopback port 18443.
Only this test cluster allows software emulation. Allow time and disk space to
download Ubuntu and boot three guests. The kind local-path driver cannot clone
PVCs, so `seed.py` prepares the three test disks ahead of time. Recreate the
test cluster after disk deletion. Test CSI cloning separately on your cluster.
It also installs Metrics Server if the cluster does not already provide the resource
metrics API. This local installation skips kubelet certificate verification for kind;
the portal chart does not install Metrics Server. On other clusters, the portal shows
RAM usage when the resource metrics API is available and the limit alone otherwise.
Generated credentials,
certificates and kubeconfig stay in `build-ai/k8s/`; do not share them. The smoke
runner resolves its test names in-process, without editing the host DNS or
turning off certificate verification. It exercises native sign-in, portal authorization,
the terminal's account and origin checks, TLS with the SOS daemon client, token
and network isolation, session attachment, token expiration and revocation, and
persistence across Stop/Start and an image change. It uses a fixture provider and two local daemon images with the same
binary and distinct image IDs; no external model credentials are needed.

### Open the local portal in a browser

Add this entry to your local hosts file (`/etc/hosts` on macOS and Linux):

```text
127.0.0.1 portal.sos.test
```

Trust `build-ai/k8s/tls.crt` in a browser profile used for local testing, then
open <https://portal.sos.test:18443> and sign in with `admin` / `admin`. This
account exists only in the loopback test setup. It can manage its own daemon,
not other users' daemons. Never expose this test portal on the network.
If upgrading a test cluster that used Dex, local accounts get new daemon identities;
existing Dex-owned volumes are not migrated or deleted.

To connect SOS manually, add the hostname shown in the daemon endpoint to the
same hosts file, also pointing to `127.0.0.1`. Start the TUI with
`make chart sos` to load the local chart certificate, then use `/daemon → Remote`
with the endpoint and a token issued by the portal.

For the web client, run `make chart web` and use `/daemon` with the worker URL
and token issued by the portal. The web server resolves the worker through kind's
Docker network; no worker hostname entry or browser trust change is needed for
the web client. If a freshly issued token is rejected, wait for the projected
Secret to update and try again. The portal itself still needs the setup above.
Run `make web down` to stop the web client without deleting the cluster.

Run `make chart down` to delete the local test cluster and its data. It does not
operate on a remote cluster or on the Docker Compose stack.
Remove the generated files in `build-ai/k8s/` separately when no longer needed.
