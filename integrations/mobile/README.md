# SOS Mobile

Development Android and iOS clients for a remote SOS daemon. The app does not
run `sosd` on the device. Sessions, tools, worktrees, provider credentials, and
implementation snapshots belong to the daemon host. See the [parity checklist](PARITY.md)
for differences from the Textual integration and the checks still needed.

Discussion follows the [web design system](../web/DESIGN_SYSTEM.md) in native
Compose. DM Sans and the SOS wordmark are bundled locally. The decorative ASCII
sea uses the web wave equations and runs only behind the composer at up to 12 FPS.
Mobile caches the glyphs at screen density instead of enlarging a low-resolution
frame. The sea holds its current frame in the background or with reduced motion enabled.

## Web and mobile parity

SOS Mobile and the [web app](../web/DESIGN_SYSTEM.md) are two clients of the
same product. The web app is the visual and interaction reference for mobile.
They share the [daemon protocol](../../docs/daemon-protocol.md), not a widget
library: Svelte/CSS and Compose render the same session independently. A change
to a shared interaction needs a check on both clients. Document intentional
differences rather than letting the two implementations drift.

| Interaction | Web (`frontend/src/`) | Mobile (`commonMain`) |
| --- | --- | --- |
| Drawer, workspace and composer | `LiveApp.svelte`, `live.css` | `MobileApp.kt`, `WorkspaceScreens.kt`, `DiscussionScreen.kt`, `WorkspaceWaves.kt` |
| Slash suggestions and draft colors | `lib/CommandSuggestions.svelte`, `lib/CommandHelp.svelte`, `lib/CommandDraft.svelte`, `lib/commands.ts` | `CommandSuggestions.kt`, `DiscussionScreen.kt`, `ImplementationScreen.kt` |
| Settings | `LiveApp.svelte`, `lib/McpsDialog.svelte`, `lib/PermissionsDialog.svelte`, `lib/ProvidersDialog.svelte` | `Settings.kt`, `PolicyScreens.kt`, `ProviderScreens.kt` |
| Memory | `lib/MemoryMode.svelte`, `lib/MemorySettings.svelte` | `Memory.kt`, `MemoryScreens.kt` |
| Conversation, outgoing messages and turn actions | `lib/LiveConversation.svelte`, `LiveApp.svelte` | `Timeline.kt`, `DiscussionScreen.kt`, `MobileController.kt` |
| Crewmates and dives | `lib/crewmates/`, `LiveApp.svelte` | `Crewmates.kt`, `CrewmateScreens.kt`, `CrewmateProfile.kt`, `CrewmateLogbook.kt`, `CrewmateExchanges.kt` |
| Agent flows, trigger navigation and per-agent results | `lib/flows/`, `lib/LiveConversation.svelte` | `FlowsScreen.kt`, `FlowEditor.kt`, `FlowRunDiscussion.kt`, `Timeline.kt` |
| Activity summaries, permissions and exit codes | `lib/LiveActivity.svelte`, `lib/LiveToolTitle.svelte`, `lib/activity.ts` | `ActivityHeader.kt`, `Timeline.kt` |
| Image annotation | `lib/AnnotationEditor.svelte`, `lib/attachments.ts` | `ImageAnnotationEditor.kt`, `DraftAnnotation.kt`, `DiscussionScreen.kt` |
| Live, view-only desktop | `lib/DesktopViewer.svelte` | `DesktopView.kt`, `DiscussionScreen.kt`, `Subsessions.kt` |
| Workspace video | `lib/videoPosters.ts`, `lib/VideoPlayer.svelte`, `lib/workspaceVideo.ts` | `ConversationVideo.kt`, `WorkspaceFile.kt`, `WorkspaceVideo.kt` |
| Colors, typography and Markdown | `tokens.css`, `typography.css`, `components.css` | `MobileDesign.kt`, `Widgets.kt` |

