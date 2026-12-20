# Textual parity checklist

[Product contracts](../../docs/product-contracts.md) and the
[daemon protocol](../../docs/daemon-protocol.md) define behavior. Touch controls
replace keyboard interactions and terminal-only affordances. A screen or request
handler is not evidence that a flow works on a device.

| Textual reference | Mobile behavior | Check on a device |
| --- | --- | --- |
| Agent jobs (flow management is web and mobile only) | **Flows** in the drawer opens the editor and monitor. **All Jobs** lists agent jobs. **Jobs** shows the selected agent's jobs or the tasks for **Input**. Each agent job has its own Discussion with individual input results, **Triggers** and **Fork to chat**. | Create and pause on mobile, submit from web, resume on mobile and check selection across tabs, parallel agents, FIFO results, unread acknowledgements, both trigger directions and independent forks. |
| `/daemon`, `/new`, `/resume` | On launch the app reopens the selected profile's last confirmed conversation, remembered on this device. **New chat** clears that choice. The drawer lists saved daemons, pinned conversations and recent activity. No local daemon or terminal identity grouping. | Check cold launch, incomplete switches, unavailable sessions, profile switching and deletion, device trust stores, redirect refusal, native credential storage and background/resume. |
| Conversation status and pins | A working buoy matches the conversation title. A yellow anchor marks an unseen completion and a coral hand requests input. Pinned conversations have filled pins. | Check normal and muted titles, reduced motion, waiting status taking precedence, clearing the anchor on open and moving a conversation in and out of Pinned. |
| Remote connections | **Via portal** signs in with a password, starts the account's daemon and shows the username and portal address. **Direct** uses an editable name and bearer token. | Enter a portal hostname without a scheme. Check the same username on different portals, direct-only renaming, independent pins and drafts, reconnect after expiry, and revocation from the portal. |
| Discussion and history viewport | Sane/Slop, Markdown timeline, anchors and bounded earlier/later/latest pages. Unsent input stays in memory and returns only to its original conversation. | Check reading position under page loads, long histories and live messages. Switching during a turn should only ask for confirmation with a draft, attachment or unconfirmed send. |
| Pending messages | The composer shows the daemon's shared follow-up, independently of history scrolling and the local draft. | Queue a long message, switch away and back without a warning, expand the preview and recall it from a second device. Only the recalling composer should receive it. |
| Discussion input | Five-second send withdrawal, one editable pending follow-up, and live status for `wait` and slow Bash. | Undo after a quick reply with attachments and new typing. Check that steering splits Activity without another turn action, keeps the command running and never sends twice. |
| Slop changes | **Explain changes** requests a separate Markdown explanation for a completed reply with saved changes. The footer stays collapsed while the buoy animates and after the response arrives. | Verify idle and busy states, older pages, retry after failure, expansion without a second request, and unchanged chat and draft. |
| Walkthrough | **Download HTML** exports the open saved revision with its interactive reader. | On Android and iOS, save an older revision, cancel another save, then open the downloaded file offline in a browser and check the demo and linked diff. |
| Workspace files | Tap a relative image, PDF, self-contained HTML, Markdown or source link in a live assistant reply (10 MiB maximum; UTF-8 Markdown/source rendering up to 1 MiB). Image formats depend on device support. | Check the single header with filename, PDF-only pagination, Download and Close. Check image zoom, sandboxed HTML, Back, missing files and disconnect. Confirm that no file is fetched before a tap or from frozen views. |
| Markdown | GFM inline styles, nested lists, checkboxes and aligned tables in chat and the document viewer. | Check wrapping, horizontal scroll, Expand table, selection, links, copyable code, formulas and partial replies. |
| Composer, paste, quotes, skills | Native image picking/paste, draft preview/editor, literal text, quote menu, skill chaining/catalog. No external terminal editor or Textual paste blocks. | Pick/paste and send each image type on both platforms; check model image errors, preserved draft and selection, skill argument display and review restrictions. |
| Activity, retries, waits, permission and questions | Compact Activity and Compaction headers, `tok/s` throughput, lightweight tool titles, drill-down, retry/cancel, Ask/AI Check/Danger, manual approval/revoke, masked Bash prompt. | Verify in-turn spacing, historical and live Activity timing/order, lazy details, typing and dismissal with the keyboard open, AI scores and revoke behavior. |
| Settings, `/permissions` | The drawer sheet links to MCP servers, Permissions and Providers when connected and idle. AI Check opens a separate draft with a percentage slider and decision model picker. | Verify summary values, legacy daemon gating, 0% warning, model and key dismissal, failed saves, and Danger confirmation. |
| `/undo`, `/redo`, `/recap`, `/compact`, `/btw` | Turn navigation with a transferred draft, manual/idle recap, inline compaction, side threads, and parent Discussion preview. | Check the red D8 buoy during compaction, counters only on retries, the collapsed summary between Activities, navigation controls, BTW responses and anchor jumps. Browsing must not switch the daemon's active view. |
| `/connect`, `/model`, reasoning | Provider and custom-provider operations, key/device access, model catalogue and context budget. Both lines of the composer control open the same model row and Thinking slider. Choosing a model or tapping context usage opens a separate budget editor. Browser callback is host-local. | Check reasoning without a catalogue load, both budget entry points, cancellation, preserved drafts, credential failure, model limits, saved reasoning on new chats, restored preferences on resume, and selection changes during another live view. |
| `/mcps`, `/worktree` | MCP trust/connect/enable/token and configuration guidance; list/select/create/delete worktrees. Configuration edits and browser OAuth remain on the host. | Check host-managed OAuth, separate enabled/connected state, clean/occupied worktree cases, and inherited configuration after moving. |
| Sane objective and implementation planning | Per-turn plan drawers launch **Implement** with device-local settings (default **Auto plan** and **Everything**). Use the adjacent gear to choose **Review plan first** or **Step by step**. Both paces retain human validation. | Check Save and Cancel across restarts, version anchoring and archives, cancelled/failed planning, both paces and explicit acceptance when reviewing first. |
| Implement construction and Changes | Substeps and technical validation; progress, cancel/resume; hunk explanations, full-file/patch view, snapshot directory tree. Code styling is simpler than Textual's document-wide highlighting. | Check interrupted resume, stable selection across updates, ownership of repairs, full-file scrolling and directory expansion. |
| Review, versions, human validation, conclusion | Read-only review, revision proposal/approval, historical versions, substep marking, step import/validation, conclusion and close/archive. Older unvalidated versions without a saved review boundary omit the transcript. | Open review from a hunk, return to that hunk, then validate. Exercise proposal decline/accept, import conflict, both paces, and close back to editable Discussion. Historical browsing must never read the live checkout or replay tool effects. |
| Version and updates | Development About screen links to source/releases. No automatic check or mobile release pipeline. | Define and verify platform distribution before enabling production update checks. Dev builds must not query an update service. |

## Verification levels

- **JVM and daemon:** The [loopback fixture](README.md#automated-daemon-checks)
  verifies TLS hostname/token/redirect handling, recovery without resending on
  disconnect, approval and Bash prompt restoration, undo/redo, page eviction,
  and draft isolation. It exercises both Implement paces, correction, immutable
  review and diff evidence, isolated import, conclusion and return to Discussion.
- **Android runtime:** Instrumentation covers the empty chat and drawer connection flow,
  Keystore and long diff/review navigation. It does not replace the device
  checklist, including when using the Android emulator in CI.
- **iOS runtime:** The CI build targets the Simulator. It does not establish that
  Keychain, image picker/paste, Darwin TLS/redirects or background/resume work on
  a simulator or physical device. Exercise them against a daemon before release.
- **Transport limit:** The client rejects messages above 16 MiB before decoding
  JSON. The Android OkHttp engine may already have buffered an oversized message
  by then; use a trusted daemon and do not treat this as a socket-level memory cap.
