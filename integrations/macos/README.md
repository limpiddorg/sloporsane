# SOS for Mac

Native SwiftUI and AppKit client for **Apple Silicon, macOS 15+**. Open a local
folder or connect to a remote `sosd`. The welcome screen uses the site's
wordmark and animated ASCII sea. Reduce Motion keeps the water still. Large
titles follow the site's local serif stack (Bembo, Palatino Linotype, Book
Antiqua, Georgia, then the system serif). Body text uses the bundled DM Sans.

## Build and run

Use Xcode 16 or newer, CMake and an internet connection for the first build.
From the repository root:

```bash
export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
bash integrations/macos/build-runtime.sh
options=(-project integrations/macos/SOS.xcodeproj -scheme SOS \
  -destination 'platform=macOS,arch=arm64' -configuration Debug \
  -derivedDataPath build-ai/macos/Xcode)
xcodebuild "${options[@]}" build
open build-ai/macos/Xcode/Build/Products/Debug/SOS.app
```

Re-run `build-runtime.sh` after runtime changes. Xcode embeds `sosd`, `sos-voice`,
Git, ripgrep and Sparkle. Local use does not require the CLI, Docker or Python.
This ad hoc development build is not notarized and cannot check for updates.
See [distribution](DISTRIBUTION.md) for DMG verification, signing, manual
updates and the separate build volume option for synced checkouts.

## Parity and limits

The [product contracts](../../docs/product-contracts.md) and [daemon protocol](../../docs/daemon-protocol.md)
define shared behavior with [Textual](../tui/), [web](../web/README.md) and
[mobile](../mobile/PARITY.md). Available actions depend on daemon capabilities.

| Area | Native Mac controls | Limits and handoffs |
| --- | --- | --- |
| Connections | Local folders, direct WSS and managed pairing | Use the portal for VM power, logs and keys, and the web app for Linux desktop control and screenshot sharing. |
| Environment | Providers, model, reasoning, context, permissions, AI Check, subsessions and MCP servers | The daemon stores provider credentials. Temporary grants belong to the requesting connection. |
| Workspace | Browse the daemon host, switch folders, manage worktrees and review cleanup | Finder and editor actions are local only. The daemon rechecks deletion risks. |
| Discussion | Temporary chats, tags, pins, Activity, decisions, shared Pending, BTW, subsession reader, recap and compaction | Fork copies history, not files or approvals. Undo Send is sender-only. Turn undo and redo change files; the preview shows conversation text only. Markdown does not render math or load workspace files. |
| Composer | Skills, literal text, paste, file drops and local dictation | Send UTF-8 documents or PNG, JPEG and WebP images. PDFs are for local preview only. |
| Sane | Objective versions, planning, isolated construction, saved diffs, review chat, corrections and step validation | Review is read-only. Accepting corrections resumes isolated work. Only validation imports a step. |
| Changes | Slop **Explain changes**, snapshot patches and full files, Walkthrough versions and HTML export | Use **Full file** or **Patch** rather than a side-by-side diff. Historical views use captured data, never the current checkout as a fallback. |
| Flows | Submit tasks, inspect jobs, queues and Inbox, mark results read, stop or resume eligible jobs | Job messages are literal text. Create or edit Flow definitions in the paired web app. |
| Menu bar | Running work, decisions, reviews, unread results, optional notifications and Dock count | Watching does not attach to conversations or mark results read. Usage limits require fresh Codex data from the daemon. |

## Local connection

Open a folder with SOS in Finder or choose **File > Open Folder…**. SOS shares
the startup lock and socket (`/tmp/sosd.sock` by default) with Textual and the
web relay. It reuses the running daemon or starts its bundled copy, checking
socket ownership, peer user and protocol before sending the folder. For a
custom socket, pass the same absolute `--socket /path/to/socket` at launch.

The first launcher supplies `HOME` and the XDG base directories. SOS uses the
same `sos/` stores as Textual; a Finder launch does not source shell profiles.
The app never imports credentials or replaces `~/.local/bin/sos`. Check
`$XDG_STATE_HOME/sos/sosd.log` (default `~/.local/state/sos/sosd.log`) on startup
failure. Disconnecting closes the Mac integration only.

## Connections and web access

Open **File > Connections…** (Shift-Command-K). A replacement connection must
complete protocol negotiation and confirm its workspace before the previous
integration closes. Failure never selects Local automatically.

- **Remote** takes a [daemon URL](../../docs/remote-daemon.md) such as
  `wss://host/sos` and its 64-character lowercase hex integration token. The
  daemon chooses the folder. The Mac verifies TLS and does not follow redirects.
  **Connect and Save** stores the direct token in Keychain. **Forget** removes
  it from this Mac, not from the server.