Use the same labels, colors, hierarchy and availability rules. Adapt the layout
to touch, the keyboard and system bars: the drawer replaces a permanent sidebar,
Settings opens native screens, and the waves extend behind the navigation area
while the workspace path stays tappable. Device-local drafts and saved daemon
profiles are not synchronized through the daemon.

Mobile prefers `crewmate.*` when the daemon advertises `info.crewmates` and
uses `navigator.*` for older daemons that advertise only `info.navigators`.
Open **Crewmates** in the drawer to create or select a Crewmate.
Use **Sessions** to talk directly to it or
**Dives** to start or resume independent work. Both use the chat composer
but keep separate histories and stay out of ordinary session lists.

In **Profile**, edit **Name** and **Description**, manage **Memory** and link
**Co-Crewmates** or user **Flows**. The Crewmate's own flows appear separately.
**Triggers** has no controls. Filter the **Logbook** by source or conversation,
load older events or follow a link to the relevant Session or dive.

On supported daemons, **Profile → MCPs** lets you turn connected, globally enabled
servers off or back on for this Crewmate only. Changes apply immediately and
leave **Settings → MCP servers** unchanged. Slack and custom **Webhooks** require
a separate browser sign-in. **Open portal** is available for profiles paired via
the portal. Direct connections do not have a known portal address.

When the daemon advertises both `info.crewmates: true` and
`info.crewmate_permanent_delete: true`, tap the red trash icon beside a Crewmate
in the drawer to review its name and confirm permanent deletion. This removes its dives, Sessions, memories,
Logbook, triggers, owned flows and jobs. Linked user flows and project files
are kept. Other Crewmates keep their copies of shared messages without a link
back to the removed dive. Open views close on all connected clients.
If the daemon refuses deletion because work is active, wait for it to finish
and confirm again. The app does not retry automatically.
If the daemon reports `crewmate_cleanup_pending`, deletion has already succeeded.
The app refreshes the catalog and shows the warning; cleanup resumes on daemon restart.

Tap **Flow** to expand a one-off graph in the caller's conversation. For a graph
started by a subsession, open that subsession with **Read**. The graph follows
its caller while running or paused, then stays where it finished. Tap a started
node to read its job and Activities. **Back** returns to the open graph. These jobs
do not appear in **Flows**, **Inbox** or **Subsessions**.

With `flow_sharing`, open a saved flow and tap **Export** → **Copy**. In **Flows**
on mobile or web, tap **Import** and paste the string. Each import creates an
independent version 1 without starting tasks. The string contains instructions
and settings, not job history or credentials. It is not encrypted. Review
instructions before sharing or running a flow.

On a daemon advertising `agent_flows`, open **Flows** in the drawer to create
or edit a flow and add tasks. Set each agent's mode in the editor:
**Slop** (the default for new agents) can make changes subject to your permissions;
**Sane** has read-only access. A new flow starts with **Input** and **New agent**
disconnected. Tap **Add node**, then **Input** or **Agent** to create a disconnected
node and open **Node settings**. Dismissing the choice creates nothing. The type
is fixed. An input sends tasks through a single **Output** and has no incoming
links or jobs. Tap **Output**, **Success**
or **Failure**, then a highlighted agent input
to toggle a connection. One output can feed several agents. Each task starts
each agent directly connected to any input once. Keep at least one such link.
Older flows show an input connected to their original starting agents. A loop
starts a fresh job each time it matches, without a limit.
Each active agent shows a gray buoy regardless of the selected node or
notification settings. In the list, a buoy replaces the icon of each working
flow. It also appears beside **Flows** in the list and drawer until the last
working flow stops. A queued job or pending validation alone shows no buoy.
Enable **Show activity while running** to show activity in the open flow’s header too.
Each finished job keeps its green success flag or red
torn flag for a failure or error, even after its notification is cleared.

