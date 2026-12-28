# SOS web integration

The browser application starts connected to the **shared local `sosd`**, without running
Textual or a terminal subprocess. `/daemon` can switch an idle tab to a remote daemon.
Send, permissions, construction, review and human
validation have real effects. The daemon owns modes, permissions, execution phases,
session persistence and historical snapshots.

There is no demo mode, gallery, fixture endpoint or synthetic session fallback in
the product. `/preview/`, `/gallery/` and `/native/ws` return 404; `--preview` is not
a launcher option. Deterministic data lives in regression tests and the source-only
development gallery, outside the installed package.

## Launch the distribution

From the project you want to work on:

```sh
sos web
```

SOS starts at the first available loopback port from 8000 to 8099. An explicit
`--port PORT` requires that exact port and fails if it is in use. Once its own
web app is responding, SOS prints the URL and opens the default browser from
an interactive terminal. Use `--no-open` to open the printed URL yourself.

Plain `sos` still launches the Textual interface without requiring Docker.
`sos web` requires a running local Docker engine
(Docker Desktop, OrbStack or Docker Engine), and starts one container from
`ghcr.io/limpiddorg/sos-web`, pinned to the release's multiarchitecture digest.
The image contains the Svelte assets and a native C++ server/proxy, not Python,
Node or a second daemon. The standalone host archive contains the native relay
and matching `sosd`; Python, Node and npm installations are not required.

Use `--socket PATH` to select a Unix socket (default `/tmp/sosd.sock`) and
`--workspace PATH` to select the launch workspace (default current directory).
Run from the repository root when working in Git: the daemon's snapshot root
must be inside its authorized workspace. Ctrl+C stops this launch's container and
host relay, not the shared daemon or any TUI. Do not mount the checkout, provider
credentials or Docker socket into the web container.

The container connects over mutually authenticated TLS to a small native relay
on the host, which connects to the Unix socket. Linux and macOS use this same
path. The relay uses the same startup lock as the TUI to join or start the shared
daemon. An existing daemon is never replaced, killed or switched to remote mode.
An incompatible protocol fails explicitly. Only a loopback browser URL is
supported; use the advertised origin rather than `localhost`. The host relay has
an authenticated ephemeral network listener reachable from Docker, not a public
web endpoint. See [NATIVE.md](NATIVE.md) for credential and lifetime boundaries.

## Build and visual testing

From the repository root, with the native build prerequisites and a local Docker
engine:

| Command | What it starts |
| --- | --- |
| `make web up` | Build and start the web app with the shared local daemon. |
| `make daemon web` | Same local app, with trust and routing for the running Compose test daemon (`make daemon up`). |
| `make chart web` | Same local app, with trust and routing for daemons in the running kind test cluster (`make chart up`). |
| `make web down` | Stop the web app started by any of these commands, without stopping a shared daemon or either remote stack. |

Open the printed loopback URL. A new tab starts in Local in all three cases.
To test Remote, use `/daemon` and enter the Compose URL and token printed by
`make daemon up`, or the exact worker URL and token issued by the chart portal.
The container uses the test stack's Docker network while preserving the original
TLS server name. Only the public test certificate is copied into the container's
read-only launch mount, and it is trusted only for the corresponding test endpoint.
No browser trust change is needed for the web app itself. Stop the app before
launching it with a different trust configuration. Set `SOS_WEB_PORT` to choose
an exact web port, or `SOS_WEB_SOCKET` for a separate local daemon socket.
Logs are in `build-ai/web-dev/launcher.log`.

### Manual build

The complete distribution is built through CMake. Prerequisites are documented in
[CONTRIBUTING.md](../../CONTRIBUTING.md); packaging additionally needs uv,
Node 22.12+ (24 recommended) and npm. From the repository root:

```sh
cmake -S . -B build-ai -DSOS_BUILD_TEXTUAL=ON \
  -DSOS_TUI_BIN_DIR="$PWD/build-ai/tui/bin" \
  -DSOS_TUI_INSTALL_DIR="$PWD/build-ai/tui/installed"
cmake --build build-ai --target build-tui --parallel 4
docker build -f integrations/web/Dockerfile -t sos-web:local .
build-ai/tui/dist/sos/sos web --image sos-web:local --port 8000
```

This launches the actual packaged application for visual testing. It uses real
sessions and credentials in the established XDG stores, not the isolated test
stores. It can execute real work. The archive is
`build-ai/tui/dist/sos-<OS>-<architecture>.tar.gz`; retain the entire extracted
`sos/` directory when sharing it. Technical checks do not replace human acceptance.

For source development and checks:

```sh
export UV_CACHE_DIR="$PWD/build-ai/uv-cache"
export UV_PROJECT_ENVIRONMENT="$PWD/build-ai/web-venv"
export PYTHONDONTWRITEBYTECODE=1
uv sync --project integrations/web --locked --group test
node integrations/web/frontend/tasks.mjs install
node integrations/web/frontend/tasks.mjs check
node integrations/web/frontend/tasks.mjs build
cmake --build build-ai --target sos-web-native --parallel 4
SOS_WEB_NATIVE="$PWD/build-ai/bin/sos-web-native" build-ai/web-venv/bin/sos web --image sos-web:local
```

