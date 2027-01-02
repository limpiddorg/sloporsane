# Crewmate webhooks

For normal use, configure [managed web](README.md#managed-web-app), including
the dedicated mTLS roots, matching portal, web and daemon versions, and
[persistent portal sessions](README.md#portal-sessions). Users then manage
sources in [Crewmate → Profile](../../docs/crewmate-webhooks.md). No manual
worker setup or `webapp.webhooksSecret` is needed. The portal stores managed
profiles encrypted under `SESSION_KEY` on the sessions PVC. Preserve that volume,
the identity Secret's `session-key` and the public portal origin across upgrades.
Changing the key or origin can prevent loading profiles. Protect backups and
keep one portal process and one replica.

Each Crewmate has one `POST https://<portalHost>/hooks/<publicId>` for its
custom sources. The opaque ID is **not a credential**. Only the portal accepts
public webhooks. Delivery needs no login, Integration Key or open browser and
never starts a stopped worker. Enforce HTTPS, overwrite `X-Forwarded-Proto` with
the actual client scheme, preserve raw JSON, rate-limit requests and exclude
bodies, headers and query strings from logs. Synchronize clocks.

Profile requests require a signed-in browser, the portal origin and a matching
`X-SOS-Managed` session binding. Preserve these headers on the managed app.
Keep the worker's mTLS endpoint private. Only the portal opens the dedicated
connection for [provisioning and delivery](../../docs/daemon-protocol.md#portal-webhooks).
Do not forward these commands from browser WebSockets, even for static hooks.
The daemon maintains a private `$XDG_DATA_HOME/sos/webhooks/<crewmateId>.json`
policy. After deletion, the portal removes the managed profile and releases
its routes when the worker confirms `crewmate.webhookMissing` on configuration
or delivery, not merely because the worker is unreachable.

## Slack app

Configure **one app per portal**, not one per Crewmate. Without this optional
app, Slack setup is disabled but signed JSON still works. Each Slack workspace
can link to one SOS account on this portal. That account can connect multiple
Crewmates in distinct channels. The installer, bot and authorized sender must
still be channel members at delivery and reply time. Disconnecting a Crewmate
does not uninstall the app from Slack.

1. Create a Slack app in a test workspace where app installation is allowed.
   Under **OAuth & Permissions**, add the redirect URL
   `https://<portalHost>/slack/callback` (`GET`). Use the exact public portal
   origin including any nonstandard port. Add bot scopes `app_mentions:read`,
   `channels:read`, `groups:read`, `users:read` and `chat:write` for mentions,
   channel and people selection and thread replies. Use workspace installation
   without Slack token rotation, not an enterprise install. No user tokens or
   message history subscriptions are needed. Granting `chat:write` does not
   enable replies in Profile.
2. From **Basic Information → App Credentials**, provision a dedicated Secret
   in the release namespace through a secret manager. Its `slack.json` key is
   a JSON object with these four strings (blank placeholders only):

```json
{"appId":"","clientId":"","clientSecret":"","signingSecret":""}
```

3. Set `webapp.slackSecret` to the **Secret name**, not its contents. This
   requires `webapp.enabled: true`. Only the portal mounts `slack.json`, read-only
   at `SLACK_APP_FILE=/etc/sos-slack/slack.json`. Restart it after Secret edits.
   Never put credentials in Git, Helm values, arguments or chat. Do not supply
   a bot token: the portal gets it during authorized installation.
4. In **Event Subscriptions**, set the Request URL to
   `https://<portalHost>/slack/events` (`POST`), let Slack verify it, subscribe
   to the bot event `app_mention` and save. Use this shared signed endpoint, not
   a Crewmate's custom URL. Reinstall after scope changes if prompted.
5. Follow the [Slack test](../../docs/crewmate-webhooks.md#test-with-slack).
   The portal needs HTTPS access to Slack. For opted-in replies, the worker
   must reach `POST https://<portalHost>/slack/mcp` over verified HTTPS. This
   endpoint accepts a single-use reply grant (15 minutes), not a Slack
   token or portal login. It offers only `slack_reply({text})` and posts as the
   bot. Do not expose a worker MCP server or relax private network isolation.

## Legacy static routes

Static hooks and Profile can coexist. For the same account and Crewmate, Profile
reuses the existing static URL. Keep that public ID stable. Profile does not
edit or revoke static sources. A channel already assigned to a static Slack
source cannot be selected in Profile. Do not reuse the managed app's signing
secret for a static source or worker key.

### Setup

1. Configure managed web, storage and ingress as above.
2. Start the intended worker manually. Follow the [daemon and MCP guide](../../docs/crewmate-webhooks.md#legacy-configuration) for its private configuration and reply authorization. The account ID is the opaque `u-…` worker name in its daemon endpoint. Use its stable Crewmate ID in the managed launch workspace, not a display name. Choose a separate random 32-byte key encoded as 64 lowercase hex characters per worker. Use that same string on both sides, not decoded bytes.
3. Have your secret manager provision a portal-only Kubernetes Secret with key `hooks.json`. The example below is a **template**, not valid credentials. Fill the three blank values via masked secret fields (or `getpass.getpass` in a private provisioning tool). Never put values in Git, Helm values, command arguments, chat or session history. No Slack OAuth token belongs here. Generate a fresh public ID, e.g. `python3 -c 'import secrets; print(secrets.token_urlsafe(24))'`.
4. Set `webapp.enabled: true`, `webapp.tlsSecret` as above and `webapp.webhooksSecret` to the webhook Secret **name**. Without that setting static routes are absent. Restart the portal after Secret edits. Remove entries when revoking access, before removing accounts or replacing workers. A changed route or allowlist discards its pending events instead of retargeting them.

```json
[{
  "method": "password", "subject": "alice", "workerKey": "",
  "hooks": [{
    "publicId": "replace-with-random-public-id", "crewmateId": "review",
    "sources": [
      {"kind": "slack", "name": "support", "secret": "", "team": "T1", "app": "A1",
       "channels": ["C1"], "senders": ["U1"], "botUser": "UBOT"},
      {"kind": "json", "name": "builds", "secret": "", "senders": ["ci"], "conversations": ["release"]}
    ]
  }]
}]
```

Use a normalized local account name, or `method: "oidc"`, `subject` set to the issuer's actual `sub` and `email` set to the verified, allowlisted lowercase address. Verify the pairing with the identity provider. The portal derives the worker from release, issuer and subject just as at login. Configure each account once and each Crewmate once within it. Keep source names stable and unique within each hook. Remove unused sources. Signing secrets must be distinct across the entire deployment, including worker keys. Each source needs explicit nonempty allowlists.

In the daemon policy, `key` must match `workerKey`, `account` must be the worker ID, and each `sources` entry must use the same `crewmateId`, `source` (here `support` or `builds`) and `senders`. A Slack reply uses the exact scope `["T1", "C1"]`; use one test channel. The portal never receives the worker's MCP credentials.

### Slack test

In a test workspace where app installation is allowed, create an internal Slack app with bot scopes `app_mentions:read` and, for replies, `chat:write`. Install it, invite the bot to one test channel and record the actual workspace, app, bot user, channel and authorized human user IDs. Use **Basic Information → Signing Secret** as the Slack source secret. Configure replies separately via MCP. Use a bot identity, never the allowlisted human's token.

Enable **Event Subscriptions**, set the Request URL to the hook above and subscribe the bot to `app_mention`. Slack signs the URL challenge too. Reinstall after scope changes if prompted. Mention the bot, then mention it again in that thread. Check the Crewmate Logbook and the reply in the original thread. Avoid overlapping subscriptions: plain `message` callbacks are also supported, but edits, bot messages and echoes are ignored. Free Slack workspaces may have app limits; this needs no Slack workflow builder. Model usage and hosting are separate.

## Signed JSON

POST `application/json` to the Crewmate URL without query parameters. For example:

```json
{"eventId":"build42","conversationId":"release","sender":"ci","text":"Build failed"}
```

Send `X-SOS-Timestamp` (Unix seconds) and `X-SOS-Signature: v1=<digest>`.
The digest is lowercase hex HMAC-SHA256 over the literal UTF-8 bytes
`v1:<timestamp>:` followed by the **exact** request body. Use the source
signing secret as text, not hex-decoded bytes. Profile generates it; for static
routes use a random key of 32–256 characters.
Reuse the event ID on retry. Slack uses its native `v0` headers. Both signatures
allow five minutes of clock skew. IDs use 1–128 ASCII letters, digits, `_` or `-`;
public IDs require 22–128 characters. Limit JSON to 64 KiB and nonblank text to
8,000 UTF-8 bytes. Do not send credentials or private data; content may reach
the model.

## Delivery

HTTP 200 acknowledges a durable enqueue or duplicate for a valid custom event,
not a successful model run. Slack events may also be acknowledged and ignored.
Signature failures return 401, denied senders or destinations 403, unavailable/full
inbox 503. The inbox in `webhooks.sqlite` on the sessions PVC stores normalized
messages, not request headers, tokens or raw payloads. Encryption of profiles
does not protect message content. The dispatcher signs `crewmate.ingest` over
private managed web. Busy or unreachable workers retry with backoff; accepted
or duplicate events release the message body. The inbox retains up to 4,096
entries including deduplication receipts for 24 hours; pending events expire
too. Retries are ordered within a conversation. Check worker availability and
configuration if the Logbook stays empty.