With `flow_switch`, choose **Add node → Switch**. Select a model or inherit it
as for an agent. When you select a model, use **Thinking** to choose a supported
level or keep **Inherit from task**. Under **Conditions**, add one to four outputs,
each with a **Name** and **Satisfied when**. Tap a named port on the right or bottom edge of
the square Switch, then a destination to connect or disconnect them. Every
matching output fires, not just the first. In **Jobs**, open the evaluation to
read the result and reason for every condition. No matches is a completed
evaluation, not a failure. Send a correction with **Re-evaluate Switch** in
the same job to check all original conditions again. Earlier results and links
stay visible. Only the new matches trigger work; upstream jobs do not restart.
Older daemons show results only.

On a daemon advertising `flow_human_validation`, choose **Add node → Human validation**.
Connect an agent’s **Success** or **Failure** to its input. Each matching result
creates a separate job. Connect **Approved** and **Rejected** to downstream agents.
**Push notifications** is off by default. Decisions still appear in
**Inbox**. A waving hand marks Inbox and the validation node in the graph,
not the flow or its title. Reading is not a decision.

**Enable** is checked by default. Uncheck it to send new matching results through
**Approved** immediately, without a session or notification. These jobs show
**Automatic success**. Existing decisions, pending jobs and the arrival notification
preference stay unchanged.

Select the validation node and open a job to read the latest **Model Output**.
Expand **Previous context** for the **Original task**, earlier agent outputs and
prior decisions. Use the send arrow to ask a follow-up in the validator’s own
chat without deciding. The source chat stays separate.
While the validator replies, its Inbox entry, hand and decision buttons disappear.
They return when the validator is waiting for you again. You can still open
the discussion from **Jobs**.

With `flow_decision_text`, typing a message changes **Reject** and **Approve**
to **Send and refuse** and **Send and Accept**. Either action sends the text with
the decision, without asking the validator for another reply. The draft stays
until the daemon confirms the decision. On older daemons the buttons send only
the decision and leave any draft unsent. Use **Back to jobs** to return to the
node. Reopening the job shows the decision and any accompanying message at the
end of the discussion.

With `flow_model_selection`, choose a model in **Node settings** for every agent
linked directly to an **Input**, even if it also has other sources. Choose one
when upstream providers or models differ, too. Otherwise **Same as input node**
follows the upstream model unless you override it. Reasoning still defaults to
**Inherit from task**. Editing an agent does not change chat or global defaults.

Choose **Running**, **Success** and **Failure** separately under **Push notifications**
for Android alerts and **Receive in Inbox** for unread events. Running covers starts
and resumes. When the job ends, its running entry disappears and the matching result
appears only if selected. **Failure** includes execution errors.

**Inbox** stays visible in the drawer even when empty. A yellow anchor marks unread
agent events and can appear alongside the decision hand. Open Inbox to see entries by
flow. Tap a row to open its session when available. Choose **Reject** or
**Approve** directly in a waiting validation row to decide without switching
conversations. Pending decisions stay in the Inbox even after reading.

From an Inbox job, **Back to Inbox** returns without deciding. **Approve** or
**Reject** returns there automatically once the daemon confirms the decision.
If the decision fails, the job stays open for retry. The Inbox shows the remaining
notifications or **No notifications.** after the last one. Tap **Back** again to
return to the screen or conversation you were viewing before opening Inbox.

Swipe a result or tap **Clear** to acknowledge just that result. **Clear all**
acknowledges current results across all flows, never pending decisions or later
arrivals. Clearing does not delete jobs or history.

With `flow_triggers`, connect an agent's verdict output, then open the receiving
node's **When to trigger** settings. Each connected agent or Switch output starts
with one condition, initially OR with a count of one. Connect both verdicts to
choose **Success**, **Failure** or **Either**.
Results count across tasks at every threshold. Adjust the counts and tap the
operator between two conditions to change that level, **Group both** or **Ungroup**.
Existing policies stay in use unless you choose **Replace policy**.
Drag a row by its six-dot handle to reorder conditions without changing the
graph links. At a bracket edge, move sideways to choose whether the insertion
line sits inside or outside the group. Swipe anywhere else to scroll.
When there are at least two conditions, the red trash button removes one without
disconnecting its output. Its results still reach the node. Tap **+** (**Add
condition**) to restore a connected output at the end of the root group with a
count of one and the current link's verdict.
With `flow_timers`, choose **+ → Timer** to add a **1 min** timer. Choose **5 min**,
**15 min**, **1 hour** or **Custom…** for a positive whole number of seconds.
A timer can be the only condition. It starts when a routed result arrives.
**Done** keeps the draft until you choose **Save flow**.