- **Managed account** takes the portal HTTPS origin and a password account.
  The [mobile pairing contract](../../deployment/k8s/README.md) can start the
  account's daemon on a running VM, not power on the VM. Password, cookie and
  CSRF state are transient. Worker tokens and optional renewable device keys
  are in Keychain, separate from direct credentials at the same endpoint.
  Disconnect keeps the pairing. Disconnect before **Unpair** to revoke the
  device key. Older fixed 30-day keys require manual revocation in the portal.
- **Pair Web App** records an explicitly supplied HTTPS origin or the exact
  `http://127.0.0.1:port/` address of a running [SOS Web](../web/README.md).
  Local links are per socket and launch folder. Remote links are per endpoint.
  Managed accounts use `/webapp/` on the portal only when advertised at sign-in.
  Sign in separately in the default browser. Verify the account, daemon and
  workspace shown in Connections before working there. The handoff opens a URL
  only, without credentials, files, session identifiers or commands.

## Reading conversations

The connection and watched catalog are shared. Browsing the list does not open
conversations. Select a row to attach, or use its context menu to open another
window. Command-T opens a separate tab with its own attachment, local draft and
reading position. Command-K searches the commands available in this window.
Command-[ and Command-] page through overlapping windows. Jump to Latest resumes
following. Activity details load only on expansion, never from a checkout file.

System window restoration saves target and reading bookmarks, not draft text.
Drafts stay in memory while switching sessions in the same window. Use **Close
Conversation** to detach before deleting an idle history. Closing a tab does not
cancel accepted work.

At the latest page, the Mac opts into [provisional text](../../docs/daemon-protocol.md#provisional-text)
for supported Responses WebSocket and HTTP streams. Retry, Stop or reconnect
discards the preview. Only complete messages enter history.

## Working in SOS

- **New Chat** (Shift-Command-N): choose Sane or Slop. Type `/` for commands
  and skills. Command-Return sends or queues a message. **Local Dictation**
  downloads a Whisper model on request, then records up to 60 seconds. Audio
  stays on this Mac, even with a remote daemon. Review the draft before sending.
- **Implement**: expand an objective plan and select a version. The gear lets
  you review the plan first or start automatically, and build everything or
  wait after each step. Inspect saved changes and discuss individual hunks.
  **Validate and import** accepts any remaining unchecked substeps too.
- **Walkthrough**: from an idle Discussion, preview a Git commit range or an
  uncommitted snapshot. Generating sends changes and matching private context
  to the selected provider. Only commit ranges can be extended.
- **Flows and Jobs** (Shift-Command-F): choose a saved Flow, use **Add Task**,
  then **Open Job** to follow a run. **Edit in Web App** opens the paired URL.
- **SOS > Settings** (Command-comma): configure the menu bar, global shortcut,
  open at login, alerts and quota display. SOS stays running after the last
  window closes by default. Notifications are opt-in and omit names by default.

## Environment and workspace

Use Shift-Command-E for **Environment Settings**. Close the conversation
to configure defaults for new chats. With a conversation open, inspect its
restored model and context instead. Provider accounts, permission policy and
MCP configuration are shared daemon settings. Check the exact configuration
before connecting to an MCP server. Enabling and connecting are independent.

Open or drop a local folder to change the launch destination. Shift-Command-O
browses the daemon host instead. **Select Folder** moves the conversation, or
creates an empty one when none is open. Skills and MCPs remain inherited from
the source. For local files use Reveal or Open in Editor (TextEdit by default).
The repository tab lists worktrees in Sane and stays read-only during Implement.
Worktree changes require Slop.
Cleanup previews are connection-specific. Changed risks restart confirmation,
and deleting a conversation never implies consent to remove its worktrees.

## Verification

With the build options above, run hosted tests using Python 3.11+ for the
fixtures (`/opt/homebrew/bin/python3` by default, or set `SOS_TEST_PYTHON`
in the test environment):

```bash
xcodebuild "${options[@]}" -only-testing:SOSTests -parallel-testing-enabled NO test
```

The hosted Swift suite uses the bundled daemon, loopback provider and TLS fixtures, scripted
portal responses and captured browser URLs. Run fixtures serially to avoid
timeouts when their processes start and stop concurrently in the test host.
Omit `-only-testing:SOSTests` to include UI automation in an authorized session.

Both UI tests passed locally, covering light and dark launch, opening a folder,
navigation, a draft in a separate tab and disconnecting. Physical microphone
input, notification delivery, login items, real portal pairing, Developer ID
signing, notarization, clean installs and remote CI remain unverified. See [performance
measurements](PERFORMANCE.md) for workloads and exclusions, and the
[distribution checklist](DISTRIBUTION.md#evidence-still-required) for release checks.
