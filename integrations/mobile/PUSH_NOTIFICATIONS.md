# TODO: Mobile notifications for completed turns

**Status: deferred design.** No relay, push registration or delivery is implemented by this document. The protocol and deployment ideas below are proposals, not configuration instructions for current installations.

## User experience

A user sends a message from SOS Mobile, locks the phone, and receives one notification when the entire turn finishes successfully. Tapping it opens the right daemon and conversation. The default notification is **SOS** / **Your response is ready.** Do not include the title, workspace or response, even on an unlocked phone.

The **yellow conversation title** means a completed reply has not been viewed. It is not a dot, a delivery receipt or a mobile-only state. All integrations should agree on it, whether or not push is enabled.

| At completion | Yellow title across clients | Phone notification |
| --- | --- | --- |
| Sent from this phone, no client viewing the latest reply | Yes | Yes, on this installation only |
| Sent from this phone, another conversation is open or the web tab is in the background | Yes | Yes |
| Sent from this phone, the reply is visible in the foreground on the phone, web or TUI | No after viewing is acknowledged | No |
| Sent from web, TUI or another phone, reply not viewed | Yes | Not on this phone |
| Notification delivered, dismissed or ignored without viewing the reply | Stays yellow | Do not send it again |
| Latest reply viewed from any integration | Clear everywhere | Remove the outstanding notification where possible |

Do not notify for intermediate assistant text, reasoning, tool results, approval prompts, failed or cancelled turns. Treat each dispatched queued message as its own turn. Permission, question and implementation-step notifications are outside this first version.

## Shared read state

The [current daemon protocol](../../docs/daemon-protocol.md) exposes `execution.completed`, `turnRequestId` and `unseenCompletion`. Today `unseenCompletion` depends on the absence of an attached integration and clears on opening. An attached client may be minimized, locked or looking at older history. The flag alone cannot determine who sent a message or who saw its reply.

- [ ] Make the daemon authoritative. Persist a monotonically increasing completion sequence and a read-through sequence per discussion. Derive unread state from the difference. Keep compatibility with existing clients and document capability negotiation and migration before changing the protocol.
- [ ] Associate an accepted mobile message with its originating installation and daemon registration. Preserve that association across queue dispatch, disconnects and recovery. Use a durable event identity, not a connection-local request ID alone. Do not copy notification authorizations to forks.
- [ ] Have web, TUI and mobile acknowledge a specific completion only when the latest reply is actually presented in the foreground. Define a fallback for terminals without focus reporting. Never infer reading from socket attachment, notification delivery or a background refresh.
- [ ] Synchronize yellow titles and clearing across clients, including after reconnect. A stale acknowledgement must not clear a newer completion. Check visibility and allow a short acknowledgement window before dispatch to avoid notifying somebody already reading on another device.
- [ ] Persist and deduplicate pending deliveries, recheck unread status before retries, expire stale events and handle races with reads. Push failures must never block turn completion, history or read synchronization.

## Delivery architecture

```text
User's sosd (VM, Kubernetes, NAS or workstation)
    -> outbound HTTPS -> shared SOS push relay
                            -> FCM  -> Android
                            -> APNs -> iOS
```

The daemon decides **whether and whom** to notify. The relay authenticates a narrowly scoped delivery request and sends it to the platform provider. The OS can display a notification even if SOS is not running, subject to permissions, connectivity and platform restrictions. Delivery is not guaranteed. A persistent mobile WebSocket or polling alone cannot provide equivalent behavior in the background.

- [ ] Make push opt-in per daemon in Settings. No relay traffic just because `sosd` was installed. Allow operators to disable push. Keep local notifications and remote delivery deduplicated if both are supported.
- [ ] For official builds, operate one shared open-source relay, independent of user installations. No mandatory SOS account, inbound port, per-user relay, Firebase project or Apple developer enrollment for someone running a daemon. The relay is not a required component of the daemon Helm chart.
- [ ] Support disabled operation without any relay, including normal yellow titles. Document self-hosting with an operator's own provider credentials and matching mobile builds. Evaluate UnifiedPush separately for Android without Google Play Services. Native iOS remote push still requires APNs.
- [ ] Decide whether to deploy the relay separately or inside an existing backend. Define its API, retention, availability, abuse limits and operator configuration before implementation. Do not let an untrusted client direct a daemon to arbitrary URLs.