Opening or switching flows selects the first **Input**. **Tasks** lists the flow's
tasks with their activity and job counts. Tap a task to browse its jobs, starting
at the latest step. Jobs triggered together appear one above the other. Each job
shows its own outcome. Tap it to open its conversation when available.
Tap an agent to see its **Jobs** count and waiting results in consumption order.
Tap any input to return to the tasks and use **Add task**.
Saving a flow or adding a task returns to the first input.
The flow header shows the current version. In **Build #2 · Flow v1**, `#2` is the
agent's job number and `v1` is the flow version when the job was queued.
Editing the flow does not change it for existing jobs.

**Jobs** opens on **Running** for agents and Switches, or **Awaiting decision**
for human validation, including during a chat. Filter by **Success** or **Failure**,
**Approved** or **Rejected**, or by Switch condition. A job appears under every
condition it satisfied. **All** includes queued, cancelled and errored jobs,
evaluations without matches and results for removed conditions.

In **Flows**, tap the red trash icon beside a flow to review and confirm deletion.
This removes the flow, all its jobs, tasks and pending triggers, but keeps conversations.
Wait for queued and running jobs to finish and resolve any pending human validations first.

On an agent, tap **Select** beside **Jobs**, then tap jobs in the active tab to mark
them without opening their conversations. Locked jobs cannot be deleted. **Cancel**
or changing tabs clears the selection. Use the red trash icon to confirm removal from
the flow. Tasks and conversation history are kept.

With `flow_retention`, **Flows → Retention** manages job conversations across
all persistent flows, including jobs removed from the dashboard. Age starts
at the last activity in each conversation. Choose days or months and tap the
trash icon to review and confirm a one-time permanent deletion. Separately,
turn on automatic deletion and tap **Save** to apply its threshold at the start
of each job. It defaults to off with a 30-day threshold. Active conversations,
those still needed by other jobs, Discussions, forks and one-off flows are kept.

Pending batches show the current conditions, live counts and timer countdowns.
Compatible results accumulate across tasks and versions, separately by task
provider. Saving rechecks pending results immediately and drops only deliveries
whose links no longer apply. Lowering a count can start a job right away.
Timers start with the first pending result. The daemon owns deadlines and
launches, even when the app is closed. Tap a result to open its conversation
or **Output** to read its verdict. **Trigger now** asks for confirmation before
sending every result in that batch, even when its conditions are incomplete.
The resulting job is marked **Manual**. Both automatic and manual launches send
even uncounted verdicts and reset the counters for that batch.

In an agent or **Switch** job, expand **Previous context** above **SOS · New work**
to read upstream outputs and human decisions in completion order. Shared results
appear once. Collapsing the section leaves the task and current result visible.

Trigger links appear only in the job's session. Tap a job, then **Triggers** to open a session under
**Triggered by** (inputs) or **Triggered** (outputs). **Fork to chat**
starts an independent Discussion. On daemons advertising `flow_message_queue`,
send literal text to a running agent through the shared **Pending** strip. Tap
the return arrow to recall the message before the agent takes it. A message
that misses the job's end stays a draft and never starts another turn.
After a failure or technical error, open the original job and send a message
to continue in the same session. For a technical error, **Resume** above the
last Activity sends `Resume` for you. The message field works even without an
Activity. Agent results already used or queued downstream
cannot be resumed. Flow definitions, queues and unread results
are shared with the web client. In the editor, tap the book on an agent or
choose **Memory** below the model settings. **Save flow** applies the choice
to that agent's new jobs only. Textual `/flows` can edit this setting for
existing flows but does not provide the full editor.

