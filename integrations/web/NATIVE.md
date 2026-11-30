# Headless preview contract

## Boundaries

`PreviewController` in `src/sos_web/controller.py` owns connection-local navigation
of the twelve existing `SessionFixture` records. It imports no Textual/Rich widget,
client, daemon or host service. There is no command executor, checkout reader,
authentication, persistence, automatic reconnection or task-status simulation.
Each connection starts fresh; opening history never grants execution or approval.

The terminal comparison remains at `/`. After a frontend build, `/native/` serves
native Discussion, Objective Plans, implementation-plan discussion and constructed
Implement inspection, including immutable versions, historical code and review.
Both use the same loopback `sos-web --port` server;
only the terminal `/ws` route creates a Textual process. `/native/ws` creates one
in-memory controller, not a process per connection or per sample session.

The native development assets come from the execution checkout's
`build-ai/web-dist`, not from an installed wheel. Build before starting/restarting
the server. If the build is absent, `/native/` explains that with HTTP 503; the
headless endpoint is still available. Vite's standalone gallery has no backend;
its production conversation components use bounded controller projections generated
at build time. The build needs the web Python environment at `build-ai/web-venv`
(or `SOS_WEB_PYTHON`) for Markdown and fixture generation.
Packaging and changing the supported root route remain deferred.

## Shared rules

- `sos_tui.presentation_diff`: immutable historical rows with `added`, `removed`
  and `context` kinds, hunk bounds/explanations and chronological ordering.
  `implementation_code` re-exports the public types/functions and adapts semantic
  kinds to the original terminal row colors, sharing document rows between hunks.
- `sos_tui.presentation_state`: progress, duration, correction presentation,
  versions, menu rows, review/validation eligibility and remembered diff positions.
  The Textual workspace/step view delegate to these functions; focus, widget
  geometry, timers, live requests and construction orchestration remain there.
- `sos_tui.presentation_changes`: shallow directory ancestry, required-neighbor
  bounds, display paths and file/hunk targets. Textual tree geometry stays local.
- `sos_web.urls`: the bounded fragment parser and atomic fixture lookup used by
  both browser hosts. `sos_web.sessions.SessionView` remains a compatibility import
  of renderer-free `view_state.SessionView`.

Web components consume semantic roles and eligibility, not terminal text, ANSI,
widget state, file paths to read, or duplicated lifecycle predicates.

## Wire format

WebSocket: `/native/ws`, with the exact local HTTP Origin and Host advertised by
`sos-web`. Missing, null, foreign and wrong-port Origins are rejected. No query
parameters, cross-origin proxy or public deployment is supported.

Python envelopes and validation live in `protocol.py`; TypeScript counterparts
are in `frontend/src/lib/protocol.ts`. JSON object keys must be unique. Request
frames are at most 8 KiB UTF-8, responses at most 2 MiB. Binary frames close with
1003; oversized frames/responses close with 1009. At most 32 native connections
are held by a host. Disconnect and server shutdown clear controllers and views.

Every envelope has `v: 1`. Requests carry an integer `id` in `0..2147483647`,
strictly increasing for each accepted envelope on that connection. Responses echo
that ID. Initial state has `id: null`, `revision: 0`. Navigation increments the
connection's `revision`; reads and unavailable execution actions do not. Revision
is a local view sequence, not an implementation version or completion event.
Clients must correlate replies and discard stale view/detail responses. A new
connection restarts IDs/revisions and fixtures, never resumes a prior socket.

```json
{"v":1,"id":1,"type":"action","action":"navigate","data":{"fragment":"#session=sane-corrections&tab=implement&version=1&step=1&substep=1&diff=2"}}
```

Successful navigation replies with
`{v, type: "state", id, revision, state, feedback}`. Unavailable execution actions
return unchanged state and explicit `Preview only` feedback. Invalid/unknown
requests return `{v, type: "error", id, revision, error}` without changing the view
or echoing private input. Unidentifiable or malformed input uses `id: null`.