`sos-web` is an equivalent entry point. Both launchers exec the native helper;
Python does not remain as a web server or supervisor. A source launch requires
an already-running daemon unless a bundled daemon is installed with the TUI.
`SOS_BUILD_DIR` selects the output root for frontend tasks. Python wheels contain
the dispatch code, not the native helper, daemon or image; use the standalone
archive for distribution. Development builds require `--image`; only published
archives select a GHCR digest automatically. Rebuild the local image after frontend
or native server changes. Docker context selection must refer to a local engine.

The web foundations, component contracts and motion controls are documented in
[DESIGN_SYSTEM.md](DESIGN_SYSTEM.md). For the development-only interactive
playground, run `node integrations/web/frontend/tasks.mjs dev` and open
`http://127.0.0.1:5173/__design`. It uses production components without connecting
to the daemon and is excluded from distributed assets and routes. The companion
`/__screens` gallery restores 44 synthetic workflow scenes with the current app
components, including settings, activity, review, historical versions and failure
states. `Tweak design` provides page-local token overrides, reset and CSS export.
`?screen=diff` opens historical code directly; `?screen=diff-review` adds the
resizable review panel beside inspection. Both use the same components as real sessions.
No gallery action reaches the daemon. If 5173 is occupied, run the dev command with
`--port 8012` and open `http://127.0.0.1:8012/__screens` instead. The
[screen review catalog](DESIGN_SYSTEM.md#screen-review-catalog) lists direct links
to the settings dialogs, authentication, sessions, attachments and execution states.
Close the current modal before changing scenes; Reset screen restores its initial
state. Never enter real credentials in a fixture.

## Live workflows

- With `flow_sharing`, open a saved flow and choose **Export** → **Copy**. In **Flows** on web or mobile, choose **Import** and paste the string. Each import creates an independent version 1 without starting tasks. The string contains instructions and settings, not job history or credentials. It is not encrypted. Review instructions before sharing or running a flow.
- A new flow starts with **Input** and **New agent** disconnected. Choose **Add node**, then **Input** or **Agent** to create a disconnected node and open **Node settings**. Closing the menu without choosing creates nothing. The type is fixed. An input sends tasks through a single **Output** and has no incoming links or jobs.
- With `flow_model_selection`, choose a model in **Node settings** for every agent linked directly to an **Input** or receiving results from agents with different providers or models. Otherwise **Same as input node** follows the upstream model. You can override it or use **Reset** to inherit again. Thinking still defaults to **Inherit from task**. **Save flow** applies model changes to new jobs, without changing your chat or defaults. A job shows its own session's model and thinking level below the messages, even after the flow is edited.
- In **Switch** settings, select a model to choose a supported **Thinking** level or keep **Inherit from task**. The level applies only to the Switch evaluation, not to the jobs it triggers.
- Choose **Output**, **Success** or **Failure**, then a highlighted agent input to connect it. Repeat to disconnect. One output can feed several agents. Each task starts each agent directly connected to any input once. Keep at least one such link. Older flows show an input connected to their original starting agents. A loop starts a fresh job each time it matches, without a limit.
- A gray buoy marks each running agent and replaces the sidebar icon for each active flow. One buoy appears beside **Flows** while any flow is running, regardless of notification settings. **Show activity while running** also shows activity in the open flow's header. Outcome flags show execution status independently of notifications.
- Choose **Running**, **Success** and **Failure** separately under **Push notifications** for [phone alerts](../mobile/PUSH_NOTIFICATIONS.md#flow-results) and **Receive in Inbox** for unread events. A running entry gives way to the result only if that outcome is selected.
- **Inbox** stays visible, with a yellow anchor for unread agent events and a hand for pending decisions. Opening Inbox does not acknowledge results. Click a row to open its session, or use **Clear** or a swipe to acknowledge one result. **Clear all** covers current results across all flows, not later arrivals.
- The hand also marks the validation node in the graph. Reading a validation or disabling **Push notifications** does not dismiss it. **Reject** or **Approve** directly in the row without switching conversations, or open the session to discuss first. Clearing never dismisses a pending decision.
- For a job opened from **Inbox**, **Back to Inbox** returns without deciding. **Approve** and **Reject** return there as soon as the daemon confirms the decision. A failed decision leaves the job open for retry. Even after the last notification, use **Back to chat** or **Back to flow** in the Inbox to return to the original screen.
- In **Node settings**, **When to trigger** starts with OR and one result from any connected agent. Compatible results accumulate across tasks and versions for the same receiving agent and task provider. Saving rechecks pending results immediately and drops only deliveries whose links no longer apply. Lowering a count can start a job right away. Use the operator between neighbors to change the whole level or **Group both** to give a pair its own operator. Connecting both ports lets you count **Success**, **Failure** or **Either**. Existing policies are kept unless you explicitly replace them.
- Drag a condition by the six dots to reorder it. At a bracket boundary, move sideways to choose whether the insertion line is inside or outside the group. Escape cancels the move. Ordering conditions does not reorder graph connections.
- When two or more conditions remain, use the trash button to remove one without disconnecting its source. Its results still join the batch. Use **Add condition** (+) to restore a connected output at the end of the outer group with a count of one. Each connected Switch output is a separate choice.
- With `flow_timers`, choose **Add condition** (+) then **Timer**. Select **1 min**, **5 min**, **15 min**, **1 hour** or **Custom…** for a positive whole number of seconds. Each timer starts with the first result in its batch. You can keep a timer as the only condition. OR with a timer limits how long to wait for other results; AND with a timer sets a minimum delay. **Jobs** shows the time remaining, target duration and daemon-reported status.
- Select an agent to inspect each batch under **Jobs**. **Trigger now** sends an incomplete batch after confirmation. Both automatic and manual launches send all pending results in that batch, including verdicts that did not advance a counter, then start fresh counters.
- The flow header shows the current version. In **Build #2 · Flow v1**, `#2` is the agent's job number and `v1` is the flow version when the job was queued. Editing the flow does not change it for existing jobs.
- Opening or switching flows selects the first **Input**. **Tasks** counts tasks and shows their associated jobs. Select any input to return to the tasks and use **Add task**. Saving a flow or adding a task returns to the first input.
- Select a task to browse its jobs, starting at the latest step. Jobs triggered together appear one above the other. Select a job to open its conversation. The task row shows activity and the job count, not an overall verdict.
- Select an agent to see its **Jobs** count and waiting results. Open a job and choose **Triggers** to see which jobs triggered it and which jobs it triggered.
- **Jobs** opens on **Running** for agents and Switches, or **Awaiting decision** for human validation, including during a chat. Filter by **Success** or **Failure**, **Approved** or **Rejected**, or by Switch condition. A job appears under every condition it satisfied. **All** includes queued, cancelled and errored jobs, evaluations without matches and results for removed conditions.
- In an agent or **Switch** job, expand **Previous context** above **SOS · New work** to read earlier results and human decisions in completion order. Shared results appear once. The task and the job’s own result stay visible when the context is collapsed.
- In a finished **Switch** job, send a correction with **Re-evaluate Switch**. The same job checks all original conditions again, even after no matches or earlier routing. Each evaluation keeps its reasons and triggers only its own matches. No upstream jobs restart. Older daemons show results only.
- In **Human validation** node settings, **Enable** is checked by default. Uncheck it to route new matching results through the **Approved** output immediately, without a session or notification. Jobs show **Automatic success**. Pending decisions and the arrival notification preference are preserved.
- Open a **Human validation** job to read the latest **Model Output**. Expand **Previous context** for the original task, earlier outputs and previous decisions. Ask questions or explicitly request changes with the send arrow or Enter. Only a decision continues the flow. Both branches receive the full discussion and any validation changes.
- While the validator replies, its Inbox entry, hand and decision buttons disappear. They return when the validator is waiting for you again. You can still open the discussion from **Jobs**.
- With `flow_decision_text`, typing a note changes **Reject** and **Approve** to **Send and refuse** and **Send and Accept**. These buttons include the note in the decision without asking the validator for a reply. The note stays at the end of the job's discussion when you reopen it. A failed decision keeps your draft. Direct Inbox decisions never include a draft.
- Choose **Select** beside the **Jobs** total to mark eligible jobs in the active tab without opening their conversations. **Cancel** or changing tabs clears the selection. Use the trash icon to review and confirm removal of the jobs and their waiting results. Tasks and conversation history are kept.
- In the **Flows** list, use the trash icon beside a flow to confirm deletion of the entire flow, its jobs, tasks and pending triggers. Conversations are kept. Deletion is unavailable while jobs are queued, running or awaiting human validation.
- With `flow_retention`, open **Retention** beside **Flows**. **Delete older than** permanently removes inactive job conversations after confirmation, including previously removed jobs. The threshold is based on last activity across all persistent flows on this daemon. **Delete automatically older than** has a separate duration and **Save**. It defaults to off and checks at each job launch, not when saved. Active and required histories, tasks, Discussions, independent forks and one-off flows are kept.
- On daemons advertising `flow_message_queue`, enter literal text in a running agent's view to add it to the shared **Pending message**. Choose **Restore pending draft** to recall it before the agent takes it. If the job finishes first, the text stays a draft and never starts another turn.
- Open the original agent job after a failure or technical error and send a message to continue with the same agent, history and workspace. For a technical error, **Resume** above the last Activity sends `Resume` for you. The message field works even without an Activity. Agent results already used or queued downstream cannot be resumed. **Fork to chat** remains independent.
- **Sessions** starts with **New session** and, when supported, the **New temporary chat** icon. Below them are the three most recent unpinned sessions plus any that are working or have an unseen completion. Extra rows stay for ten minutes after the last signal clears or the session is opened, whichever comes later. They fade out before the gap closes. **More** opens **All sessions** in one list, including pins, newest user message first. Search by title or workspace, or filter by tag without changing that order. Only nearby rows are rendered. Click a row to close the dialog and open the conversation.
- Opening a conversation from **More** selects it in the sidebar while the buoy replaces the previous history. It stays visible while selected, without changing its pin or sort order. If opening fails, the sidebar returns to the attached conversation.
- The three dots next to **Sessions** or **Search sessions** offer **Filter by tag** and **Select**. Pick a suggestion or enter an existing tag with Space or Enter. All active tags must match. Select rows across both lists without opening them; the count includes selections hidden by search. Use the blue tag above the list to add tags without replacing existing ones, or the red trash icon to confirm permanent deletion. If an edit fails, only unfinished conversations remain selected.
- Pull down at the top of **Pinned sessions** or **Sessions** and release to refresh saved sessions. Returning to the app also checks for changes. The browser keeps the list in page memory and checks its version on refresh or reconnect. A fresh page or changed catalog loads the full metadata list so search and pins still cover every conversation.
- Pin a conversation to move it to **Pinned sessions** above **Sessions** in the sidebar. Click its filled pin to move it back. Each group is ordered by the most recent user message. **Pinned sessions** is hidden when empty. Pinning does not move rows in **More**. Pins and tags are shared across clients of the same daemon. Existing browser pins are imported unless the daemon already has a pin or unpin saved. The three-dot menu offers Rename, Tags and Delete, with confirmation before deletion.
- Resume real sessions from single-line Recents, Resume session or `/resume`, with workspace grouping, last-activity dates, search and a read-only last-request preview. The collapsed sidebar keeps only icons; the active session title appears in a padded pill above the workspace. History windows load at scroll boundaries, preserving the visible message across overlapping pages. Create a session on the first accepted message and select Sane/Slop.
- Start from a quiet mode-specific home line and bottom composer over a restrained animated ASCII sea. Enter sends; Shift+Enter inserts a newline. During execution, the send control becomes Cancel. The colored text-only Sane/Slop button is the toggle, with Click/Enter/Space support; it waits for daemon acknowledgement before updating. Mode changes stay disabled during execution and Implement.
- Use `+` → **Attach image** for PNG/JPEG/WebP images or **Attach file** for UTF-8 text documents. The browser and device decide whether to offer the camera or photo library. File drop and clipboard image paste also work. Large pasted text folds into an inspectable attachment without interpreting its leading slash as a command. Attachment details show local text or image bytes before sending. In the attached Discussion, user images load from the saved message, not a local filename or remote URL. Rejected drafts and files remain editable; acknowledgement never clears subsequent typing.
- Choose **Annotate** in an image viewer or on a draft image. Draw with a mouse, pen or finger. **Undo** and **Redo** apply to strokes (Ctrl/Cmd+Z and Ctrl/Cmd+Shift+Z). **Add to message** places a PNG in the draft without sending, replacing only the selected attachment if present. **Edit annotation** reopens the original with its strokes while the draft is in memory. **Cancel** or Escape discards only unsaved changes. Live desktop frames remain view-only.
- After sending an idle Discussion message, the sender can select **Undo** beside it for up to five seconds, even after a quick reply. Confirmation restores the original text and attachments ahead of pending input and any newer draft. This is separate from navigating saved turns.
- During generation, Enter queues one follow-up with the daemon. Further submissions merge text and attachments within the usual limits. Switching chats or reconnecting leaves it with the original session. The follow-up appears in chat when integrated into the running turn. While pending it can be recalled with **Restore pending draft**, and failure or cancellation restores it. Unsubmitted drafts remain local. Older daemons and manual summaries use a local queue.
- Live waits show the requested status immediately. After ten seconds a running Bash command shows the same animation with its short command name. If a follow-up moves a command into the background, its status continues until completion.
- Discussion and Planning keep separate text, attachments and pending drafts in page memory per session. A Discussion preview stays read-only and shows the chosen history even when plan generation ends; returning to Planning restores only its own draft. Acknowledgements and file reads update their originating composer, never another session's draft.
- The composer centers the latest provider context and effective limit above the draft, with the percentage in bold, such as 171 658 / 280 000 **[61%]**. Click the counts or percentage to edit the current model's context limit directly. The display follows daemon updates, not local draft length or cumulative token totals; unavailable measurements use `-`. The mode switch sits beside the attachment button at the bottom left. The workspace below the composer shortens in the middle when needed. Its tooltip keeps the full path.
- Undo/redo icons beside the workspace path navigate the attached idle principal through the existing daemon snapshots, including supported file changes, without invoking the model or replaying tools. They are unavailable during execution, recap, restoration or an active BTW branch, and hidden in Implement. A nonempty draft or attachments require confirmation before replacement; conflicts leave them and unrelated files intact. The daemon remains authoritative about available turns.
- The book in the conversation header shows the model's memory access. Choose **Off**, **Read only** or **Read & Write** for this conversation and as the default for new chats. **Manage memories** opens **Settings → Memory**. View, edit or confirm deletion of shared entries even while access is Off. **Global** applies across workspaces. **Repository** includes every worktree of the current repository. Changes do not rewrite conversation history.
- Open Settings from the sidebar for General, Permissions, Memory and Providers. Expand a provider card to manage its connection, or add an OpenAI-compatible provider with Chat Completions or Responses. Model and reasoning selection stay in the composer and `/model`. Escape, the close control or a backdrop click closes Settings without losing the chat draft; unsent keys are cleared on collapse, tab change and close. Credentials stay in the daemon's established XDG store, never browser storage or conversation messages.
- The composer combines the model and thinking level in one control. Its popover shows the provider, a shortcut to provider settings and the model's available reasoning levels. Click the model name for the full searchable catalog grouped by provider in daemon order. The active model is checked when present, selection waits for acknowledgement, and catalog failures remain visible. On small screens the catalog replaces the popover contents until selection or Escape.
- `/connect` manages built-in API/browser/device authentication and custom provider creation, selection and deletion. `/model` opens the complete searchable multi-provider catalog and context-limit input. Catalog errors leave successful providers usable; closing a loading picker cancels discovery. Selecting a provider explicitly confirms cancellation and a new conversation; selecting a model preserves the current conversation and applies on the next provider call.
- `/permissions` offers Ask before, AI Check and Danger independently of Sane/Slop. AI Check edits threshold, API, full endpoint, model and masked key as one draft, applied only after Save acknowledgement. Closing discards temporary keys; key reuse is restricted to the same API and endpoint. `/mcps` manages connection and enablement independently, chaining exact-configuration approval, masked token or OAuth and connection. Configuration editing remains file-based. OAuth links are validated, cancellation drains the journey, and reload can resume an existing authorization without restarting it.
- `/btw` starts or continues read-only side conversations, with independent status and saved histories anchored in the principal transcript. `/compact` shows synthesis progress without continuing the task. `/recap` creates a dedicated Conversation Recap card; five continuous idle minutes can request one automatically, at most once per idle period, never when persisted history already ends with a recap.
- Inspect lazy historical Activity and explicitly approve/revoke an exact refused action. Successful historical reads do not load file contents to recover display labels.
- A Hashline `edit` counts as one Activity step and one approval target. Each file has its own drawer showing the recorded diff, or just the operation for an empty file or a move without text changes. A move uses its destination in the title and shows both paths in the details. Open any drawer to load the batch once from history. Older `edit` and `apply_patch` results remain readable.
- Expand a ranged `read` to inspect the saved sections with their original line ranges. Ordinary reads stay compact. Activity and permissions use daemon-provided file labels, changes and search results, not the model's edit instructions or version headers.
- Screenshots explicitly shared from an agent desktop appear below Activity. Select the preview to zoom, pan or download the saved PNG, even after the desktop stops. Other desktop captures stay out of chat.
- When the agent has a live desktop, select **Desktop is open** at the end of the chat to watch it in a resizable panel or full screen. In a live subsession's **Read** view, this shows only that child's desktop. The viewer is read-only in both modes. Closing it stops fetching frames without interrupting the agent. Live frames are not added to chat or history.
- Answer current permissions and questions; cancellation is explicit. Approval never grants an execution phase or overrides Sane.
- Bash prompts temporarily replace the composer without overwriting the draft. They show the command template and directory, then one input at a time, masked when requested. Enter confirms each input; Escape cancels without sending values. Reload restores only the pending prompt, with empty inputs. Replies are not chat messages or browser-stored drafts; a command that prints an input can still expose it in its output.
- On a completed Slop reply with saved changes, select **Explain changes** beside its metadata. When the buoy disappears, expand the disclosure to read the explanation. It uses saved turn evidence, not the current workspace, and never enters the chat.
- **Implement** starts from the displayed Objective plan with **Auto plan** and **Everything** by default. The adjacent settings button lets you save **Review plan first** or **Step by step** in this browser. You still validate each step before import. The enabled Implement button has a subtle green perimeter glow with a four-second cycle; its color, thickness, opacity, fade zone and blur are adjustable in the development gallery. Discussion/Implement use thin tabs. Start, interrupt and resume construction, inspect preserved patches and full historical files, browse automatically loaded saved versions and request historical directory children.
- Open a changed file with an always-visible one-line description above a full-height code area; use the labelled chevron to expand/collapse the full explanation. Toggle Unified / Side by side; the latter aligns historical Before and After files with line numbers and synchronized scrolling. Syntax highlighting runs in a bounded worker over the complete captured source, retaining multiline lexical context and falling back to plain text. File/hunk selections and scroll positions stay in page memory per version/substep. Archives remain read-only.
- Changes stays open below the step navigation, in monospace with its own scroll area. Changed-file folders open automatically; clicking a file inspects its preserved diff without stealing step or review-draft focus. Neighbor listings come only from the selected historical tree, never the checkout. Other directories load on expansion; Show all / Compact controls neighbor density without hiding required changes.
- Open read-only review from the icon at the top right of the Implement header, or press Tab. The same control stays available in the overview, diff and Human validation of the first built, unvalidated step. The panel sits beside inspection, or below the code on narrow screens with enough height. Expand/Restore changes its size. Diff questions include the selected file and hunk; otherwise the question covers the whole step. Accepting a correction starts a new version, not an import. Declining keeps the current result.
- Clicking a built step expands/collapses it without validating; clicking active construction only inspects it. Substep review indicators remain available during a review response, but final validation waits. Technical completion does not import changes. Only confirming **Validate step** imports changes, collapses the step and selects the next summary; a conflict leaves the selection intact. After final validation, Conclusion offers Finish implementation, using the same close-and-archive path as returning to Discussion. Closing failures keep the conclusion available for retry; archives never offer this action.
- Step review and revised-plan discussion keep separate histories and show their own running, failed or interrupted status, including after reconnect. Send stays unavailable until the response ends, while the next draft remains editable. Review drafts stay in page memory per session, step and discussion purpose, so closing the panel or switching Discussion/Implement does not discard them. Reload still discards unsent data.
- A failed revision acceptance retains its revised-plan discussion and draft, with an explicit, confirmed retry of acceptance. It never reopens an already accepted planning workspace or automatically retries construction. Prepared revisions cannot be declined or receive another review message until acceptance succeeds.

## Keyboard

The compact bottom help line follows the workspace, focused control, suggestions
and open dialog/menu. Settings → General → Show keyboard shortcuts toggles the
line for the open page without disabling shortcuts or storing drafts/preferences.
Native controls keep their own activation and focus behavior.

| Context | Keys | Action |
| --- | --- | --- |
| Discussion composer | Enter / Shift+Enter or Ctrl+J | Send / newline; IME composition never sends |
| Idle Discussion composer | Tab | Toggle Sane/Slop after daemon acknowledgement |
| Command suggestions | Tab / Shift+Tab / ↑ / ↓ | Choose a suggestion; Enter inserts it, Escape dismisses it |
| Workspace image viewer | + / −, arrows, 0, Escape | Zoom, pan, fit the image, close the viewer |
| Implement navigation or content, review composer | Tab | Open/close eligible review, retaining the draft; otherwise keep native focus navigation |
| Implement | ↑ / ↓, Ctrl+↑ / ↓ | Inspect plan, steps, expanded substeps, human validation and conclusion |
| Implement | ← / → | Browse recorded files/hunks; with a nonempty review draft, use Ctrl+← / → instead |
| Review proposal | ← / → | Select Accept/Decline, never navigate a diff; text editing remains native |
| Step menu | Enter | Expand/collapse a built step, toggle a substep review indicator, or confirm human validation; active construction offers confirmed Cancel or Continue after interruption |
| Version selector | ← / → | Browse saved read-only versions and Current |
| Discussion / Implement | PgUp / PgDn | Scroll the displayed history, plan, step, conclusion or code; open review targets its thread |
| Running Discussion / review | Escape | Confirm construction cancellation / cancel the review response, without submitting the draft |
| Permission / question | Arrows / Enter | Focus a choice / activate it; Escape denies/cancels |
| Menus / dialogs | Arrows, Tab, Enter, Escape | Native control navigation, activation and closing; confirmation action rows support ← / → |
| Connected integration | Ctrl+Q | Confirm disconnecting this integration, if the browser/OS delivers the key; does not quit the shared daemon |

Shift+Tab retains ordinary backward focus navigation outside suggestions, including
from review. Tab in menus, selectors, tab bars and Settings retains normal focus
navigation. Ctrl+C remains Copy; Ctrl+T stays with the browser (use the
reasoning button). Ctrl+G external editing and F2 daemon selection are not mapped.
Diff explanations have no `E` shortcut or hide action. Version labels are embedded at build time with `SOS_VERSION`,
defaulting to `dev`. Stable packaged update offers remain gated as described below;
`$EDITOR` remains unavailable in the browser.

`/connect`, `/model`, `/permissions` and `/mcps` remain available during generation
and review. `/new` and `/resume` use session controls outside review.
`/worktree` lists, creates, selects and deletes worktrees
through the shared daemon. Mutations require Slop and no active Implement;
deletion confirms the branch/path and never forces dirty or occupied removal.
Switching preserves the conversation, including an empty session created before
the first message. Configuration remains inherited from the original workspace.

`/undo` and `/redo` restore recorded turns and files without invoking the model or
replaying tools. The browser waits for the complete navigation transfer before
replacing history. Undo restores literal text and captured images to the draft,
never reinterpreting a restored slash command; redo clears it. Toolbar navigation
confirms replacement even if the draft looks like a command. File conflicts preserve
the current history and draft. An incomplete transfer
or navigation timeout requires reconnecting to inspect the actual saved state.

Advertised skills support leading chains of up to six invocations with shared raw
input. Completion works at the cursor without replacing surrounding prose. Skill
metadata, literal argument hints, argument descriptions, scripts, references and
assets are inspectable without executing them. Native names remain reserved.
`>` suggests quotations from the loaded conversation. In idle Discussion, `/daemon`
selects Local or Remote. For Remote, enter the `wss://host[:port]/sos` endpoint and
the bearer token in the masked field. The web server validates the certificate and
hostname and connects before replacing the tab's integration. The token stays in
server memory, not browser storage. This selector does not persist named profiles.
The remote daemon controls its workspace and owns its sessions. Other tabs keep
their existing daemon.

Attachments are limited to eight files, 80 kB total uploaded text, and 5 MiB per
image/10 MiB total images. The final message including document labels must fit
the daemon's 100 kB text limit; nothing is silently truncated. PDF, Office and
other binary documents are rejected explicitly. Browser and
OS-reserved keys are not overridden. Host update control accepts only a displayed
offer identity, never arbitrary browser commands. Passing automation does not
establish full feature parity or visual acceptance.

## Updates

The sidebar shows the current version and, when available, a newer stable
release. This text is informational only. Stable packaged launches check the same
release backend as Textual once in the background. Managed pages use the portal's
cached release lookup. Development builds and explicit `--image` overrides do not
check for releases.

Web installation offers remain disabled until the public installer serves
`SOS_WEB_UPDATE_PROTOCOL=1` and a real shipped-bundle upgrade has been verified.
This does not disable Textual updates. When enabled, the host package version is
authoritative. `Review update` opens a confirmation
with `Not now` initially focused, warning that SOS instances and running work will
stop. Preparation downloads and verifies the archive, checks its version and pulls
the immutable image named by its `WEB_IMAGE` before interrupting applications.

The host runs the existing installer independently of the browser and daemon. It
coordinates web-launcher shutdown, blocks old daemon startup during activation,
and restarts only the initiating web launch on the same port, workspace and socket.
Preparation failure leaves current applications running; failed installation
does not switch the launcher. Previous application files are retained.

Progress appears in a neutral box above the composer. After restart, choose
`Reload interface`; unsent drafts and images require a discard confirmation.
The new interface reattaches the recorded conversation, never resumes generation
or replays an action. Only offer/version/session return metadata is kept in
sessionStorage, never drafts. Logs and operation state survive launch cleanup in
`$XDG_STATE_HOME/sos/updates/launch-*/`. If the server cannot return, inspect
`update.log` there and restart manually. Updates are not retried automatically.

## Lifetime and safety

`/sos` carries protocol-7 JSON. The bridge owns one persistent Unix integration
per browser-tab ID. The tab ID and its last attached session ID live in sessionStorage;
drafts and image bytes remain in page memory. Reload warns about unsent drafts/images
and restores accepted history. A network disconnect without a page reload retains
the draft for inspection.

Returning to a tab checks the connection and retries immediately if a reconnect
is pending. If the bridge retained the session, it restores the conversation and
live state itself, using `session.attach` for pending follow-ups. Otherwise, even
after a full reload, the visible tab automatically requests `session.attach` for
the same conversation. If the daemon confirms that the conversation no longer
exists, only that tab forgets it and opens **New session**. A failed connection or
history read keeps the target for retry. Initial connections and offline
conversation switches use the centered dialog. In an already loaded conversation,
a small `Reconnecting…` buoy appears above the composer after 500 ms. You can keep
reading, editing and copying the draft, but sending waits for a complete snapshot
and requires a fresh submit.
If recovery fails, click `Connection lost` for retry options or return to the draft.
With reduced motion or on failure, the buoy stays on its first frame.
The standalone app also offers `Select or add a daemon`. In the portal, `Retry`
returns to sign-in if the portal reports an expired session. No disconnected
mutation is replayed.
If the daemon/server itself was lost, inspect the saved session before retrying an
unacknowledged request: its outcome may be unknown.

Only one browser socket may control a tab integration. A duplicate tab ID is
rejected rather than stealing it. Independent tabs and terminals can open the same
conversation from the sidebar or `/resume`. They see messages, Activity and the
pending follow-up live. After a send or queue submission, other connections see a
10-second countdown and can keep editing their own drafts. The sender can submit
again, restarting the countdown. Reloading a tab does not restart the timer.

**Ctrl+Q** offers to close just this integration. Server shutdown closes all
its integrations but never kills the shared daemon process. Leaving a connected
page asks for native confirmation, then requests release: the server keeps the
integration for a 10-second grace period so a reload of the same tab resumes it,
otherwise it is released. Accepted turns continue on the daemon.
The managed portal uses this grace period even for
unexpected socket loss. Without the portal, a socket loss or crash without that
unload notification retains the integration until explicit release or server
shutdown, with a limit of 32 retained integrations.

Origin and Host are checked before WebSocket upgrade or daemon connection. CSP
disallows model HTML scripts, external scripts, framing and evaluation. External
links are HTTP(S)-only. Remote images, code samples and bare filenames do not
trigger file or network reads.

In both `sos web` and the managed portal, `[Preview](build-ai/wake.gif)` and
`![Preview](build-ai/wake.gif)` in live assistant replies show the **current**
workspace image near the viewport. Use `%20` or angle brackets for spaces.
Consecutive images form a stack with the first on top; each exposed card
opens its own position in the turn. Click, tap or press Enter to reuse the
preview bytes in the viewer. A failed preview keeps its caption and can be
retried by opening it. The resizable viewer opens beside the conversation or
fills the screen on narrow layouts. Scroll over the image to zoom, drag to pan,
or click another image to replace it. Download saves the displayed bytes. The
viewer supports PNG, JPEG, GIF, WebP, AVIF and SVG up to 10 MiB each. SVG
is shown only as an image. Document links still load only on selection.

Relative MP4 and WebM links such as `[Recording](demo-bureau-sos.mp4)` show a
Play control, frame and duration when available. Only visible posters request
data, one at a time, up to three 512 KiB reads each. Nothing plays automatically
in chat. Activate Play to stream in the viewer (10 MiB limit). Use the native
timeline, sound and fullscreen controls, **+10 s** and playback speed. File arrows
stay within the turn, including images and shared screenshots. Moving to a
different file or session or closing the viewer stops playback. A recording is a
workspace file, independent of the live desktop. Streaming requires service
workers and browser codec support. If playback fails, use **Download** when
available. External video URLs stay ordinary links.

Relative links such as `[Report](report.pdf)`, `[Demo](demo.html)`, `[Guide](README.md)`
and `[Source](src/main.cpp)` use the same viewer and transfer limit. PDFs have
page navigation in the viewer header. Markdown uses the chat renderer, including
task lists, tables and copyable code blocks. Source and plain text have line numbers.
UTF-8 Markdown and source previews are limited to 1 MiB. Self-contained HTML can
run inline JavaScript in a separate sandbox, not in the application. External
scripts, requests and relative assets are not supported.

Outside the portal, Ctrl/Cmd-click opens a file in a new tab. Unsupported relative
file links still open in a new tab or download. In a separate tab, text (including HTML) stays inert.
The same-origin file URL expires on reconnect. The portal does not expose file URLs.
No checkout mount is needed. Absolute paths, parent traversal, symbolic links and
special files are rejected. Frozen Discussion and historical Implement views never
read workspace links. All assets are local.
The web server connects to the configured remote daemon; portal/OIDC and Kubernetes
relays are outside this package. [NATIVE.md](NATIVE.md) documents transport and history bounds.

## Verification

All generated assets, environments, caches, test stores and screenshots stay
under `build-ai/`. Protocol tests exercise actual C++ TLS/Unix transports against
a controlled Unix peer. The end-to-end browser test uses the real daemon and a
deterministic local model server, not provider credentials or a paid API. The
packaged Docker smoke uses the real image, launcher and daemon with only Docker
on PATH. `--native-only` verifies packaged native binaries without Docker and must
not be reported as a successful container test.

The optional `test` dependency group adds the HTTP client/server used by native
transport tests, without Playwright or Chromium. Default unittest discovery runs
these non-browser checks. The `browser` group includes `test` and adds Playwright;
its `browser_test_*.py` cases and end-to-end scripts run explicitly. CI runs both
sets, so separating them does not skip browser coverage.

The gallery exports raw snapshots from `tests/preview/fixtures.py` and renders
them with production Svelte components. It has no separate Python server,
preview component tree, navigation protocol, Markdown renderer or mirrored
implementation rules to test.

Native and unit checks (no browser installation):

```sh
export UV_CACHE_DIR="$PWD/build-ai/uv-cache"
export UV_PROJECT_ENVIRONMENT="$PWD/build-ai/web-venv"
export PYTHONDONTWRITEBYTECODE=1
uv sync --project integrations/web --locked --group test
node integrations/web/frontend/tasks.mjs install
node integrations/web/frontend/tasks.mjs check
node integrations/web/frontend/tasks.mjs build
node --test integrations/web/tests/*.mjs
cmake --build build-ai --target sosd session-fixture sos-web-native --parallel 4
build-ai/web-venv/bin/python -B -m unittest discover -s integrations/web/tests -v
```

Browser checks (optional locally, required in CI):

```sh
uv sync --project integrations/web --locked --group browser
export PLAYWRIGHT_BROWSERS_PATH="$PWD/build-ai/playwright"
build-ai/web-venv/bin/python -m playwright install chromium
cmake --build build-ai --target sosd session-fixture build-tui --parallel 4
build-ai/web-venv/bin/python -B -m unittest discover -s integrations/web/tests -p 'browser_test_*.py' -v
build-ai/web-venv/bin/python -B integrations/web/tests/browser_live.py
build-ai/web-venv/bin/python -B integrations/web/tests/browser_design_system.py
build-ai/web-venv/bin/python -B integrations/web/tests/browser_smoke.py --native-only
docker build -f integrations/web/Dockerfile -t sos-web:local .
build-ai/web-venv/bin/python -B integrations/web/tests/container_smoke.py --image sos-web:local
build-ai/web-venv/bin/python -B integrations/web/tests/browser_live.py --image sos-web:local
build-ai/web-venv/bin/python -B integrations/web/tests/browser_smoke.py --image sos-web:local
```

The live scenario runs natively or through the real image with `--image`. It includes
`browser_parity.py` for permission drafts, MCP trust/token/local-fixture OAuth,
custom providers, the full model catalog and context budget, queued-message
dispatch/restoration, BTW, compact/recap, resume previews, clipboard attachments,
draft isolation and the production syntax worker. It also covers
the shared settings modal, keyboard/focus behavior, ordered
model selection, empty/unavailable catalogs, saved sessions, pagination, unsafe text, rejected drafts,
worktree creation/switch/deletion with dirty-file protection, undo/redo conflicts
and restoration without model calls, refresh without replay, independent release, Objective Plan
publication, planning, isolated construction, permission restoration after reload,
read-only review, human import and return to Discussion. It asserts that the
source file is absent after technical completion and present only after human
validation. Screenshots are in `build-ai/web-live-smoke/` and
`build-ai/web-packaged-smoke/`.

The CI build action runs these checks before publishing its archive artifact.
Release image binding separately requires `tarfile.data_filter` (CPython 3.11.4+
or a security backport); the release workflow selects Python 3.12 explicitly.
This tooling requirement does not raise the application's Python minimum or add
a Python installation requirement for users of the standalone distribution.
Local checks do not establish remote CI success. Real external OAuth completion,
other browsers and OS notification delivery are not covered by the local smoke.
See [DESIGN.md](DESIGN.md) for the presentation boundaries.
