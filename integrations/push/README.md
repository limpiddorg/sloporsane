# Shared Android push relay

Deploy one instance behind `https://push.limpidd.com`. This is a separate Go
service, not part of `sosd`. Only the relay needs Google server credentials.
The phone registers directly, without a portal account or shared key. The daemon
gets a delivery secret per profile, not the FCM token or management secret.

## Deployment

1. Enable the Firebase Cloud Messaging HTTP v1 API in the Android app's Firebase project. Create a dedicated service account in that project with permission `cloudmessaging.messages.create` (Firebase Cloud Messaging API Admin). Download its JSON key to a private file outside the repository. This is **not** the Android `google-services.json`.
2. Prepare persistent storage and credentials on the Docker host. The example uses a rootful Linux Docker installation, with UID 65532 inside the container. Run the following as root from the repository root, replacing the source key path.

```sh
install -d -o 65532 -g 65532 -m 700 /srv/sos-push/data /srv/sos-push/secrets
install -o 65532 -g 65532 -m 400 /private/path/service-account.json /srv/sos-push/secrets/firebase.json

docker build -t sos-push integrations/push
docker run -d --name sos-push --restart unless-stopped --read-only \
  -p 127.0.0.1:8080:8080 \
  -v /srv/sos-push/data:/data \
  -v /srv/sos-push/secrets:/run/secrets:ro \
  sos-push
```

3. Point DNS to the host and terminate HTTPS at a reverse proxy. Keep port 8080 private, forward `Authorization` and the original paths, and never log headers or bodies. Apply edge request limits to protect against unauthenticated traffic. Allow outgoing HTTPS to Google OAuth and FCM. Example Caddy site:

```caddyfile
push.limpidd.com {
    reverse_proxy 127.0.0.1:8080
}
```

4. Follow the [phone setup](../mobile/PUSH_NOTIFICATIONS.md#setup). Existing registrations survive upgrades; the old operator key is no longer read or accepted. Upgrade the app to create registrations or change FCM tokens.

Protect `/data/push.sqlite` and any backups. SQLite holds device tokens in cleartext (needed to deliver), hashed capabilities, hashed references and timestamps. Removing a registration also removes its attempt history. Losing this database requires enrolling again.

## Retention

The relay runs cleanup at startup and every 24 hours, without an external job.
It removes attempts aged 24 hours, challenges aged 60 seconds and registrations
inactive for 90 days. Sends and verification requests also clean up expired
attempts and challenges respectively. Only successful phone registration or
refresh updates `last_seen`, never notification delivery. On the first upgrade
from a database without `last_seen`, existing registrations get a full 90 days
from migration. Restarts do not reset this period.

An FCM HTTP `404` with an `FcmError` detail of `UNREGISTERED` removes every
registration using that token immediately. Other delivery errors do not remove
registrations. Refreshing a missing registration returns `401`; the phone must
enroll again with a fresh challenge.

## HTTPS contract

All requests use `Authorization: Bearer <secret>`. Use JSON for POST bodies
(maximum 8192 bytes). Generate each capability and reference independently
from 32 cryptographically random bytes encoded as 64 lowercase hex characters.
The phone generates both secrets and a fresh random nonce for each verification.

| Method and path | Bearer | Body |
| --- | --- | --- |
| `POST /v1/registrations` | Management | `{"token":"<FCM token>","delivery":"<delivery>","management":"<management>","nonce":"<nonce>","create":true}` |
| `POST /v1/registrations` | Management | Same body plus `"proof":"<challenge>"` to confirm. Use `create:false` for both steps of a refresh. |
| `DELETE /v1/registrations` | Management | None |
| `POST /v1/notify` | Delivery | `{"reference":"<reference>"}` |

New and changed destinations receive a normal-priority, data-only FCM message
containing only `nonce` and a random 256-bit `challenge`. HTTP `202` means the
challenge was sent, not that registration succeeded. The phone ignores unsolicited
nonces. The proof expires in 60 seconds and is bound to the exact request. It
proves receipt at that FCM destination, not app integrity. An unchanged refresh
returns `204` directly. Refresh cannot recreate a revoked registration.

Responses have empty bodies. `204` means success or duplicate, `400` invalid input,
`401` missing/invalid authority or mismatched capabilities, `429` rate limit (30
send attempts per profile, 5 challenges per FCM token or 120 challenges globally
per rolling minute, plus proxy limits), `500` storage failure, and `502`
FCM failure. Duplicate references per profile are suppressed for 24 hours,
including concurrent sends, with cleanup on subsequent sends. Failed FCM calls
count against the rate limit but release the reference for retry.

Delivery is best effort, not a durable queue. A crash during a send can leave
its reference reserved. FCM acceptance does not guarantee delivery. Reply messages
are Android high priority and data-only with exactly one field, `reference`.
Do not send conversation content, names or daemon credentials.

## Tests

With Go 1.26, run `go -C integrations/push test ./...` from the repository root.
Tests use temporary SQLite files and a local fake FCM endpoint. No keys required.