| Action | Exact data fields | Effect |
| --- | --- | --- |
| `navigate` | `fragment` | Validate all URL fields before applying anything; may recreate an empty local session |
| `select_session` | `session` | Restore that fixture's saved local selection |
| `new_session` | none | Add an empty in-memory session; maximum 100 local additions |
| `select_tab` | `tab` | Discussion or available Implement |
| `select_version` | `version` | Switch the whole immutable implementation version |
| `select_item` | `step`, optional `substep` | Inspect a permitted menu row; omitted substep means overview |
| `toggle_step` | `step` | Expand/collapse a built step without executing it |
| `select_panel` | `panel` | `step`, `plan`, or an available `conclusion` |
| `select_diff` | `diff` | Select a historical zone and remember its path/hunk identity |
| `set_review` | boolean `open` | Open only the eligible first-unvalidated built step's review |
| `set_explanations` | boolean `visible` | Set local explanation visibility |
| `unavailable` | `action` | Explicitly reject send, approve, validate, cancel, continue, accept, decline, close, settings or implement |

Extra fields, including draft text, files, credentials or command arguments, are
rejected. Positions are one-based, except saved hunk IDs and row offsets, which
are zero-based. A menu row after the last substep is Human validation, not another
construction substep. Browsing that row still cannot validate anything.

## Semantic state

`state` includes synthetic session summaries, selected session identity/mode/fixed
status, the canonical fragment and local view, fixture conversation/plan records,
implementation steps/menu/progress, selected historical diff, Changes references,
review records/proposal, capabilities and explicitly disabled execution actions.
No widget is queried to assemble it. `sos_web.content` uses the existing Python
Markdown engine with raw HTML disabled. User messages and tool arguments/results
remain literal; HTTP(S) links alone are enabled, without credentials, and remote
images are never loaded. Only this projector's `html` fields enter `SafeContent`.
Objective Plans are attached using completed-turn identifiers, not proximity to a
message. `discussion_readonly` comes from the controller, not a JS lifecycle rule.

Discussion Activities and construction/validation parts carry lightweight detail
references with counts, kinds and tool names/main-command/pattern labels. They do
not include reasoning bodies, tool arguments or results until requested:

```json
{"v":1,"id":2,"type":"detail","detail":"overview/discussion/overview-activity"}
```

The response has `type: "detail"`, `detail` and projected `records` with safe
reasoning/compaction HTML or literal tool arguments/output and refusal metadata. References are
scoped to the selected fixture/version. Late references after switching are
rejected, not silently filled from current history. Fixtures are already in
memory; this is deferred projection, not daemon pagination or disk-backed loading.

Changes supplies a snapshot reference, changed files and targets, direct
root/final-directory request paths, and ancestor paths without recursively listing
neighbors. Clients request one directory explicitly:

```json
{"v":1,"id":3,"type":"directory","snapshot":"sane-corrections/version/1/step/1/sample-tree","path":"src","show_all":false}
```

The response has `type: "directory"` and a `directory` object containing snapshot,
path, direct entries and hidden-neighbor count. Compact final directories keep
five entries unless required changed files/branches exceed five. `show_all` removes
that bound only for the requested directory. Missing or stale snapshots, absolute
paths, traversal and unknown directories are rejected. Existing fixture directory
maps represent saved snapshots, never a fallback to the current checkout.

Selected historical diffs include a `syntax` reference. A request
`{v:1, id, type:"syntax", syntax:reference}` returns correlated `lines` of literal
text spans and semantic token roles. It accepts no path or source text. The
controller authorizes only a currently exposed immutable source; stale references
are rejected. Pygments' built-in Python lexer handles the fixtures, with plain-text
fallback for other filenames and no third-party plugin discovery. It lexes each complete historical side in a worker thread,
with a bounded cache shared across hunks. Plain code renders before this response;
colors do not change fonts, row heights or saved scroll offsets.

## Native Implement

`ImplementationMenu` renders Python-projected eligibility/status rows in one
scrolling plan/step/conclusion menu. `ChangesTree` reads root/final directories,
materializes required ancestors and loads other children only on explicit opening.
Show all/Compact controls shallow neighbors and directory-chain presentation,
resetting on a step/snapshot change. All files remain fixture paths, never links
to open or read the checkout. The corrections fixture includes bounded synthetic
neighbors to exercise both compact and full presentations.