Typing `/` opens a scrollable list above the composer without the web preview
pane. Native commands show only their turquoise names. Skills show their green
names, any argument hint and a bold green **Skill** label on the right. Tap to
insert at the caret without sending. In the draft, the gray argument hint
disappears as soon as input starts and never becomes part of the text. Literal
text disables both suggestions and coloring.

The drawer's **Settings** sheet summarizes the configuration workspace, permission
policy and model. Open **MCP servers** to connect a server or switch its tools on
or off independently. In **Permissions**, **Ask before** applies directly and
**Danger** requires confirmation. **AI Check** keeps the threshold, model and
masked key in a draft until **Save** succeeds. **Providers** distinguishes the
selected provider from other connected accounts.

Tap the book in the conversation header to choose **Off**, **Read only** or
**Read & Write**. The daemon saves the mode for this chat and as the default
for new chats. **Settings → Memory** opens the shared **Global** and
**Repository** lists directly. You can inspect, edit and delete entries even
when the model's memory is off. Deletion affects every chat sharing the entry,
not their history.

Conversation titles slide 36 dp to make room for a signal. A coral waving hand means
the daemon needs input, a buoy matching the title means work is in progress, and a yellow
Admiralty anchor marks a completion while away. With reduced motion the icons
stay on their first frame. Temporary chats keep their dashed bubble. During
the deletion grace period a Mist Blue sailboat counts down and sinks over the
last five seconds. Reduced motion updates the seconds without continuous motion.
Only removal from the daemon catalog dissolves the row. A filled pin marks a pinned conversation. Pins and tags
are shared with the web app through the daemon. Older device pins are imported
only when the daemon has no saved pin or unpin for that conversation.

**Pinned sessions** appears above **Sessions** only when there are pins.
**Sessions** starts with **New session** and, when supported by the daemon,
the **New temporary chat** icon. Below them are the five most recent unpinned
sessions, plus all working sessions and unseen completions.
Extra rows remain for ten minutes after the last signal clears or the session
is opened, whichever comes later. They fade out before the gap closes.
Tap **More** to see all ordinary sessions in one list, newest user
message first. Pinning, searching by title or workspace and filtering by tag
preserve that order. Opening a conversation closes the dialog and drawer and
shows a buoy while history loads. Reopen the drawer to see the selected row,
even for older conversations. If opening fails, the previous selection returns.

Use the three dots beside **Sessions** or **Search sessions** to **Filter by tag** or
**Select**. Every active tag must match. In selection mode, tapping a row toggles
it without opening it. The count includes pinned conversations and selections
hidden by search. Use the blue tag at the bottom to add tags without replacing
existing ones, or the red trash icon to review and confirm permanent deletion.
If an edit fails, only unfinished conversations remain selected.

Activity and Compaction headers have a 32 dp minimum height on mobile. They stack
without extra gaps within a turn. Ordinary messages and new turns keep 12 dp of
separation. Inside an expanded Activity, native read, reasoning and tool rows
share a 24 dp minimum height and a 2 dp gap. The web app uses taller nested
toggles on touch screens. Both clients display throughput in `tok/s`.

A single `edit` can touch multiple files. Activity counts the call once and
shows one drawer per file, with the same status and approval. Open a drawer to
see the recorded diff, or the operation alone for a move without text changes.
**Review** shows the daemon's proposed changes before approval. After an AI
refusal the proposal is available under **Refused tools** when recorded, not
as an applied diff. Older `edit` and `apply_patch` results remain readable.
The app uses the daemon's file paths and diffs, not the model's edit commands.

Ordinary reads keep their compact row. Expand a ranged read to see each saved
section with its original line numbers. Search results show file paths without
the version tags used by the model.

