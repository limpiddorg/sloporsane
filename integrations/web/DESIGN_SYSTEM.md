# Web design system

## Intent and scope

A quiet, technical interface for reading and steering real work. The web application
uses DM Sans, compact rectangular controls, neutral surfaces and restrained motion.
The terminal interface and daemon protocol are unchanged. Construction, read-only
review and explicit human validation retain their existing semantics.

This document describes the components used by `LiveApp.svelte`, not a replacement
application or a shipped gallery. The source-only playground is described below.

## Sources of truth

| Source | Responsibility |
| --- | --- |
| `integrations/tui/src/sos_tui/visual_tokens.py` | Shared identity palette, unchanged by the web design system |
| `src/sos_web/design_tokens.py` | Exposes that palette as `--palette-*` alongside legacy web roles |
| `frontend/src/tokens.css` | Semantic colors, opacity, spacing, dimensions, typography, radius, borders, shadows and layers |
| `frontend/src/typography.css` | Local DM Sans variable font, text hierarchy and Markdown |
| `frontend/src/motion.css` | Global motion controls, effect parameters and CSS interaction/overlay motion |
| `frontend/src/components.css` | Shared component anatomy and states |
| `frontend/src/live.css` | Application layout using the shared foundations |
| `frontend/src/lib/ui/motion.ts` | Interruptible transitions, intrinsic resize and visibility-aware loops |
| `frontend/src/lib/ui/overlays.ts` | Top-layer positioning, menu keys and native modal lifecycle |

`--sos-*` compatibility aliases let existing inspection components consume the same
semantic roles. Do not copy palette literals into new components. Use semantic
roles rather than mode colors for ordinary actions, success or errors.

## Foundations

| Role | Default |
| --- | --- |
| Background / surface / control | `#181B1B` / `#242A31` / `#303A48` |
| Primary / secondary text | `#E6EDF3` / `#B2BFCC` |
| Sane / Slop | `#05B07D` / `#F51D53`, reserved for mode and workflow identity |
| Activity / progress | TUI coral tools, turquoise reasoning/progress, yellow reads, algae skills, red refused-action indicators |
| Radius | 0, 2, **10**, 12, 14, 18px; full radius for circular indicators and the segmented pace pill |
| Space | 0, 2, 4, 8, 12, 16, 20, 24, 32, 40, 48px |
| Controls | 28px compact, 32px default, 40px large; 44px coarse-pointer targets |
| Menu / toolbar | 32px / 40px |
| Horizontal control padding / icon gap | 10px / 8px |
| Panel / modal padding | 16px / 24px |
| Conversation width | 800px maximum |
| Icons | Lucide outline, 12/14/16/20/24px, 1.5 stroke, rounded caps and joins |

The dominant radius is 10px. Shadows belong to floating menus, popovers, dialogs
and the floating review, not ordinary panels. Buttons use a softer mixed surface
(`--color-button`) with transparent resting borders, rather than a hard outline.
Borders are neutral and low contrast; keyboard
focus has its own stronger outline. Disabled controls retain their shape and use
an explicit disabled state, not a dashed alternate design.

Sane and Slop are not success/failure colors. Diff additions/removals use separate
semantic roles derived from the palette, retain their `+`/`-` signs, and never rely
on color alone. Error messages have text and an alert role. Implementation selection
uses a muted blue surface; selected step numbers are yellow, active numbers turquoise,
and human-reviewed numbers algae. Ordinary text remains neutral.

Live step summaries use turquoise and their numbered step/substep headings use
yellow. Substep content is ordered title, compact Activity, then explanation;
future substeps retain their titles without invented activity or explanations.
The text progress bar uses eight stable character cells beside the completion
count, without a redundant Construction label. Review/validation actions are quiet
ghost controls. A single bottom keyboard help line stays outside scrollable content
and changes with the active workspace, focused control and overlays.

### Typography

DM Sans normal and italic variable fonts are bundled through
`@fontsource-variable/dm-sans`, without a remote font service. Code uses the system
monospace stack. Use weights 400, 500 and 600.

| Role | Size / line height |
| --- | --- |
| Page | 24 / 32px |
| Section | 18 / 26px |
| Subsection | 15 / 22px |
| Conversation | 14 / 23px |
| Body | 14 / 21px |
| Control | 13 / 18px |
| Description | 12 / 18px |
| Metadata | 11 / 16px |
| Indicator | 10 / 14px |
| Code | 13 / 20px |
| Prose title | 22 / 30px |
| Prose section | 17 / 25px |
| Prose subsection label | 12 / 18px, medium weight and secondary color |