`StepOverview` distinguishes constructed substeps, technical validation and human
validation. `HistoricalCode` preserves per-version/substep/hunk positions and
selectable literal rows with independent +/− signs. `ReviewPane` uses the existing
conversation/composer components; active review drafts alone receive attachments.
Correction proposals, Continue, Validate and Close report unavailability without
changing status. Cancel uses a native Escape-dismissible confirmation, still with
no execution. No fixture timer is advanced and no completion is simulated.

Keyboard handling is scoped to Implement, never the session sidebar or browser:
↑/↓ navigate the menu; ←/→ navigate diffs or the focused version selector; Enter
expands a built step or invokes its visible preview action. E toggles explanations
only outside review. PgUp/PgDn scroll the displayed content or open review.
Alt+R toggles review, `/` opens/focuses it and appends `/`, Escape closes review or
the cancellation dialog. Nonempty drafts retain editing keys, including word
navigation. Empty review arrows navigate hunks, or Accept/Decline when a proposal
is present. Native Tab remains focus traversal; all workspace shortcuts have
visible controls, and Cmd/Ctrl/browser-reserved shortcuts remain untouched.

## Browser-local drafts

`draft` is either null or `{key, label, seed}`. `seed` is deterministic sample text,
not a user draft. Discussion and planning use `<session>/discussion`; eligible
reviews use `<session>/review/<step-identity>`. The browser initializes a draft once
per key and thereafter owns all edits and attachment bytes. Switching view does
not send or save them. Old versions and non-review inspection have no review draft.
The comparison TUI retains its existing draft fields separately for compatibility.

`WorkspaceMemory` holds drafts, open disclosures, detail cache and reading positions
only for the lifetime of a page/connection. `LocalFiles` owns File objects separately:
10 files per draft, 10 MiB per file, 25 MiB across the page. Duplicate files are ignored;
folders are rejected. Only PNG/JPEG/GIF/WebP get local object-URL thumbnails. SVG/HTML
are filenames, never embedded. Removing files, disconnecting or leaving the page
revokes object URLs. No draft/file data enters WebSocket messages, URLs or storage.

Native inputs keep Enter for newlines, browser paste and native selection/copy.
Session-list arrows move focus only within the list; Enter opens the focused row.
Drawers retain composer focus on pointer activation. Reading panes restore their
per-view positions and follow growth only if the reader was already at the bottom.

View fragments use `pushState` for UI navigation and `replaceState` for canonicalizing
Back/Forward or pasted links. Correlated responses discard superseded navigation and
detail replies; invalid links restore the previous canonical fragment. Reload restores
only view state, never user drafts/files. Fixed fixture status drives the document title.
Disconnection discards local drafts/files and exposes Restart preview; no retry or
automatic reconnection occurs. Test notifications require explicit opt-in and a second
explicit test action. Nothing announces synthetic task completion automatically.

## Checks

Headless assertions: `test_presentation_core.py` (TUI), `test_controller.py` and
`test_native.py` (web). They cover renderer-free imports, compatibility adapters,
fixture defaults and isolation, invalid navigation, immutable history, deferred
details, request bounds, origin validation and cleanup. IO/execution guards reject
accidental terminal startup, daemon dependencies, commands and checkout reads.
Existing fixture, browser-bridge, diff, workspace/progress and Changes-tree tests
remain the behavior baseline. `test_content.py` checks Markdown/link safety, literal
content, turn association and lazy records. `browser_smoke.py --native` extends the
existing real-Chromium runner with DOM inputs, focus, long-history scroll, planning,
real delayed-response correlation and `native_browser_features` in `browser_features.py`.
Artifacts stay in `build-ai/native-discussion-smoke`. `gallery_smoke.py` exercises
the same components without a backend. Notification permission branches use an
explicit API double because macOS headless Chromium is inconsistent; OS delivery
remains unverified. `test_implementation_content.py`, the syntax transport test,
`native_tree.mjs` and `browser_implementation.py` cover the Implement projections,
directory structure, code, review and contextual interaction. Browser measurements
are representative smoke timings, not statistical benchmarks. Root packaging and
human validation remain separate from this technical fixture coverage.
