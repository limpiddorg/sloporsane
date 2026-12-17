# Private Android push relay

Deploy one instance behind `https://push.limpidd.com`. This is a separate Go
service, not part of `sosd`. Only the relay needs Google server credentials.
The phone registers directly. The daemon gets a delivery secret per profile,
not the FCM token, enrollment or management secret.

## Deployment

1. Enable the Firebase Cloud Messaging HTTP v1 API in the Android app's Firebase project. Create a dedicated service account in that project with permission `cloudmessaging.messages.create` (Firebase Cloud Messaging API Admin). Download its JSON key to a private file outside the repository. This is **not** the Android `google-services.json`.
2. Prepare persistent storage and secrets on the Docker host. The example uses a rootful Linux Docker installation, with UID 65532 inside the container. Run the following as root from the repository root, replacing the source key path. Generate the enrollment secret only on initial setup or deliberate rotation.

```sh
install -d -o 65532 -g 65532 -m 700 /srv/sos-push/data /srv/sos-push/secrets
install -o 65532 -g 65532 -m 400 /private/path/service-account.json /srv/sos-push/secrets/firebase.json
openssl rand -hex 32 | install -o 65532 -g 65532 -m 400 /dev/stdin /srv/sos-push/secrets/enrollment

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

4. Transfer the enrollment secret securely and enter it manually in the Android app. Never embed it in an APK or daemon configuration. Anyone with this shared secret can enroll new phones. Replace the file and restart the container to rotate it; existing registrations remain valid.

Protect `/data/push.sqlite` and any backups. SQLite holds device tokens in cleartext (needed to deliver), hashed capabilities, hashed references and attempt timestamps. Removing a registration also removes its attempt history. Losing this database requires enrolling again.

## HTTPS contract

All requests use `Authorization: Bearer <secret>`. Use JSON for POST bodies
(maximum 8192 bytes). Generate each capability and reference independently
from 32 cryptographically random bytes encoded as 64 lowercase hex characters.

| Method and path | Bearer | Body |
| --- | --- | --- |
| `POST /v1/registrations` | Operator enrollment | `{"token":"<FCM token>","delivery":"<delivery>","management":"<management>"}` |
| `POST /v1/registrations` | Management | Same pair, updated token. Requires a live registration. |
| `DELETE /v1/registrations` | Management | None |
| `POST /v1/notify` | Delivery | `{"reference":"<reference>"}` |

Responses have empty bodies. `204` means success or duplicate, `400` invalid input,
`401` missing/invalid authority or mismatched capabilities, `429` more than 30
send attempts per profile in a rolling minute, `500` storage failure, and `502`
FCM failure. Duplicate references per profile are suppressed for 24 hours,
including concurrent sends, with cleanup on subsequent sends. Failed FCM calls
count against the rate limit but release the reference for retry.

Delivery is best effort, not a durable queue. A crash during a send can leave
its reference reserved. FCM acceptance does not guarantee delivery. Messages
are Android high priority and data-only with exactly one field, `reference`.
Do not send conversation content, names or daemon credentials.

## Tests

With Go 1.26, run `go -C integrations/push test ./...` from the repository root.
Tests use temporary SQLite files and a local fake FCM endpoint. No keys required.