Statistics use tabular numbers. Markdown shares these roles for headings, lists,
links, tables, quotations and code. Code scrolls horizontally instead of breaking
historical source lines. Model-provided HTML remains escaped by the existing
Markdown renderer; styling does not change content trust.

Prose uses a 16px block gap and 28px section gap. Plan chrome is a small secondary
label, not another heading competing with step titles. Each new user turn after
an existing record starts 48px lower (`--conversation-turn-gap`); no separator is
added between turns. Activity's compact internal spacing is unchanged. The floating
review uses a smaller local turn gap to fit its bounded conversation viewport.

### Identity

The sidebar uses the supplied `assets/logomark-white.png` at 52px wide, controlled
by `--brand-wordmark-width`. The application home has no background buoy. It shows
one short line centered in the remaining space above the bottom composer:
"Build together, step by step." for Sane, "Describe it. Let SOS build." for Slop.
The text follows the acknowledged mode; changing modes never clears the draft.
The earlier `Buoy.svelte` relief example remains development-only in the playground.

Only the main workspace receives a subtle background-to-lighter-bottom gradient
(`--color-workspace-bottom`). The website's ASCII sea sits behind the composer at
28% opacity, beginning 42px above its top edge, raised by three 16.67px character
rows from the original 8px inset. Its full-width region follows the
input's actual layout as drafts/attachments grow, without position polling. It
extends only slightly above the composer, not across history or readonly views
without a composer. The sidebar
keeps its flat background. `WorkspaceWaves.svelte` animates a single, bounded 2D
canvas using `workspace-sea.ts`, adapted from the sibling website's
`frontend/src/lib/ascii-sea.ts`. The same night inks, fixed character cells and
wave equations evolve the glyphs and crests; this is not a sliding still image.
No 3D engine, extra font, dependency or runtime website request is needed.

Rendering is capped at 12 FPS and a 1600×400 backing buffer at DPR 1, including on
Retina/4K screens. The glyph atlas is rasterized once, grid phases are cached,
unchanged cells are not repainted, and resize rebuilding is debounced. A gated
timer/rAF loop stops when hidden, offscreen, under reduced motion, or when global
motion/loops or `--workspace-waves-enabled` are disabled. The last frame stays
visible, and resuming does not catch up missed frames. Teardown cancels timers,
observers and subscriptions and releases the canvas buffers.

`--workspace-waves-opacity` and `--workspace-waves-inset` control the decoration.
The backing height follows its visible region up to 400px, preserving glyph shape.
`assets/ascii-waves.webp` is only a fallback for unavailable 2D canvas contexts; it
is not downloaded on the normal animated path. The fallback is a transparent
1600×400 night still from the same website renderer at time 8s (scene 1600×900,
no buoy footprint), with its horizon fade baked into alpha. Its horizontal scale
uses `--workspace-waves-width` / `--workspace-waves-height`; WebP quality 65 / alpha
quality 40 is below 100 KiB.

## Component contracts

All paths below are under `frontend/src/lib/`, with shared primitives in `ui/`.

Execution, retry, wait, compaction, restoration and update information belongs in
a neutral `StatusBox` immediately above the composer, or inside a blocking input
area. Never present execution state as loose text at the top of the workspace or
as a decorative colored left stripe. Review and BTW use the same boxed treatment
near their own input. Historical content keeps its existing recorded presentation.

Feature dialogs use compact content widths, explicit field spacing and one aligned
footer for primary actions and one dismissal action. A dialog with its own
Not now action omits Close. All permission policies use Save, closing only after
acknowledgement. Permission policies remain visible together
in their semantic colors, with 12px gaps and 44px targets. The Permissions dialog
is top-anchored: changing policies grows the content downward without moving the
choices, including when an error appears. AI Check uses a clickable 0–100% range with keyboard
control and a visible value. Session titles and previews use body typography, not
tiny native list text. Do not reserve empty preview space before a selection.