On a daemon advertising `desktop_view`, tap **Desktop is open** at the end of
the live chat to watch that agent’s screen and cursor. In a subsession’s **Read**
view, only that child’s desktop is available. The preview starts collapsed.
Choose **Full screen** to pinch to zoom and pan locally, including in landscape.
Exit full screen to return to the inline preview. Collapse the row to stop
receiving images. Neither action affects the desktop or the agent. Live frames
are never saved in history. Shared screenshots remain separate.

Tap a relative MP4 or WebM link in a live reply to open the video in the file
viewer. Visible previews request a frame and duration without playing. The viewer
streams the current workspace file (up to 10 MiB) through the authenticated
connection. Android uses Media3 and iOS uses AVKit. Use the player's timeline,
speed, sound and fullscreen controls, and the header arrows for other files in
the turn. Format support depends on the device, especially for WebM on iOS.
Use **Download** to save an authorized file even if the device cannot decode it.

To check parity, open the same Discussion on both clients. Compare an outgoing
message, a completed command with a nonzero exit, and a long workspace path.
Use a disposable workspace for turn navigation: **Undo** includes the selected
turn and later turns and can restore files. **Redo** restores one turn at a time
without replaying tools. **Fork** copies through the selected reply into a new
Discussion, sharing the workspace without changing files. Verify the original
draft stays with its source and that incomplete transfers never replace history.

## Android reply notifications

Android controls [reply notifications](PUSH_NOTIFICATIONS.md) for all profiles
using the [shared relay](../push/README.md). Without `google-services.json`
the app still builds and skips the notification prompt. iOS push and
cross-client read acknowledgements are not implemented.

## Install Android

