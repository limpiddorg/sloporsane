# Crewmate webhooks

One public `POST https://<portalHost>/hooks/<publicId>` per Crewmate, shared by its sources. The opaque ID is **not a credential**. No query parameters, portal login, browser tab or Integration Key. Only the portal is exposed. An event never starts a stopped worker.

## Setup

1. Configure [managed web](README.md#managed-web-app), including its dedicated mTLS roots. Enforce HTTPS at ingress, overwrite `X-Forwarded-Proto` with the actual client scheme, preserve raw JSON, rate-limit requests, and keep bodies, headers and query strings out of logs. Keep the chart's single portal replica, process and persistent volume.
2. Start the intended worker manually. Follow the [daemon and MCP guide](../../docs/crewmate-webhooks.md) for its private configuration and reply authorization. The account ID is the opaque `u-…` worker name in its daemon endpoint. Use its stable Crewmate ID in the managed launch workspace, not a display name. Choose a separate random 32-byte key encoded as 64 lowercase hex characters per worker. Use that same string on both sides, not decoded bytes.
3. Have your secret manager provision a portal-only Kubernetes Secret with key `hooks.json`. The example below is a **template**, not valid credentials. Fill the three blank values via masked secret fields (or `getpass.getpass` in a private provisioning tool). Never put values in Git, Helm values, command arguments, chat or session history. No Slack OAuth token belongs here. Generate a fresh public ID, e.g. `python3 -c 'import secrets; print(secrets.token_urlsafe(24))'`.
4. Set `webapp.enabled: true`, `webapp.tlsSecret` as above and `webapp.webhooksSecret` to the webhook Secret **name**. Without that setting the route is absent. Restart the portal after Secret edits. Remove entries when revoking access, before removing accounts or replacing workers. A changed route or allowlist discards its pending events instead of retargeting them.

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

In the daemon policy, `key` must match `workerKey`, `account` must be the worker ID, and each `sources` entry must use the same `crewmateId`, `source` (here `support` or `builds`) and `senders`. A Slack reply uses the exact scope `["T1", "C1"]`; use one test channel. The portal never receives MCP credentials.

## Slack test

In a test workspace where app installation is allowed, create an internal Slack app with bot scopes `app_mentions:read` and, for replies, `chat:write`. Install it, invite the bot to one test channel and record the actual workspace, app, bot user, channel and authorized human user IDs. Use **Basic Information → Signing Secret** as the Slack source secret. Configure replies separately via MCP. Use a bot identity, never the allowlisted human's token.

Enable **Event Subscriptions**, set the Request URL to the hook above and subscribe the bot to `app_mention`. Slack signs the URL challenge too. Reinstall after scope changes if prompted. Mention the bot, then mention it again in that thread. Check the Crewmate Logbook and the reply in the original thread. Avoid overlapping subscriptions: plain `message` callbacks are also supported, but edits, bot messages and echoes are ignored. Free Slack workspaces may have app limits; this needs no Slack workflow builder. Model usage and hosting are separate.

## Signed JSON

POST `application/json`, e.g. `{"eventId":"build42","conversationId":"release","sender":"ci","text":"Build failed"}`. Send `X-SOS-Timestamp` (Unix seconds) and `X-SOS-Signature: v1=<lowercase hex HMAC-SHA256>` over the literal UTF-8 bytes `v1:<timestamp>:` followed by the **exact** request body, keyed with the source secret (32–256 characters, use a random key). Reuse the same event ID on retry. Slack uses its native `v0` headers. Both signatures allow five minutes of clock skew. IDs use 1–128 ASCII letters, digits, `_` or `-`; public IDs require 22–128 characters. Limit JSON to 64 KiB and nonblank text to 8,000 UTF-8 bytes. Do not send credentials or private data in messages; content may reach the model.

## Delivery

HTTP 200 acknowledges a durable enqueue or duplicate, not a successful model run. Signature failures return 401, denied senders or destinations 403, unavailable/full inbox 503. The portal stores normalized messages, not request headers, tokens or raw payloads, in `webhooks.sqlite` on the sessions PVC. Protect that volume and its backups. The dispatcher signs `crewmate.ingest` over private managed web. Busy or unreachable workers retry with backoff; accepted or duplicate events release the message body. The inbox retains up to 4,096 entries including deduplication receipts for 24 hours; pending events expire too. Retries are ordered within a conversation. Check worker availability and configuration if the Logbook stays empty.