| Component | Anatomy, variants and behavior |
| --- | --- |
| `Button` / `Icon` | Icon, optional loading indicator, label. Neutral, primary, ghost, danger and explicit mode variants. Native button semantics; disabled/loading prevent activation; focus, hover and press share tokens. Icon-only controls require an accessible name. |
| `Field` | Label, native input, hint/error linked with `aria-describedby`; invalid, disabled and password states. Secrets remain masked and are never persisted by the component. |
| `Select` | Labelled trigger, top-layer listbox, selected check. Default field or `inline` value-and-chevron variant without a resting box; inline menus align to the value's right edge. Arrow keys, Home/End, typeahead, Enter/Space, Escape and focus restoration. Selection is a value change, not an implicit daemon request. |
| `ModelPicker` | Daemon-backed model choices, shared menu position/keyboard actions. Catalog order and acknowledgement remain authoritative. |
| `ModePicker` | The colored Sane/Slop button itself is the toggle: text only, no nested switch indicator or dropdown. Switch semantics expose Slop checked and Sane unchecked. Click, Space or Enter requests the opposite mode. The daemon acknowledgement controls state; pending requests are guarded and failures retain the previous mode. Disabled while running or implementing. |
| `Popover` | Trigger plus contextual content, or a context-menu variant with a pointer anchor. Shares collision handling and dismissal. Does not grant permissions. |
| `Tooltip` | Delayed hover/focus description, Escape dismissal, top-layer positioning. Never put essential instructions only in a tooltip. |
| `ConfirmDialog` / `modal` | Native modal dialog, title, explanation, Cancel/Continue. Cancel is initially focused for consequential actions. Native inertness/focus trapping and scroll locking do not wait for animations. Escape cancels. Closing Settings clears its temporary key. |
| `Choice` / `Slider` | Native checkbox, radio, switch and range input semantics; visible labels and keyboard operation. Switches are rectangular, not decorative mode pills. |
| `TabBar` / `Tabs` | Thin text tabs with a 1px active underline, no filled button surface. Roving focus and labelled panel; Left/Right and Home/End select and focus. Workspace tab transitions retain the existing asynchronous Discussion/history workflow. |
| `PacePicker` | Step by step and Everything share a single segmented pill with a contrasting selected segment. Both segments and Implement use the same control height, including coarse-pointer targets. Native radio semantics and arrow keys remain; choosing a pace never starts construction. Used in settings, Auto plan and planning. |
| `Badge` / `Notice` | Compact metadata or an inline message. Neutral status by default; mode variants explicit. Notices retain text and alert/status semantics. |
| `Toast` | Status text and dismiss button, configurable lifetime, pause while hovered/focused. Not a substitute for persistent errors, permissions or validation. |
| `Disclosure` | Full-width labelled toggle, directional chevron, lazily mounted content. `aria-expanded`/`aria-controls`; Enter/Space; optional open callback for historical reads. Reversing a transition does not replay a tool. |
| `AgentStatus` / `TaskProgress` | Small turquoise active dot, neutral idle dot, actual state label and authoritative completed/total progress in TUI turquoise. Activity loops stop when work stops, is offscreen, or the document is hidden. No estimated progress. |
| `ActivityIndicators` | Ordered TUI kind markers from lightweight history flags or already-present entries; never load detail for colors. Tools coral, reasoning turquoise, reads yellow, skills algae, refused actions red. Expanded rows retain textual labels and errors. |
| `CodeBlock` | Header, explicit copy action, selectable scrollable code; optional diff line roles. Clipboard errors are visible. Historical text is supplied by the existing snapshot protocol, never the current checkout. |
| `ReadingPane` | Labelled keyboard-accessible scroll region; follows only while already at the bottom, preserves history-window anchors and per-view positions. |
| `ResizablePanel` | Scrollable content and directly manipulated divider. Pointer capture, Left/Right and Home/End; constrained width. Manual resizing is never eased. Small screens stack navigation and inspection. |
| `Composer` / live chat composer | Labelled draft, attachments, mode/model controls and submit/cancel. Drafts clear only after acknowledgement, retaining later edits. Intrinsic growth is observed independently of its animated wrapper. |
| `LiveConversation`, `LiveActivity`, `LiveImplementation` | Domain compositions of the shared primitives. Lazy historical loading, approval boundaries, review and import are retained. Historical messages do not receive per-token or repeating animation. |
| `LiveDiff` | One-line plain-text description (ellipsis and full title) beside thin Unified / Side by side tabs; code fills the remaining inspection height. Layout selection survives file navigation. Unified preserves literal patch signs and Copy. `SideBySideDiff` displays full historical files with aligned line numbers, changes, blank placeholders, synchronized vertical scrolling and independent horizontal scrolling/Copy. Missing text is explicit; inconsistent patches fall back to unmarked snapshots, never the current checkout. |