Download `sos-android.apk` from the [latest stable release](https://github.com/limpiddorg/sloporsane/releases/latest)
on Android 8 or later. Open the APK and, if prompted, allow installs from your
browser or file manager. Confirm the installation and connect to a remote daemon.
Install newer signed releases over the existing app. A local debug build uses
a different key and must be uninstalled first, which removes its local data.

## Build Android

Use JDK 17 and the Android SDK Command-line Tools. Set `JAVA_HOME`, add its
`bin` to `PATH`, and set `ANDROID_HOME` to your SDK directory. Install `platforms;android-35`,
`build-tools;35.0.0`, and `platform-tools` with `sdkmanager`. A device is not
needed to build or run the JVM unit tests. The APK runs on Android 8 (API 26) or later.

From the repository root, keep verification outputs under `build-ai/`:

```sh
export GRADLE_USER_HOME="$PWD/build-ai/mobile-gradle"
export ANDROID_USER_HOME="$PWD/build-ai/mobile-android"
./integrations/mobile/gradlew -p integrations/mobile \
  --project-cache-dir "$PWD/build-ai/mobile-project-cache" \
  -Pkotlin.project.persistent.dir="$PWD/build-ai/mobile-kotlin" \
  -PsosBuildDir="$PWD/build-ai/mobile" testDebugUnitTest assembleDebug

apk="$PWD/build-ai/mobile/outputs/apk/debug/sos-mobile-debug.apk"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose "$apk"
"$ANDROID_HOME/platform-tools/adb" install -r "$apk"
"$ANDROID_HOME/platform-tools/adb" shell am start -n org.limpidd.sos.mobile/.MainActivity
```

The first Gradle run downloads dependencies. `testDebugUnitTest` runs shared
protocol, controller, and diff tests on the JVM and exercises a local WebSocket
upgrade with the Android HTTP engine. It does not launch the app. With a device or
an accelerated emulator connected, run the same Gradle command with
`connectedDebugAndroidTest` in place of `testDebugUnitTest assembleDebug`. These
tests launch the app and check the empty chat, conversation drawer, connection form, diff scrolling, hunk review
navigation and Keystore storage. The debug APK is for development, not distribution.

## Build iOS

Use macOS, Xcode 16.3, JDK 17 and the Android SDK platform above for the shared
Gradle project. The SwiftUI host wraps the static `SOSMobile` Kotlin framework,
which Xcode builds with the same Gradle wrapper. From the repository root:

```sh
out="$PWD/build-ai/mobile-ios"
xcodebuild -project integrations/mobile/iosApp/SOSMobileApp.xcodeproj \
  -scheme SOSMobileApp -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath "$out/DerivedData" SOS_MOBILE_BUILD_ROOT="$out" \
  SOS_KOTLIN_BUILD_DIR="$out/kotlin" ARCHS="$(uname -m)" CODE_SIGNING_ALLOWED=NO build
```

Run the `SOSMobileApp` scheme on a simulator, or configure your signing team for
an iOS 15+ device. A Linux Android build does not verify Xcode or Swift/Kotlin
interop.

## Connect and verify

Open the menu in the upper-left corner, then **Daemon → Add daemon**. Choose
how to connect:

- **Via portal** (default): enter the [portal](../../deployment/k8s/README.md#mobile-connections)
  address (for example `portal.example.net`), username and password. The app
  adds `https://` if omitted and never sends credentials over HTTP.
  The app starts the account's daemon if stopped, waits for it to be ready and
  obtains a 30-day key. The drawer shows the username with its first letter
  capitalized and the portal address. Long-press to sign in again. Only direct
  connections can be renamed.
- **Direct**: enter a unique name, the `wss://host/sos` URL and a 64-character
  daemon token. Use this mode for SSO-only accounts or a [standalone remote
  daemon](../../docs/remote-daemon.md). The app does not start a direct daemon.

Both modes connect to the daemon over WSS. The device must trust the TLS
certificates for the exact hostnames. On iOS, allow local network access for
LAN hosts. Profiles are saved only after a successful daemon handshake. Android
encrypts credentials with a Keystore key; iOS uses Keychain. Profile names, URLs
and portal usernames are stored separately. Never put secrets in URLs or logs.

The app does not save the portal password or login cookie. A paired device can
restart a stopped daemon and renew an expired key on the next connection. To
prevent renewal, revoke the **SOS Mobile** token under **Connection** in the
portal. Removing a paired profile also requests revocation; disconnecting keeps
it paired. Older portals only issue a fixed 30-day key. Sign in again after
upgrading the portal to enable automatic renewal for that profile.

1. Set up a provider with `/connect` in the composer, using device authorization or an API key,
   or reuse one already configured on the daemon. OpenAI and MCP browser OAuth
   require a local integration on the daemon host.
2. Open the menu and tap a conversation to resume it, or tap **New session** to return to an empty chat.
   A new session starts only when you send a message in the daemon's configured workspace.
   Try this first in a disposable workspace
   with **Ask before** selected. In Slop, request a harmless write, disconnect
   while approval is pending, then reconnect. Verify that only the original
   turn appears, the same permission is pending, and the file is unchanged until
   you explicitly approve it. Do not retry an unconfirmed send before checking
   the daemon's history.

On launch, the app reconnects to the selected profile and reopens its last
confirmed conversation. Each profile remembers its own session ID on this device.
An incomplete switch does not replace it. **New session** clears it. If the daemon
confirms that the saved conversation no longer exists, the app forgets it for that
profile and opens an empty chat. Nothing is sent until you send a message.
Other restoration errors keep the saved conversation available for retry.

Tap either line of the model and reasoning control in the composer to open
**Model & reasoning**. Release the **Thinking** slider to save a level without
loading the model catalogue. Tap the model name in the panel to search the catalogue.

On Android, open **Settings → Voice** to download Nemotron 3.5 Q4 (496 MB) from
Hugging Face. It detects the language automatically and processes 320 ms blocks.
**Voice dictation** is on by default. Turn it off to hide the microphone without
removing the model. Use the trash icon to delete the download.
Tap the microphone next to Send to start recording immediately. If the model is
missing, the microphone opens **Voice** settings instead. The model and audio stay on your
phone, independent of any daemon. A mint waveform next to **Listening…** responds
to your voice. Text appears as you speak; dimmed words are provisional and can
change. Tap **Stop** to finish the last phrase, or let recording stop automatically
after five minutes. Only the final text is inserted in your editable draft,
including in review, without sending it. Cancel or leave the app to discard the dictation.
The model stays in memory for 90 seconds of inactivity, not the recording.
Building the Android app requires
NDK 27.2.12479018 and CMake 3.22.1. CMake downloads the pinned transcribe.cpp source,
not the weights, at first configuration.

Choosing a model opens **Context budget** before anything changes. To edit only the
current model's limit, tap the context counts or percentage above the draft. Use the
slider when a maximum is available, enter an exact token count, or leave the field
blank for the provider default. **Save** applies the selection without sending the
draft. The daemon remembers it for this conversation and as the default for new chats.
Resuming another conversation restores its own choice without changing that default.

Tap **+** and choose **Attach image** for the system photo library or **Attach file**
for the document picker. Tap an attachment to preview or remove it. Up to eight
files can be sent together. PNG, JPEG and WebP images are limited to 5 MiB each
and 10 MiB total. UTF-8 documents are limited to 80 kB total and included in the
message text (100 kB including document labels).

For drafts of at least 200 characters or three lines, tap **Preview draft**,
then **Edit**. Tap **Keep draft** to return to the composer without sending.

Open a shared screenshot, raster image or draft photo and choose **Annotate**.
Draw on the fitted image and use **Undo** or **Redo** one stroke at a time.
**Add to message** prepares a PNG without sending. On a draft image it replaces
only that attachment. Use **Edit annotation** and **Save changes** to revise it
before sending, or **Cancel** to keep the last saved version. Strokes remain
local to the in-memory draft. The live desktop stays view-only.

An unsent draft and its attachments stay in memory for their original session.
For up to five seconds after sending in Discussion, tap **Undo** beside your
message to return it and its attachments to the draft, even after a quick reply.
This countdown is separate from undoing a historical turn.

During a turn, the up arrow queues a follow-up on the daemon. Tap the **Pending**
strip above the draft to expand it or the return arrow to recall it into this
device's draft. Other viewers see the strip disappear without receiving the draft.
Switching conversations does not warn about an accepted follow-up or cancel it.
The daemon can incorporate it during the turn or send it after a successful
reply, even if the app disconnects. Queuing requires daemon support.

`Always yes` applies to the live daemon integration, including reattachment while
that integration survives. It is not a permanent approval saved in history.

## Automated daemon checks

With the Android build environment above, Python 3.11+, Git, OpenSSL and the
[native build dependencies](../../CONTRIBUTING.md#building-and-running), run:

```sh
cmake -S . -B build-ai/mobile-daemon -DSOS_BUILD_TEXTUAL=OFF -DBUILD_TESTING=OFF
cmake --build build-ai/mobile-daemon --target sosd
python3 -u integrations/mobile/tests/verify_daemon.py --daemon build-ai/mobile-daemon/bin/sosd
```

The fixture starts the real daemon, a loopback TLS relay and a scripted provider
in a temporary workspace. It generates its own credentials; no account or external
daemon is needed. It runs the JVM suite, including TLS rejection, shared
attachment, recovery from a dropped connection at a multi-file edit approval,
lazy loading of the recorded diffs, undo/redo, and
both Implement paces through human validation and archive reentry. Test reports
are under `build-ai/mobile/test-results/`; the fixture logs are under
`build-ai/mobile-daemon-test/`. The [mobile CI workflow](../../.github/workflows/mobile-ci.yml)
runs these checks and Android instrumentation. The [release workflow](../../.github/workflows/release.yml)
builds the iOS simulator app on macOS before publication.

Passing JVM checks, launching an APK, and completing a workflow against a running
daemon on a device are separate verification levels. Run the
[parity checklist](PARITY.md) on both platforms before claiming production parity.
