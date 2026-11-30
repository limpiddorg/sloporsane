# Native web design contracts

## Scope and references

The native gallery is a component workbench, not a second fixture application.
The existing `sos-web` Textual preview remains the comparison surface until the
native workflows have parity. Nothing here changes the terminal palette,
permissions, launch command, or live integration.

References: [`docs/product-contracts.md`](../../docs/product-contracts.md), the
actual Textual sources below, and [limpidd.com](https://limpidd.com/). The site's
dark presentation, restrained blue/green/gold accents, compact controls and
sans-serif/technical-monospace distinction inform the web vocabulary. Its ocean,
buoy animation, gradients, hero typography, glass and marketing layout do not.
TUI palette values are authoritative for shared identity; browser-specific roles
make text and controls readable without restyling Textual.

## Visual vocabulary

- Dark only: anthracite `#181B1B`, foreground `#E6EDF3`, content `#242A31`, input
  `#303A48`, code `#101215`. Use flat surfaces and thin separators, not nested cards.
- Sane `#05b07d` and Slop `#F51D53` identify **mode**, never success/failure.
  Keep the literal mode label. Use dark text on filled mode controls; the Slop
  foreground is not small body text on dark surfaces.
- Status roles are independent: turquoise for running/information, pale green
  for completed/validated, gold for attention, light coral for error. Always show
  a word or sign as well as color. A running fixture is explicitly synthetic.
- Diff addition/removal roles have their own pale green/red text and dark tinted
  surfaces, with `+` / `-` signs. Sane green is not a diff or validation token.
- Blue identifies selection/action, not keyboard focus. Selected rows retain a
  marker and `aria-current`; keyboard focus is a two-pixel turquoise outline with
  two-pixel offset, so a selected row can also be focused. Hover does not select.
- The Sessions heading has anthracite text on gold `#E9C46A`, spanning its pane.
  Do not use white on gold. Links are underlined; errors include explicit text.
- Browser secondary text is lighter than TUI `MUTED_COLOR`. Text pairings target
  WCAG AA 4.5:1, focus and required control borders 3:1 against adjacent surfaces.
  Decorative pane separators need not imply interactive boundaries. Disabled
  controls retain readable text with a dashed border, not page-wide opacity.
- System UI font for controls and prose; `ui-monospace`, SFMono-Regular, Menlo,
  Consolas for code, filenames and commands. No font download or CDN. Type scale:
  12px metadata, 14px controls, 15px prose, 18px section headings; line-height 1.5.
- Spacing: 4/8/12/16/24px. Controls at least 32px high, 4px corner radius, no shadow.
  Compact two-line session rows have no blank spacer. Long titles ellipsize but
  retain their accessible name and native title; status labels never truncate.
- Motion only communicates an active state. Loading keeps a literal label when
  reduced motion disables the spinner. Never animate historical completion.

`src/sos_tui/visual_tokens.py` in the TUI package owns shared palette values and
separate web roles. `sos_tui.config` preserves public constant names; web CSS
custom properties are generated from the same source at build/development time.
Do not copy hexadecimal colors into components. Typography/density are web-only.

## Interaction and layout

- Discussion fills the workspace outside implementation planning. Objective Plans
  are collapsed drawers attached to the final assistant message of each completed
  turn with a plan, never a permanent right-hand pane. Preserve the exact
  `Objective plan · updated` title and links to existing implementations.
- Only planning splits discussion and a proposed plan. Implement inspection later
  uses a menu plus content, with review as a contextual pane. At 1440×900 use a
  compact sidebar and two readable content columns; at 1100×720 shrink the sidebar
  and let controls wrap. Below 900px pane groups stack in document order. This is
  overflow protection, not a new mobile workflow. Never shrink text to fit.
- Pane content has `min-width: 0`; code may scroll horizontally, not the whole
  document. Scrolling regions have labels and keyboard access. Do not hide actions
  on narrower desktops. One external scroll owns the plan/steps/conclusion menu.
- Native buttons, links, labels, textareas and disclosure buttons are the baseline.
  Drawers expose `aria-expanded`/`aria-controls`, mount details only while open,
  and support Enter/Space. Pointer activation may retain composer focus; keyboard
  activation must remain focused and reachable. Do not make the whole page a key trap.
- Draft editing, multiline paste, selection/copy and browser history stay native.
  Enter in the foundation composer inserts a newline; visible Send is explicit.
  Workflow-specific shortcuts belong to later integration, not the primitives.
- Cmd/Ctrl+L, Cmd/Ctrl+T, Cmd/Ctrl+W and OS Quit stay with the browser. Tabs,
  Previous/Next, Toggle explanation and dismiss controls must have visible equivalents.
- Preserve per-session drafts, reading position and selection on navigation. Follow
  new content only when already at the bottom. Pointer drawers/Changes must not
  unexpectedly steal composer focus. Never replay actions by opening history.
- Construction, technical validation, read-only review and human validation remain
  separate. A completed substep is not human approval. Historical snapshots never
  read the checkout, run commands, change permissions or become current by browsing.
- Loading is labeled and disables duplicate action; disabled actions have context;
  errors keep draft text and offer explicit recovery, never silent retry. Preview
  actions return unavailable feedback without changing fixed fixture status.

## Surface map

Paths in the Textual column are under `integrations/tui/src/sos_tui/`, unless
prefixed `web/`. Test filenames are under the corresponding integration's `tests/`.
The native column is a reuse map, not a claim that all workflows are implemented.

| Surface | Textual / existing preview source | Native component boundary | Existing regression coverage |
| --- | --- | --- | --- |
| Sessions, two-line status, new preview | `web/src/sos_web/sessions.py`, `app.py` | `NativeApp`, `SessionSidebar`, `SessionRow` | web `test_launcher.py`, `test_sessions.py`; `browser_smoke.py --native` |
| Discussion and mode composer | `app.py`, `message_input.py`, `mode_button.py`, `user_message.py` | `Conversation`, `Composer`, `WorkspaceMemory` | `test_mode_button.py`, `test_paste_blocks.py`, `test_copy_selection.py`; native smoke draft/clipboard checks |
| Markdown, code, tables | `response_markdown.py`, `code_colors.py` | `sos_web.content`, `SafeContent` (plain readable code, no syntax recoloring) | web `test_content.py`, native smoke long Slop history |
| Activity, tools, refusals, compaction | `turn_activity.py`, `chat_collapsible.py`, `tool_view.py`, `manual_approval.py` | `Activity`, `ToolDetails`, `Drawer` | `test_history_details.py`, `test_manual_approval.py`; native smoke lazy/refusal checks |
| Per-turn Objective Plans | `objective_drawer.py`, `objective_workspace.py`, `objective_plan.py` | `ObjectivePlan`, Python completed-turn association | `test_objective_drawers.py`; web `test_content.py`, native smoke existing link |
| Split implementation planning | `implementation.py`, `implementation_plan.py`, `discussion_preview.py` | `PlanningPane`, `Conversation`, `Composer` | `test_objective_workspace.py`; native smoke planning-only fixture |
| Versions, steps, progress, conclusion | `implementation_workspace.py`, `implementation_step_list.py`, `implementation_step_view.py` | `ImplementationMenu`, `StepOverview`, `ImplementationWorkspace` | `test_implementation_workspace.py`; web `test_implementation_content.py`, native smoke |
| Historical code and explanations | `implementation_code.py`, `historical_document.py` | `HistoricalCode`, snapshot-only `syntax.py`, shared diff rows | `test_implementation_diff_order.py`, `test_historical_document.py`; native syntax/scroll/copy checks |
| Shallow Changes tree | `implementation_changes_tree.py` | `ChangesTree`, structural `changes.ts`, shared Python bounds/targets | `test_implementation_changes_tree.py`; `native_tree.mjs`, native directory smoke |
| Review, correction, human validation | `implementation_review_chat.py`, `implementation_revision_plan.py`, `confirmation_bar.py` | `ReviewPane`, `StepOverview`, `CancelPreviewDialog`; shared conversation/composer | `test_implementation_workspace.py`, `test_confirmation_bar.py`; native review/unavailable-action smoke |
| Focus, scroll and responsive layout | `stable_scroll.py`, `turn_navigation.py`, `ui_host.py` | `ReadingPane`, `HistoricalCode`, `implementation-keys.ts`, native focus/selection | `test_stable_scroll.py`, `test_chat_scroll.py`; native smoke at 1440/1100 |
| Local attachments, URL/title, test notifications | `web/src/sos_web/browser.py`, `static/browser.js` | `BrowserTools`, `LocalFiles`, `NativeApp`, `PreviewConnection` | web `test_browser.py`, native `browser_features.py` scenarios |

The workbench imports the production primitives directly from `frontend/src/lib`.
Add compound examples there only when their actual workflow components arrive;
do not duplicate the fixture controller or build a general widget framework.

## Bounded fixture parity checklist

All twelve records in `sos_web.fixtures` are independent snapshots, not stages of
a live simulation. Baseline coverage is in web `test_sessions.py`,
`test_preview.py`, `test_browser.py`, `browser_smoke.py` and `browser_features.py`.
Native twelve-fixture coverage is exercised by `browser_smoke.py --native`, including
the `browser_implementation.py` scenarios. Root-route/packaging parity remains pending. The
foundation gallery alone does not complete any row, and technical checks do not
grant human validation.

| Fixture ID | Required observable parity | Native status |
| --- | --- | --- |
| `overview` | Full-width discussion, lazy Activity/tool detail, updated Objective Plan drawer; existing Implementation link on a fixture with a branch | Discussion covered (link checked on `building`) |
| `building` | Running label, steps/substeps, Changes, historical hunks and explanations, unavailable cancel without mutation | Implement coverage |
| `checks` | Independent running label and retained draft; switching cannot affect `building` | Discussion covered |
| `attention` | Lazy Refused tools section, immutable history, unavailable approval | Discussion covered |
| `slop-long` | 40 full synthetic turns/Activities, Markdown/code/table, compaction, multiline draft and stable reading position | Discussion covered |
| `sane-discussion` | No plan drawer before a plan exists; full-width discussion | Discussion covered |
| `sane-planning` | Planning-only split pane, editable draft, no constructed steps; unavailable Implement | Planning covered |
| `sane-validation` | Finalized substeps, separate technical-validation Activity/progress, not human approval | Implement coverage |
| `sane-review` | Historical diff, eligible review draft, correction proposal; no real approval | Implement coverage |
| `sane-corrections` | Whole versions 1/2 with different negative-limit content, stable hunk selection and read-only old version | Implement coverage |
| `sane-interrupted` | Work-step selection, interruption explanation and unavailable Continue | Implement coverage |
| `sane-completed` | Validated step labels, conclusion, historical inspection; no real Close execution | Implement coverage |

Cross-cutting parity: local-only drafts/attachments, bounded fragments and browser
Back/Forward/reload, explicit test notifications, no automatic completion events,
no daemon/auth/storage/reconnection. File bytes must never enter the protocol.
Foundation validation covers token compatibility, contrast, reusable states,
keyboard focus and reduced motion. Native Discussion/planning checks add the two
desktop layouts, draft/attachment isolation, clipboard input, lazy details, view
history, explicit restart and notification API branches. Review attachment context
and Implement keyboard/inspection are covered by the native workflow scenarios.

The browser retains native Tab traversal. Implement uses Alt+R for the terminal's
review-toggle intent, with a visible Toggle review control; Escape dismisses review
or a native cancellation confirmation. Arrow keys are contextual to the workspace,
version selector or empty review, never global. Nonempty drafts retain editing keys.
Historical syntax arrives after plain rows and changes only color, not layout. All
status/progress displays remain labeled synthetic, including completed fixtures.