Settings, pace, confirmation, Discussion, planning, construction, review, historical
code, Activity, permissions and question states share these foundations. Below
700px the session sidebar is explicitly opened from the toolbar, and inspection
navigation stacks above content. Desktop sidebar collapse uses its own motion
parameters; no session or daemon state is lost by changing presentation.

Settings uses quiet Account, Model and Display groups above a compact connection footer.
Display can hide the bottom keyboard help for the open page without disabling keys.
The masked key/device authorization controls are disclosed through `Connect provider`;
collapsing or closing clears the unsent key. An ongoing authorization reopens the
section. Values use inline selects and secondary actions use ghost buttons. Inputs
have a subtly contrasting surface and acquire a border on focus. Apply actions sit
alongside their inputs. Only the connection footer has a divider, with a labelled
connection dot and plain wrapping workspace path. Submission and confirmation remain
explicit; changing a field or disclosure never sends credentials.

Activity rows use a 24px minimum on fine pointers, 44px on coarse pointers. Nested
read rows have the same directional chevron as other expandable rows. Labels and
chevrons share semantic colors: reads yellow, tools coral, reasoning turquoise and
skills algae; errors retain their error color. Collapsed groups use summary flags
without requesting historical bodies just to recover a color. Nested details
have shallow indentation, 2px spacing, compact code headers, and code output
scrolls within a 240px region without truncating its text or Copy result. The
implementation sidebar, historical diffs and review have distinct subtle surfaces;
review's turquoise heading distinguishes inspection from green Sane planning.

Implementation versions load automatically on entry and at version boundaries,
not on every progress event or menu interaction. The inline Version selector
replaces the manual loading button; failures show a retry without changing the
displayed snapshot. Clicking a changed file opens its dedicated diff view.

`Toggle review` on a step and `Discuss changes` on a diff open the same non-modal
panel centered near the inspection area's bottom. It has a bounded scrolling
thread, persistent unsent draft and explicit
close control; closing returns focus to the trigger. The floating panel uses 16px
outer padding, 12px between header/thread/composer and 8px within the composer.
Correction actions stay grouped with their proposal. Cancel review response and
Send share a footer row without a mode badge or boilerplate hint.
The secondary action never submits the form. Extra inspection scroll space lets
the final step content or code lines move above the panel. On narrow screens the
review stacks below content instead of covering it and opening it scrolls it into view.
Step review keeps whole-step context; diff review includes the displayed substep and path,
without inventing a selected file or hunk. Archive inspection never exposes review actions;
correction acceptance and human import retain their existing confirmation boundaries.

## Motion

Interface motion is functional, not a progress claim. The workspace sea is purely
decorative and never signals agent activity. All effects respect
`prefers-reduced-motion`, as well as root-level overrides:

```css
:root {
  --motion-enabled: 1;
  --motion-duration-multiplier: 1;
  --motion-distance-multiplier: 1;
  --motion-intensity-multiplier: 1;
  --motion-loop-enabled: 1;
}
```

Set `--motion-enabled: 0` for immediate changes and `--motion-loop-enabled: 0` to
retain finite transitions without loops. The playground's reduced-motion switch
adds `data-reduced-motion="true"`; it cannot override an OS reduced-motion request.
Changing global settings stops running loops immediately. Disabling motion finishes
finite effects without delaying focus, dialog closure or permission decisions.

| Effect | Parameters and behavior |
| --- | --- |
| Buttons / focus | `--button-*`, `--focus-transition-*`: neutral color feedback, small press scale, no bounce |
| Reveal | `--reveal-*`: duration, easing, opacity, scale, clipping, direction and offsets. Menus choose up/down according to viewport space; explicit directions are available in the playground. |
| Intrinsic resize | `--resize-*`: separate expansion/collapse timing, threshold and stream throttle. Measures the intrinsic child, animates only its wrapper, retargets from the current visual size and cancels fill after completion to restore intrinsic layout. Dialogs capture discrete changes before paint, without the stream throttle or a zero-height opening. Entrance transforms do not affect measurements. No max-height animation. |
| Agent | `--agent-dot-*`, `--agent-sweep-*`: independent dot pulse and subtle text-only sweep, duration/pause/delay and intensity. The sweep gradient never paints a surface or border. |
| Workspace sea | `--workspace-waves-enabled`: decorative 12 FPS maximum loop, independent of agent status, paused when hidden/offscreen or motion is disabled. See Identity for rendering bounds. |
| Implement glow | A decorative green border highlight makes one linear revolution in 4000ms, only on the enabled Implement action. It never indicates execution/progress. Uses the shared visibility-aware loop; reduced motion leaves a static highlight. |
| Messages | `--message-*`: entrance on newly mounted live messages, not text-token updates or restored history |
| Modal / backdrop | `--modal-*`, `--backdrop-*`: native top-layer dialog with discrete paint transitions. Closing releases semantic modal state immediately, independently of exit paint. Blur defaults to zero. |
| Sidebar | `--sidebar-*`: width expansion/collapse and content fade; manual panel resizing bypasses it |
| Status | `--status-*`: small finite status replacement, no celebratory effect |
| Toast | `--toast-*`: entrance/exit, distance and lifetime; no ordinary-panel shadow |

