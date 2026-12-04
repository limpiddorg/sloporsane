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
- System UI fonts for prose/controls and system monospace for code, paths and commands. No font downloads or CDN.
- Native buttons, links, labelled fields and disclosures remain keyboard-accessible. Reserved browser/OS shortcuts are not intercepted.
- Shared tokens come from `sos_tui.visual_tokens` through the build-time `design_tokens.py` adapter. Do not copy palette constants into components.
- Errors remain explicit; loading disables duplicate actions without silently retrying an uncertain mutation.

## Layout and behavior

The home view is deliberately quiet: a faint, recessed buoy above a centered
composer, without a welcome paragraph or technical footer. Recents use single-line
titles with ellipsis, not bordered cards. Settings and connection release are
secondary controls. A lone Discussion tab is omitted; Discussion/Implement
navigation appears only when there is an implementation to switch to.

History loads at native scroll boundaries, retaining the visible overlapping
message instead of presenting Older/Newer/Latest buttons. The composer exposes
one `+` attachment control, a compact mode selector and an icon send/cancel control.
Enter sends, Shift+Enter inserts a newline, and IME confirmation never submits.
Text documents and images are selected locally and sent only on explicit submit;
unsupported binary formats fail clearly without discarding the draft.

Discussion fills the workspace except during implementation planning. Recorded
Objective Plans appear in collapsed drawers associated with completed turns;
opening a drawer does not accept a plan. The planning pane displays the proposed
implementation plan with a distinct Implement action. Auto plan asks for a pace.

The Implement view separates its plan/step/conclusion menu from inspection.
Historical versions are read-only. Diffs expose their recorded explanation, patch
and full before/after text, never a current checkout read. The historical tree
loads children through `implementation.directory`. Review does not mutate files;
corrections require acceptance. Validate step explicitly imports changes and is
not a synonym for technical completion.

During construction, Discussion is a read-only history view without detaching
work. Returning to Discussion after all steps are built and human-validated
closes implementation and restores its composer. New messages follow only when
the reader is already at the bottom. Drafts remain editable during execution but
are not queued; accepted sends clear only the submitted draft.

Settings use masked credential fields and daemon auth requests. Browser storage
never receives provider credentials. Advanced AI Check/MCP configuration remains
in the shared TUI. PDF/Office attachments, full TUI hunk navigation/syntax
coloring and comprehensive terminal keyboard parity remain gaps in this web
surface. Missing functionality must not be represented by fake controls or
fixed synthetic outcomes.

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
