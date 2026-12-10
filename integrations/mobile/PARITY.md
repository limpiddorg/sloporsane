# Textual parity checklist

[Product contracts](../../docs/product-contracts.md) and the
[daemon protocol](../../docs/daemon-protocol.md) define behavior. Touch controls
replace keyboard interactions and terminal-only affordances. A screen or request
handler is not evidence that a flow works on a device.

| Textual reference | Mobile behavior | Check on a device |
| --- | --- | --- |
| `/daemon`, `/new`, `/resume` | The app opens on an empty chat. A left drawer offers the saved daemon list, New, and conversations ordered by latest activity; tapping a conversation attaches directly. The daemon list has an add form with a masked token. No local daemon or terminal identity grouping. | Verify drawer navigation, profile switching and deletion, device trust stores, redirect refusal, native credential storage, background/resume, and unavailable sessions. |
| Discussion and history viewport | Sane/Slop, Markdown timeline, anchors, bounded earlier/later/latest pages, position jump. Unsent input stays in memory and returns only to its original conversation. | Check reading position under page loads, long histories and live messages; cancellation/rejection and queued attachments. |
| Composer, paste, quotes, skills | Native image picking/paste, draft preview/editor, literal text, quote menu, skill chaining/catalog. No external terminal editor or Textual paste blocks. | Pick/paste and send each image type on both platforms; check model image errors, preserved draft and selection, skill argument display and review restrictions. |
| Activity, retries, waits, permission and questions | Lightweight tool titles, drill-down, retry/cancel, Ask/AI Check/Danger, manual approval/revoke, masked Bash prompt. | Verify historical and live Activity timing/order, lazy details, typing and dismissal with the keyboard open, AI scores and revoke behavior. |
| `/undo`, `/redo`, `/recap`, `/compact`, `/btw` | Turn navigation with a transferred draft, manual/idle recap, compaction status, side threads, and parent Discussion preview. | Check navigation controls, compaction under retries, BTW response and anchor jumps, and that browsing does not switch the daemon's active view. |
| `/connect`, `/model`, reasoning | Provider and custom-provider operations, key/device access, model catalogue, context budget, reasoning cycling. The composer opens a model picker and a context slider with exact token entry. Browser callback is host-local. | Check credential failure/cancel, model limits (including models without an advertised maximum), saved selection, and selection changes during another live view. |
| `/mcps`, `/worktree` | MCP trust/connect/enable/token and configuration guidance; list/select/create/delete worktrees. Configuration edits and browser OAuth remain on the host. | Check host-managed OAuth, separate enabled/connected state, clean/occupied worktree cases, and inherited configuration after moving. |
| Sane objective and implementation planning | Per-turn plan drawers, branch navigation, manual or automatic plan, pace picker. Planning uses a touch panel instead of the terminal split pane. | Check version anchoring and archives, cancelled/failed planning, both paces and the transition from finalized plan to construction. |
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