The Implement highlight uses `--implement-glow-color` (Sane green by default),
`--implement-glow-width` (2px border thickness), `--implement-glow-opacity` (0.65),
`--implement-glow-fade` (55deg from transparent to the peak, then 55deg back to
transparent), and `--implement-glow-blur` (4px soft outer halo). Set
`--implement-glow-duration` (4000ms) for the rotation period or
`--implement-glow-enabled: 0` to keep it static. These controls are exposed in
the screen gallery's Tweak design panel with reset and CSS export.

Token names for optional effects (stream cursor, width resize, stagger and content
fade) are available for compositions that need them. The current conversation does
not add a fake streaming cursor or a smooth scroll when there is no corresponding
streaming event. Unknown-height animation skips active text selection, manual
resizing, background documents and history readers away from the latest message.
ResizeObserver watches the child rather than its animated parent to avoid feedback
loops. Every observer, timer and animation is cleaned up on component destruction.

Menus use native popovers for the top layer and recompute position after content,
viewport and scrolling changes. Keyboard behavior remains available with motion
disabled. Dialogs use native `showModal()`, not focus management implemented through
animation callbacks. Feature dialogs, Settings, Worktrees and confirmations share
intrinsic-height resizing, including nested forms, errors and asynchronously loaded
content. Native scrolling keeps oversized dialogs usable on short viewports; reduced
motion applies the final layout immediately. Switching permission policies fades in
only the details, not the stationary choices.

## Playground

Run from the repository root:

```sh
node integrations/web/frontend/tasks.mjs install
node integrations/web/frontend/tasks.mjs dev
```

Open `http://127.0.0.1:5173/__design`. The route is intentionally absent from primary
navigation. It imports the actual components above and reads token names from the
same CSS sources. It never mounts `LiveApp`, opens a daemon connection, installs a
fixture provider or reads credentials.

Controls include live component states, motion replay, per-effect switches, global
speed/distance/intensity, reduced-motion simulation, a searchable editor for every
foundation/motion token, per-token/reset-all and copyable CSS export. Overrides are
page-local, not persisted in browser storage or written into source files. Exported
CSS is an explicit proposal to apply, not a configuration change.

### Screen gallery

Open `http://127.0.0.1:5173/__screens` from the same development server, or follow
`Screen gallery` from the playground. Use `--port 8012` on the dev command if 5173
is occupied. Forty-four scenarios restore all existing regression scenes: home,
Discussion, objective and implementation planning, long Slop history, construction,
validation, review proposals, correction versions, interruption and conclusion, plus
dense Activity, permissions, questions, archives, restoration and disconnection,
plus the feature dialogs and execution states listed below.
`?screen=diff` and `?screen=diff-review` open code inspection directly, respectively
without and with the floating review. Before/after text is preserved in the fixtures.
Use the real step/version menus to inspect each snapshot and Settings to compare
collapsed/expanded connection controls. `?screen=sane-review` links to a scenario.

The gallery mounts `LiveApp` with a development-only `ScreenConnection`, never a
WebSocket. Vite's serve-only `virtual:sos-screens` exports the existing regression
fixtures from `tests/preview/gallery.py`; feature snapshots live in
`frontend/src/dev/screens.ts`. `ScreenScene.svelte` mounts the production dialogs,
including the shared attachment inspector, with the same isolated connection.
No fixture file is installed. Work, credential saves and workspace mutations report
preview-only feedback, keep drafts, and do not execute or send anything. Local
mode/model choices and MCP connection/authentication transitions are visual only.
Authorization links use the reserved `.invalid` domain, not a real service.
Never enter real credentials. Missing historical fixture
text is explicitly labelled, never read from the checkout.

