# Native web design

## Scope

The delivered interface is the real shared-daemon application. Visual acceptance
uses `sos web`, never fixture pages or a component gallery. Construction, read-only
review and human validation remain separate. The daemon, not browser presentation,
is the authority for permissions, execution phases and historical state.

References: [product contracts](../../docs/product-contracts.md),
[daemon protocol](../../docs/daemon-protocol.md) and the Textual presentation rules.
TUI palette values remain authoritative for shared identity; browser-specific
roles make controls readable without restyling Textual. This web interface does
not claim complete keyboard or inspection parity with the terminal interface.

## Visual vocabulary

- Dark, flat surfaces with thin separators, not nested decorative cards.
- Sane and Slop identify mode, never success/failure. Keep the literal mode label.
- Status, selection, focus and diff roles are independent; show text or signs as well as color.
- Bundled DM Sans for prose/controls and system monospace for code, paths, commands and statistics. No remote fonts or CDN.
- Native buttons, links, labelled fields and disclosures remain keyboard-accessible. Reserved browser/OS shortcuts are not intercepted.
- Shared tokens come from `sos_tui.visual_tokens` through the build-time `design_tokens.py` adapter. Do not copy palette constants into components.
- Errors remain explicit; loading disables duplicate actions without silently retrying an uncertain mutation.

## Layout and behavior

The home view shows one mode-specific line above the bottom composer and a subtle
animated ASCII sea, without a technical footer. Recents use single-line
titles with ellipsis, not bordered cards. Settings and connection release are
secondary controls. A lone Discussion tab is omitted; Discussion/Implement
navigation appears only when there is an implementation to switch to.

History loads at native scroll boundaries, retaining the visible overlapping
message instead of presenting Older/Newer/Latest buttons. The composer exposes
one `+` attachment control, a compact mode selector and an icon send/cancel control.
Enter sends, Shift+Enter inserts a newline, and IME confirmation never submits.
Text documents and images are selected locally and sent only on explicit submit;
unsupported binary formats fail clearly without discarding the draft.

Discussion and implementation planning use the full conversation width. Recorded
Objective Plans appear in collapsed drawers associated with completed turns.
Implement uses the displayed objective and saved local settings (Auto plan and
Everything by default). Review plan first shows the current Implementation plan
in a collapsed drawer below the planning reply. Opening it does not accept the
plan. The pace picker and explicit Implement action follow the Markdown inside
the drawer. Each step still needs human validation before import.

The Implement view separates its plan/step/conclusion menu from inspection.
Historical versions are read-only. Diffs keep a one-line explanation visible, with
an expandable full text and unified or side-by-side code, never a current checkout
read. Syntax highlighting uses captured source in a bounded worker. The historical tree
loads children through `implementation.directory`. Review does not mutate files;
corrections require acceptance. Validate step explicitly imports changes and is
not a synonym for technical completion. Review occupies a resizable, non-modal
panel beside inspection; closing it preserves its draft and reading position.

During construction, Discussion is a read-only history view without detaching
work. Returning to Discussion after all steps are built and human-validated
closes implementation and restores its composer. Finish implementation below
Conclusion uses that same close-and-archive path. New messages follow only when
the reader is already at the bottom. Accepted sends clear only the submitted draft.
During Discussion execution, Enter queues the next message in page memory;
failure, cancellation or socket loss restores it without an automatic retry.
Review keeps the next draft editable but does not queue another turn.

Settings and feature dialogs use masked credential fields and daemon auth requests.
Browser storage never receives provider or MCP credentials. AI Check edits its
threshold, API, endpoint, model and key as one acknowledged draft. MCP Connect
chains exact-configuration approval, authentication and connection; server editing
remains file-based. PDF/Office attachments and comprehensive terminal keyboard
parity remain unsupported. Missing functionality must not be represented by fake
controls or fixed synthetic outcomes.

See [DESIGN_SYSTEM.md](DESIGN_SYSTEM.md) for visual/component contracts and
[README.md](README.md#live-workflows) for supported workflows, shortcuts and limits.

## Component boundaries

| Surface | Production component |
| --- | --- |
| Navigation, sessions, provider settings, permissions and composer | `LiveApp.svelte` |
| Historical messages, Markdown and Objective Plans | `LiveConversation.svelte`, `markdown.ts`, `SafeContent.svelte` |
| Lazy recorded Activity and explicit refused-action approval | `LiveActivity.svelte` |
| Construction, versions, snapshot inspection, review and validation | `LiveImplementation.svelte` |
| Native input, buttons, notices and stable reading | `Composer.svelte`, `Button.svelte`, `Notice.svelte`, `ReadingPane.svelte` |
| Correlated requests, atomic history transfers and reconnect state | `daemon.ts` |

## Validation

Automated Chromium checks run against the real C++ daemon and isolated test
storage. A deterministic local provider is test infrastructure, not an installed
workflow. They verify real construction and permission requests, browser refresh
without replay, read-only review and explicit human import. The packaged smoke
starts the bundled daemon with no Python/Node on PATH, verifies empty initial
sessions and rejects retired demo routes. Screenshots remain technical evidence;
visual/product acceptance belongs to the user on the actual distribution.
