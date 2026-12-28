# Android reply notifications

## Setup

1. On first launch, choose **Yes** for reply notifications and allow the Android permission request on Android 13+. SOS remembers only that it asked, locally for this installation. To change your choice later, use Android's notification settings for SOS and the **Replies** channel, then return to the app. Android 8–12 use the channel instead of a runtime permission.
2. Connect to a remote `sosd` supporting [replyPush](../../docs/daemon-protocol.md). The daemon only needs outbound HTTPS to the [shared relay](../push/README.md). No portal account, local relay or Firebase setup is needed by users. When system notifications are enabled, SOS automatically registers existing and new profiles through a silent FCM challenge. Android Keystore protects separate delivery and management secrets for each profile. A changed FCM token requires a fresh challenge.
3. Send a message, wait for acceptance, lock the phone and check for the conversation title and **Response ready**. When no title is cached or Android hides sensitive details, the fallback is **SOS / Your response is ready.** Tap to reopen the saved daemon and conversation. Repeat from another conversation and after closing the app (not force stop). Check no alert for a visible chat on this phone, a cancelled turn, or a message sent on web, TUI or another device. Disable in Settings and repeat.

## Watching a reply from another client

Open a running discussion started on another device or in the web or terminal client. With notifications enabled and this profile registered, a yellow animated anchor appears opposite the menu, fixed above the scrolling timeline. Tap it to open **Notify me when it’s done?**. Cancel keeps the anchor available. **Notify me** subscribes this phone to that turn only. The anchor disappears when the daemon confirms or the turn ends. Older daemons without `replyWatchId` do not offer this action.

To check, start a long message on the web, open it on Android, scroll, confirm, then switch away or lock the phone. Expect one grouped notification on success. Reopening the running chat should not offer the same subscription again. Check cancellation, a later turn, and a message sent directly from this phone. No subscription transfers to the next turn.

## Flow results

Connect Android to a daemon with `flow_push`, allow notifications and start tasks from the web with the phone locked. Check each event separately:

| Delivery | Expected behavior |
| --- | --- |
| Push only | Tap **Flows** to open that job's session directly. |
| Inbox only | The event appears in **Inbox** without a phone alert. |
| Push and Inbox | Tap **Flows** to open **Inbox** without marking the event read. |
| Human validation | A push always opens **Inbox**. The decision stays pending even if push is disabled. |

Repeat after closing the app and changing profiles. The tap uses the original event's channels, even if the job has since finished. If its route or session is no longer available, SOS opens **Inbox** instead of guessing another job.

The phone supplies 32 single-use routes for the next requested events, renewed on reconnection and during flow refreshes. They last up to 24 hours or until the daemon restarts. Each profile has a single Flows notification. No job IDs, names, requests or results travel through the relay. The Inbox remains available independently of Android delivery.

Without tapping the alert, return to SOS and open a job result. Once the daemon confirms the read, the phone removes that profile's **Flows** alert if no unread results remain. Check with two jobs: the first read keeps the alert, the last removes it. A failed read keeps the alert. Replies and alerts for other profiles should remain, with the group summary disappearing only after its last child.

## Grouped replies

The summary opens the oldest outstanding conversation when Android forwards the tap (some devices expand the stack instead). Each child opens its own conversation. Repeated replies update the title and destination without resetting the original order. Check that tapping the summary after A, B and C reply opens A, navigating to C inside SOS removes C, and the remaining entry opens B.

Android groups replies by app. Expand the group to open or dismiss individual conversations. A new reply for the same profile and conversation replaces the previous entry. Viewing that chat's latest page on the phone removes its notification. Swiping only dismisses the notification, without marking anything read. Titles come from the local conversation, never from FCM. The system controls group layout and lock-screen visibility.

New **Replies** channels request high importance for heads-up banners. Existing channels keep their settings: enable pop-up alerts in Android settings if needed. Replies arriving within three seconds of an alert are added silently. To check grouping, let A, B and C finish in the background, expand the group, dismiss B, then open A. C should remain independently accessible. Check that the last dismissal removes the group.

Registrations expire after 90 days without a phone sync. When the relay reports a missing registration, SOS automatically registers fresh keys through a new silent challenge. Temporary service failures do not rotate keys.

For maintainers: register `org.limpidd.sos.mobile` in the relay's Firebase project. Put its client `google-services.json` in `integrations/mobile/` beside `build.gradle.kts` before [building Android](README.md#build-android). Never put the service account key in the build. Google Play services are required, not Play Store publication. Challenge verification proves receipt, not APK authenticity.

Delivery is best effort. Only regular messages sent from this installation and requested flow events opt in automatically. The relay and Google see delivery metadata, not conversation text. Android resolves a random reference locally for up to 24 hours. If connectivity is lost before a new chat's ID arrives, choose the conversation from the drawer. Chat visibility is checked on this phone at delivery, not via read receipts. A daemon restart loses pending sends. Disabling or deleting a profile removes local authorization and attempts relay deletion; an offline deletion can leave a stale registration on the relay.

## Future design

The following describes the longer-term design, including iOS and shared unread state. The Android relay already supports public registration; visibility is still local to the phone.

## User experience

A user sends a message from SOS Mobile, locks the phone, and receives one notification when the entire turn finishes successfully. Tapping it opens the right daemon and conversation. Never send titles, workspace names or reply content to the relay.

The **yellow conversation title** means a completed reply has not been viewed. It is not a dot, a delivery receipt or a mobile-only state. All integrations should agree on it, whether or not push is enabled.

| At completion | Yellow title across clients | Phone notification |
| --- | --- | --- |
| Sent from this phone, no client viewing the latest reply | Yes | Yes, on this installation only |
| Sent from this phone, another conversation is open or the web tab is in the background | Yes | Yes |
| Sent from this phone, the reply is visible in the foreground on the phone, web or TUI | No after viewing is acknowledged | No |
| Sent from web, TUI or another phone, reply not viewed | Yes | Only if explicitly watched on this phone |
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

- [x] Use Android notification settings for all profiles, without an additional per-daemon toggle. No relay traffic just because `sosd` was installed.
- [x] For official builds, operate one shared open-source relay, independent of user installations. No mandatory SOS account, inbound port, per-user relay, Firebase project or Apple developer enrollment for someone running a daemon. The relay is not a required component of the daemon Helm chart.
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
