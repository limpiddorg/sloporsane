# SOS remote deployment

This chart installs a portal and a WebSocket gateway. The portal provisions
one daemon per authorized account. Each daemon has its own persistent volume,
internal Service and integration token store. The TUI does not need Kubernetes
credentials or a browser login: use `/daemon → Remote` with the URL and token
issued by the portal.

Android reply notifications use a [shared push relay](push/README.md). Neither
the portal nor workers need their own relay or Firebase credentials.

The portal image builds the SvelteKit dashboard and serves it from FastAPI on
the same origin as sign-in. No separate frontend deployment is needed. The dashboard
shows daemon readiness, lets users start or stop it, and provides copy controls
for the endpoint and newly created integration tokens. The dashboard API is
described at `/openapi.json`; its operations require the portal session cookie,
and mutations require the CSRF value returned by `GET /api/daemon`.

## Install on an existing cluster

Use a Kubernetes namespace dedicated to this release, a NetworkPolicy-capable
CNI, a WebSocket-capable Ingress controller and a `ReadWriteOnce` storage class
that supports the pod's `fsGroup`. Keep the Kubernetes API and worker Services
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

## Release publishing

Pull requests to `main` and pushes to `main` build local images and run the kind
smoke test without publishing. A `vX.Y.Z` Git tag publishes the images
`sos-remote-portal` and `sos-remote-daemon` and the OCI chart `charts/sos-remote`
under `ghcr.io/limpiddorg`, all with version `X.Y.Z`. The release workflow checks
that the chart installs on a fresh kind cluster without registry credentials or
preloaded SOS images before it creates the GitHub release draft.

On the first publication, mark all three packages **Public** in their GitHub
package settings. If the anonymous installation check has already failed because
the packages were private, rerun the failed jobs after changing visibility. No
separate Helm repository or `helm repo add` is needed.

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

### Mobile connections

[SOS Mobile](../../integrations/mobile/README.md#connect-and-verify) can pair
with a local password account. It uses the dashboard session and CSRF token to
request a 30-day integration token (`POST /actions/issue` with `mobile=1` and
`expires_in=30`). Each pairing occupies one token slot, including after renewal.
Only the daemon token digest and expiry are projected into the worker.

The app receives a separate device key for `POST /api/mobile/connect` and
`POST /api/mobile/revoke`. These requests use the device key as a bearer token
and a URL-encoded `username`, not the dashboard cookie. The key can start that
account's stopped daemon, retrieve or renew its own token, or revoke itself.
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
from the chart's trusted web image, not from user worker pods. Managed web requires
one portal process and one replica. Portal restarts invalidate logins when enabled.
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
- Set `terminal.enabled: true` to add the **Terminal** tab. This grants the
  portal namespaced `pods/exec` permission; use a dedicated namespace. The
  portal opens a non-root shell in the signed-in account's running daemon,
  starting in `/data/workspace`. The root filesystem stays read-only. Save
  project dependencies in the workspace or user tools under `$HOME` to keep
  them across pod replacements. Use a custom daemon image for system packages.
  The terminal connection ends when you leave the tab, the pod stops, or the
  portal session expires. It does not start the daemon.
- **Delete volume** is separate and requires a fully stopped daemon and explicit
  confirmation. It deletes the PVC; the next start provisions an empty one.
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
- Pods run non-root, without a Kubernetes API token, without host mounts and
  with resource limits. The daemon listens on the pod's loopback; a sidecar
  exposes it only to the gateway. NetworkPolicy allows cluster DNS and public
  IPv4 egress from workers by default, not the configured private networks.
  Verify enforcement and node/API/metadata isolation on the destination CNI.
  The ingress-to-daemon hops are plain HTTP/WebSocket inside the cluster. Run
  this on a trusted cluster: separate pods are not a hostile-code sandbox.
- The portal has namespaced permission to create workloads and manage their
  token Secrets. Keep unrelated workloads and credentials out of its namespace.
  The portal does not use cluster-wide permissions.
- Provisioned workloads and volumes are not Helm-owned. `helm uninstall`
  removes the portal and gateway, not the provisioned workloads or data. The
  daemon NetworkPolicy is retained so remaining workers stay isolated. Stop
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

The setup installs the actual chart in a dedicated `kind` cluster with Traefik,
native password sign-in and an isolated TLS certificate on loopback port 18443.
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