### Screen review catalog

Append `?screen=ID` to `/__screens`. Dialog scenes open immediately; close all
modals before using the Screen selector. Reset screen reopens the initial state.
Nested forms use their real controls, not separate mock markup. Screenshots of
these states are generated as `build-ai/design-system-smoke/feature-*.png`.

| ID | Review |
| --- | --- |
| `permissions` | AI Check, Ask before and Danger; Change model opens API selection, then endpoint/model/masked-key fields |
| `providers` | Connected/disconnected providers; Custom provider opens its creation form; blocked saves show preview-only errors |
| `provider-auth` | Pending provider authorization and cancellation |
| `models` | Multi-provider search; selecting a row opens context-limit settings |
| `models-empty` | Empty catalog |
| `models-error` | Partial catalog failure with remaining models usable |
| `mcps` | Connection/enablement list; Connect on `local-tools` opens exact-config trust, on `private-api` opens the masked token form |
| `mcp-auth` | OAuth popup above the MCP list, with a synthetic link and cancellation |
| `resume` | Workspace groups, dates, search and last-request preview on selection |
| `btw` | Completed side conversation; select `btw-2` for running or `btw-3` for failure |
| `worktrees` | Current/opened paths, creation form and deletion confirmation; no actual workspace operations |
| `attachment-text` | Local pasted-text inspector |
| `attachment-image` | Local image inspector |
| `queue` | Pending message above the running composer; expand or restore it to the draft |
| `retry` | Retry countdown, then reconnecting state, without a network attempt |
| `compaction` | Compaction progress on the second synthesis attempt |
| `recap` | Saved Conversation Recap card |
| `wait` | Active external-operation status and animation; no command is run |
| `update-offer` | Release offer and global-interruption confirmation, with Not now focused |
| `update-progress` | Pinned-image preparation above the composer; no actual download |
| `update-ready` | Explicit reload with unsent-draft protection |
| `update-failed` | Preparation failure without stopping current instances |

`Tweak design` edits selected semantic colors, density, radius, round/paragraph
spacing, prose heading sizes and wave placement
directly on these screens, with reset and CSS export. All overrides are page-local.
The component playground retains the full token and motion editor.

`import.meta.env.DEV` removes both import branches in production. The native server
has neither endpoint. Packaging tests verify absence of gallery/fixture strings
from JavaScript and 404 responses for `/__design` and `/__screens`.

## Verification

```sh
node integrations/web/frontend/tasks.mjs check
node integrations/web/frontend/tasks.mjs build
node integrations/web/tests/split_diff.mjs
PLAYWRIGHT_BROWSERS_PATH="$PWD/build-ai/playwright" \
  build-ai/web-venv/bin/python -B integrations/web/tests/browser_design_system.py
PLAYWRIGHT_BROWSERS_PATH="$PWD/build-ai/playwright" \
  build-ai/web-venv/bin/python -B integrations/web/tests/browser_live.py
```

`browser_design_system.py` starts and stops its own Vite process. It covers shared
controls, keyboard selection/typeahead, focus restoration, modal scroll locking,
viewport collision, local fonts, global and reduced-motion behavior, interrupted
resize/reveal, token editing/reset/export, all screen scenarios, TUI marker colors,
compact activity, settings disclosure, historical versions and production exclusion.
`browser_screen_features.py` checks the feature dialogs and nested forms, empty/error
catalogs, local queue restoration and mobile modal bounds. It also checks that no
daemon or external HTTP request is made and that fixture markers are absent from
production assets.
It also verifies native pace keyboard selection, thin tabs, round spacing without
dividers, one-line diff descriptions, full-height unified and side-by-side layouts,
aligned snapshots, layout persistence, synchronized scrolling, floating review geometry,
draft retention and mobile access. The live test exercises file-scoped review
against the real daemon before explicit human validation/import.
Artifacts stay
under `build-ai/design-system-smoke/`.

`browser_live.py` exercises the real daemon workflow, responsive layout, sidebar,
Settings, model catalog, scroll preservation, reload without replay, construction,
read-only review and explicit human import. `browser_smoke.py` validates the shipped
standalone archive. Existing protocol, attachments, tree and Python tests remain
required. These checks do not claim manual screen-reader certification, cross-browser
parity, remote CI success or parity with every TUI inspection feature.