## Registration and credentials

1. After opt-in, request OS notification permission and register the installation with FCM or APNs. Avoid automatic SDK registration before consent. No Analytics, Firebase database or Firebase Authentication is required.
2. The mobile app registers its provider token with the relay over HTTPS. Verify control of the destination before granting delivery rights. Issue a revocable authorization scoped to one installation and one daemon, separate from the ability to manage registrations.
3. The app passes only that scoped authorization to the selected daemon over the existing authenticated connection. The daemon stores it as a secret, never in conversation history or logs.
4. On eligible completion, the daemon sends an authenticated event with an opaque reference and idempotency key. The relay resolves the destination and constructs a fixed, generic notification. Resolve the reference locally on tap; never trust a push payload to supply a daemon URL or credentials.
5. Rotate provider tokens, revoke registrations on opt-out or profile removal, prune invalid destinations and rate-limit requests. Handle offline revocation and multiple daemons per phone. Consider app attestation without assuming every open-source build can use the official relay.

| Material | Owner and location |
| --- | --- |
| Android Firebase project configuration (`google-services.json`) | Publisher's client configuration, extractable from the APK. Restrict its API key appropriately. It is not permission to send pushes. |
| FCM registration token or APNs device token | Provider-issued destination for an app installation, held by the app and relay. Treat as confidential. It is not a server sending credential. |
| Google service identity and short-lived OAuth access tokens | Relay only. Prefer workload identity over long-lived key files. Use FCM HTTP v1 with least privilege. |
| APNs signing key (`.p8`), Key ID and Team ID | Publisher configures the relay. The private key stays server-side. Match the app topic and sandbox/production environment. |
| Per-daemon delivery authorization | Only for the paired destination. Never grants arbitrary sends or provider access. |
| SOS daemon access token | Existing app/daemon authentication only. Never transmit it to the relay or providers. |

Never distribute server credentials in Git, an APK, an IPA, user daemons or public Helm values. Protect relay secrets with restricted access and rotation. Do not send prompts, replies, files, paths, provider secrets or raw conversation identifiers to the relay. Disclose unavoidable metadata such as IP addresses and delivery times; minimize logs and retention.

## Platform and validation checklist

- [ ] Android first: register `org.limpidd.sos.mobile` in a publisher-owned Firebase project, integrate only Cloud Messaging, handle Android 13+ notification permission, channel, monochrome icon, token refresh and notification taps. Test on a Motorola over USB without publishing to Play. FCM itself does not require a paid Play developer account.
- [ ] iOS: configure the app identifier, signing, push entitlement and APNs credentials using the publisher's Apple Developer membership. Test on a physical device. Keep routing, settings and deduplication in shared Kotlin where practical.
- [ ] Keep local builds possible without official provider configuration. Document publisher setup separately from VM and Kubernetes user setup. Verify current provider requirements and quotas before release.
- [ ] Exercise the scenario table with simultaneous clients, a locked phone, a stopped app, denied permission, duplicate events, queued turns, daemon restart, expired tokens and a relay outage. Verify that tapping a stale notification cannot mark a newer reply read or lose a draft.
- [ ] Test cross-device and cross-daemon isolation, revoked grants, replay protection, rate limits and absence of sensitive data in payloads and logs. Verify that disabling push leaves normal SOS operation intact.

References: [Firebase Cloud Messaging](https://firebase.google.com/docs/cloud-messaging), [FCM server authorization](https://firebase.google.com/docs/cloud-messaging/auth-server), [Apple remote notifications](https://developer.apple.com/documentation/usernotifications/registering-your-app-with-apns), [UnifiedPush](https://unifiedpush.org/).
