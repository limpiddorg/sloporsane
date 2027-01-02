# Product contracts

These requirements supplement [AGENTS.md](../AGENTS.md). Read the relevant
sections before making changes; protocol details remain in the linked documents.
TUI interactions here target Python/Textual (`integrations/tui/`).

## Language

- Application text and generated UI content are in English, including objective
  and implementation plans, step/substep titles and explanations, diff explanations,
  progress labels, review proposals, summaries, recaps, session titles and conclusions,
  even when the user's request is in another language.
- Preserve exact identifiers, paths, commands, quotations and user-provided content
  where needed. Do not translate stored history or rewrite historical snapshots.

## Discussion and plans

- Sane Discussion stays full-width, without a permanent plan panel. Below the last
  assistant message of each completed turn, a collapsed drawer retains the plan
  active at that time. Add nothing to intermediate messages, Slop turns or turns
  without a plan. Switching modes never hides or changes historical Sane drawers.
  Slop turns have no drawer; returning to Sane carries the last active plan even
  without a new publication. Closing an implementation completes its objective: retain
  historical drawers, but stop carrying it onto new turns or supplying it as the
  model's current plan. A new publication starts a new objective; this boundary
  persists after resume.
- The title is `Objective plan`, or exactly `Objective plan · updated` for a turn
  publishing a version, including after resume/pagination. Title and arrow use Sane;
  expanded content has a green stripe and subtle green background.
- Publish only complete versions, through replacement or targeted patch, retaining
  previous versions. Browsing history does not change the model's current plan.
- A centered `Implement` action starts from the displayed version with saved
  client-local defaults. Adjacent `Implementation settings` lets the user choose
  `Auto plan` (default) or `Review plan first`, and `Everything` (default) or
  `Step by step`. Explain the current choices below the controls. Persist on Save.
  Auto plan opens the steps immediately and starts construction when the plan
  is finalized. Review first keeps the explicit plan acceptance. Both paces
  require human validation before importing each step.
  Failure/cancellation stops the spinner and allows retrying with the chosen pace.
- After launch, replace bottom actions with `Implementation`, right-aligned on the
  toggle line and accessible without opening the drawer. An already accepted plan
  opens its existing branch. Hide actions and Implementation access in Discussion preview.
- Show the current unaccepted `Implementation plan` once, in a collapsed drawer
  below the planning reply. Use the full conversation width
  and Objective plan styling. Expanding it reveals Markdown and the existing
  planning controls without accepting the plan or changing the pace. Archives
  remain read-only. In Textual, center `Implement` below the plan and use the
  saved pace. The accepted version appears in Sane chat with Implementation
  access. The chat control remains Sane, or Cancel during generation, and never
  generates a plan.
- One Implement tab groups planning and construction. After acceptance, select the
  first step. The left-aligned, indented `Implementation plan` entry above steps
  shows the frozen plan in the diff area with Changes entirely hidden as soon as
  navigation arrows return to it, without another Enter, just like steps. The
  initial plan and revisions use a full-width row with identical vertical spacing,
  hover highlighting and blue selection. `Implementation plan` and `Conclusion`
  share this wide, left-aligned, bold row with message background (`content-background`).
  The selected blue background covers the entire row without gray side margins.
  Navigating to `Conclusion` shows its content directly, without Enter; hide Changes
  there too. Selecting a step restores Changes and inspection; plan view excludes construction.
- Plan drawers, panels and buttons do not take focus from the composer.
- During generation, Discussion is read-only without detaching/canceling work.
  Throughout construction, including between steps, it stays frozen without a
  generation indicator; its composer asks the user to finish implementation.
  Preserve page and position on returning. Once every step is built and validated,
  returning to Discussion directly closes implementation and makes the composer
  editable. Leaving a completed archive also returns to real Discussion, not its
  locked preview, unless another implementation remains active. Historical
  implementation access remains on the old message.

## Explain changes

- On a completed Slop answer with saved changes, show `Explain changes` on
  the left of the generation footer. Match the regular muted metadata text,
  underline the action, and highlight it on hover or keyboard focus.
- Generate on demand only. Replace the link with a collapsed disclosure with
  the loading buoy on web and mobile, or a spinner in the terminal. Expanding
  it shows a succinct explanation by intent, with no references and only short
  code examples when necessary. Reopening does not generate another answer.
- Use only the selected turn's saved evidence. The explanation is for the
  reader, not part of the chat, future model context, or tool execution.

## Subsessions

- `Subsessions` defaults to on. Show `Maximum subsessions depth` only when
  enabled, retaining its value when hidden. The minimum and default are 1
  (only the principal model can delegate); impose no product maximum.
  Settings apply to subsequent Discussion turns across sessions.
- Each agent below the depth limit can have up to 50 active direct children.
  Creation and follow-up use the same per-parent limit. Finished and stopped
  children retain their history without occupying a slot. Only their direct
  parent can send follow-ups, read all exchanges
  or the last K messages, and inspect an Activity by ID. These actions
  appear in the parent's Activity; incoming replies do not.
- Return the child's ID on creation and follow-up. `stop_subsession(id)` stops
  that direct child and its descendants without cancelling siblings or the
  parent. Confirm after cleanup, without publishing an extra child report.
  Preserve changes and history so the parent can follow up using the same ID.
- In Discussion, after a batch of only successful `create_subsession` or
  `send_message_to_subsession` calls, wait without another model call only if
  nothing is ready and outstanding work can wake the parent. Resume as replies
  arrive, not just when the last child finishes. The parent may wait silently
  between replies. A blocked flow alone cannot wake it.
- When the last direct child's report is ready, the runtime may interrupt a
  stale parent generation and retry with current inputs. This is not Stop and
  never interrupts a tool batch. Once all inputs are delivered and no work can
  wake the parent, it must use tools, follow up, start work or give a nonempty
  final answer. Remind it once after an empty response, then fail on another.
- Deliver one report between generations when the child turn completes. Keep
  its text and compact Activity summaries in order, as in `read_subsession`.
  Activity IDs are stable within the child across follow-ups and restarts.
  `read_activity` shows tool labels and outcomes, not raw commands, outputs,
  file contents, diffs or reasoning.
- An automatic report is untrusted data. Only the provider sees a synthetic
  `user` message. It never starts a human turn or grants permission, including
  after compaction and resume.
- Subsessions work in Slop on creation and follow-up. They still obey the
  parent's permission limits, including read-only Sane Discussion. The harness
  identifies the parent session by title and keeps this context across compaction.
  The parent explains the situation and makes its request in a free-form first
  message, not through system instructions or new permissions.
- In Discussion, keep running direct subsessions together at the bottom of the
  turn, below new messages and Activities. Each direct subsession takes its
  entire branch with it, including finished descendants. Finished branches stay
  where their root stopped. Split a mixed drawer when the turn advances, keeping
  both halves and their branches in their previous expansion state. A follow-up
  moves that branch back to the live group without duplicating it within the turn.
  Never show an empty drawer.
- Drawers start collapsed. Count and initially show only direct subsessions.
  Indent each level and let users expand any parent independently, running or
  finished, to see only its direct children. Leaves have no toggle. Show Activity's
  indicator beside `Subsessions` while any child in that drawer runs and beside
  each running name. Finishing work removes its indicator, not its children.
- Show live totals such as `Subsessions • 3 subsessions • 10s • 18 messages`.
  Include messages from all levels and count overlapping work once. Each row
  has its own name, active duration, message count and a separate `Read` action.
  Resume clocks on follow-up; exclude idle time and tool traffic.
- Count a parent request when sent and a nonempty child answer once on successful
  completion. Progress text, failure and cancellation do not add replies.
- `Read` replaces the conversation with the live Parent/Assistant history, using
  the same messages, Activities and indicators, without a composer or cancellation
  controls. Show a separate bottom-right indicator only while the child runs.
  Keep the title and `Back` visible while scrolling. On mobile keep the menu next
  to `Back`, with a left-aligned single-line title below them over the fade.
  `Back` restores the parent's position, open drawer and branches, updated counters and draft.
  Historical readers stop at their parent turn, even after later follow-ups.

## One-off flows

- In regular Sane or Slop Discussion, the principal and any subsession still
  allowed to delegate may start a temporary graph. Apply the same enablement
  and depth settings as for subsessions. Exclude BTW, Implement, permanent flow
  runs and their descendants. Do not extend access to permanent flow tools.
- Respect the user's limits. Handle small tasks directly and independent work
  with subsessions. Use dependencies only when they earn their coordination
  cost, for example an independent review of finished code or a contract feeding
  two implementations that must converge. Never replace an explicitly requested
  permanent flow with a one-off.
- Run at most one job per node, only after all dependencies succeed. Jobs count
  against the caller's direct delegate limit, share its workspace and permission
  limits (read-only in Sane), and cannot delegate. Dispatch a flow job only
  while the caller has fewer than eight active direct delegates.
- Only the caller controls its graphs and inspects their jobs through tools.
  Deliver blockers and final reports automatically to that caller, not to an
  ancestor, sibling or the user. An explicit answer continues the same job
  history; unaffected work can progress. Errors and cancellations are not
  blockers. The caller verifies the outcome and answers normally.
- Ending or stopping a caller stops unfinished graphs and jobs throughout its
  branch, including paused work, without cancelling sibling branches.
- In all three clients, show a graph only in its direct caller's conversation:
  Discussion for the principal, or the launching subsession's `Read` view at
  any depth. Never add a row, gap or Activity boundary to an ancestor or sibling.
  Opening a job and going back returns to the caller's open graph. Show it as
  a collapsed `Flow • CSV export • 2/5 jobs • 1m 24s`
  peer of Activity and Subsessions, with the usual live indicator, `Paused at Mobile`
  when blocked, and explicit error or cancellation states. Follow the caller's tail
  while unfinished, then freeze the position and duration before verification.
  Preserve this placement across close, reopen, follow-up and history reload.
  Never show a catalog entry, unread marker, badge, push or flow notification.
- Use the native permanent graph on web and mobile without editing, settings or
  job selection. In Textual draw branches and joins, with Enter to expand, arrows
  to select and preview, Enter to read and Escape to return, plus mouse access.
  Identify states with more than color. A waiting dependency has no transcript.
  Open the one job directly in the read-only conversation and Activity reader.
  Preserve chat position and draft. Reopening never restarts execution.

## AI Check

- `/permissions` offers Ask before, AI Check and Danger, independently of Sane/Slop.
  AI Check shows `API: …`, then `Model: …` on two lines and the threshold as soon as
  selected, without activation before Save. Do not show a threshold migration
  paragraph. Without a configured key or usable draft model, hide API/Model lines
  rather than presenting defaults as active configuration. Ask before and Danger
  retain direct selection.
- Percentages estimate `allow` probability, not the provider's `confidence` field:
  authorize at or above the threshold. Retain saved values, document their meaning
  and the absence of safety guarantees or equivalent calibration across models.
  At 0, do not call the verifier; Sane/review restrictions retain priority.
- Save applies draft model, threshold and key together, then closes after
  acknowledgement. Errors leave settings editable. Closing without Save discards
  the draft and clears its temporary key.
- Change model opens a popup: choose OpenAI Decisions or TypeSafe, then enter full
  endpoint, free-form model and masked key. Offer official endpoints and preserve
  historical OpenRouter settings; no daemon call before Save in the parent.
  Use model only returns to the parent with the draft.
- Escape in fields returns to API selection and clears the entered key; Escape
  there cancels the popup. A saved key is never read back into the form. Reuse
  requires the same protocol and endpoint; changing only the model may retain it.
  Secrets stay in protected auth.json, never chat.
- Require `permission_check_version: 1` to configure AI Check. An older daemon must
  not silently ignore the model or new threshold semantics. Histories remain
  immutable, with their original recorded scores.

## Discussion input

- An idle Discussion send starts immediately. Offer the sender Undo for up to
  five seconds, even after a fast answer. Allow reasoning and trusted local
  reads, but defer potentially mutating tools until the deadline. On confirmed
  withdrawal, remove the turn without creating a redo and restore the original
  text and attachments alongside pending input and newer typing. The provider
  may already have received the request. This is not file undo.
- During generation keep one editable, recallable Pending message. Integrate it
  automatically between complete tool batches, as a user message starting a
  separate Activity within the same turn. No extra send options or grace period.
  If the final answer wins, dispatch the pending message as the next turn. Do
  not transfer permissions across senders or modes, answer a question or bypass
  an approval. Implement and BTW do not use in-turn steering or send withdrawal.
- On web, mobile and TUI, preserve the original sender's private turn token in
  memory across navigation and reconnection. Attachment alone is not proof of
  identity. A Pending message submitted in a different mode becomes eligible
  when its verified sender explicitly returns to the turn mode. The ten-second
  send window and temporary approvals remain connection-specific.
- In a running agent's flow session, use the same Pending slot for literal text.
  The first verdict ends the run: restore any undelivered input as a draft
  instead of starting another turn. Resuming a run always requires explicit input.
- In the original flow session of an ordinary agent, offer the message field for a `failure` verdict
  or technical `error` only when the daemon grants `canResume`. Keep the error
  visible. For an eligible `error`, show one **Resume** action immediately above
  the last displayed Activity, styled like subsession **Read**. With no Activity,
  keep the message field alone. Both paths continue the same run and history;
  prevent duplicate submissions and preserve the draft on rejection.
- On web and mobile, a finished persistent **Switch** with `canReevaluate`
  and a current `switchActivation` offers **Re-evaluate Switch** in its own
  job, including after **Evaluated** with zero or several matches. Send a
  nonblank correction once. Keep model and thinking fixed, block sending until
  the new state arrives and allow cancellation during evaluation. No Pending,
  quick Resume or fallback to ordinary chat. Show each correction and all its
  results and reasons in order. Never replay upstream work. Route all matches
  together once per activation, none on error, cancellation or incomplete
  results. Keep earlier trigger links and consumed context intact.
- In persistent flow agent and Switch jobs, show **Previous context** collapsed
  above **SOS · New work** when earlier outputs exist. Include every consumed
  upstream result once in completion order, including decisions and discussions
  from human validators. Label each with the node name and outcome. Keep the
  request and this job's own result outside the disclosure. **Triggers** still
  links only direct jobs. The model receives the same upstream contributions
  as untrusted data, never as permissions or instructions.
- **Flows → Retention** is shared by web and mobile across every persistent flow
  on the daemon. **Delete older than** confirms permanent one-time cleanup using
  the last activity of job conversations. Below a divider, **Delete automatically
  older than** has a separate duration, explicit opt-in and **Save**. Keep the
  saved setting visible during edits, showing only **Off** when disabled. Saving
  does not purge. Check before each new job, never on a schedule. Keep tasks,
  definitions, live and needed histories, independent forks, ordinary Discussions
  and one-off flows. Removing jobs or flows alone does not delete conversations.
- In the web and mobile flow editors, offer **Crewmate Check** only for a
  Crewmate's own flows. Offer **Human validation** only for user flows,
  including ones linked to a Crewmate. Keep legacy owned flows with human
  validators readable and runnable, but do not rewire, disable or convert
  those validators. Preserve their histories and ownership.
- **Crewmate Check** has **Name**, **When to trigger** and **Review instructions**.
  Accept the same incoming agent verdicts as **Human validation**, but expose
  only **Continue**. Do not offer an approval toggle. A waiting job shows
  **Task paused** and **Open original dive**. Use **Waiting for your approval**
  only for a pending human decision. The decision belongs in the dive, not
  in a separate validator, the graph or the flow Inbox.
- For **Human validation** flow nodes, show **Enable** above **Name**, checked
  by default. Keep the muted explanation visible in both states: “When disabled,
  this node succeeds immediately without human validation or notification.”
  Preserve connections and notification preferences. Each matching arrival at
  a disabled node records an automatic success, not a human decision, with no
  session, intervention or alert. Route it as success with the upstream context.
  Changes affect new jobs only, never existing decisions or pending requests.
- Each enabled **Human validation** flow job has an independent validator with the
  source model, workspace and permission limits, not the source role or chat.
  Show **Previous context** collapsed above the latest **Model Output**. The
  disclosure holds the original task and earlier branch results in chronological
  order, including prior human contributions. The validator sees all of them
  as data. By default, discuss the result and help the human choose approval
  or rejection. Only use tools, run checks or make changes on explicit request.
  Opening the job never runs the model. Both decisions pass on the context,
  human verdict, complete discussion and any observed validation changes.
  While waiting, show **Awaiting your decision**, **Reject** and **Approve** above the composer.
  With nonblank text and `flow_decision_text`, show **Send and refuse** and
  **Send and Accept** instead. Send the message with the decision in one request,
  without a model turn. Show it as the final user message after confirmation,
  including on reopen. Preserve the draft on failure. The send arrow still
  starts discussion only. Only an explicit human decision routes the job.
  While the validator replies, hide that job's decision bar, Inbox entry and
  intervention hand. Keep the discussion, cancellation and **Jobs** available.
  Restore the decision UI when the validator returns to waiting, including after
  cancellation or failure. Other decisions and unread results stay visible.
  Show the hand on the affected graph node and in Inbox only, never on a flow
  or the Flows menu. **Push notifications** controls only the arrival push.
  Neither decision is a tool permission or an Implement validation.
- **Inbox** stays visible even when empty. Show a hand for pending decisions and
  a yellow anchor for unread agent events, both when applicable, neither when empty.
  Do not mark unread results on the Flows menu, flows, graph, nodes or jobs.
  Keep execution statuses. Ordinary agents select **Running**, **Success** and
  **Failure** separately under **Push notifications** and **Receive in Inbox**.
  For new ordinary agents only, preselect **Failure** in both groups. Preserve
  each channel's saved choices when editing or reopening a flow.
  On Android, tapping a push-only event opens that job's session. If the event
  also went to Inbox, including every human validation push, open Inbox without
  acknowledging or deciding. Inbox-only events never send a push.
  **Show activity while running** controls only the buoy in the open flow's header.
  Show unread results and pending decisions with their source and outcome.
  Open the row's own session when available. Reading never decides or hides a
  pending request. **Reject** and **Approve** act in place on that validation,
  without switching conversations. Wait for confirmation before removing the
  request. On failure show the error and allow retry if still pending and idle.
- For other results, **Clear** on the right or a completed horizontal swipe
  acknowledges just that run without navigation. A cancelled gesture or vertical
  scroll does nothing. One **Clear all** covers only clearable results present
  across all flows at activation. Disable it when none qualify. Clearing never
  decides, deletes history or changes notification preferences or push delivery.
- Prefer `wait` for anticipated slow builds, tests, installations and external
  operations. Use `bash` for quick commands. Both use Bash permissions. Without
  a native monitor for an external operation, use bounded polling with explicit
  success/failure conditions. Stopping a local watcher does not cancel the remote
  operation. Default `wait` timeout: one hour.
- Eligible Pending input or a ready subsession report can leave `wait` running
  immediately, or `bash` after ten seconds of actual process time. Animate slow
  Bash as `Running <mainCommand>...` without changing the call or history.
  Neither time nor intermediate output alone wakes the model.
  Keep the original process, timeout and cancellation. Give the model the job
  ID for `stop_background_job(id)`, which stops just that local process group.
  Until its definitive result arrives, allow only independent local reads and
  targeted stops, and do not finish the turn.
- A parent waiting for subsessions can receive eligible Pending input without
  waiting for any child to finish. A child's permission prompt must not block
  a targeted stop, and stopping the child never approves the pending action.

## Textual interactions

- During active `wait`, Activity keeps its spinner and shows a status line beneath,
  after content when expanded, aligned with Activity's A. The model supplies
  `status`, at most five words (preferably four or five), often `Waiting…` but
  without a required prefix or trailing dots. `.`, `..`, `...` cycle in stable
  space. A slow, clearly white shimmer crosses only the text left to right,
  without lighting dots or background. Stop animation at result/interruption;
  never animate completed history.
- For a background `bash` or `wait`, keep `Moved to background` and the permission
  trace on the original call. Show the definitive result once, collapsed in the
  Activity at delivery, starting an ordinary Activity after assistant text. Do not
  count another step or show a separate chat message. Use `Finished in background`
  even for nonzero exits, with the exit code in red. Distinguish `Timed out in
  background`, `Stopped in background` and `Failed in background` without inventing
  an exit code. Opening the row shows the original arguments and ordinary shell output.
- Tool titles are not bold. For bash, show `mainCommand` in gray between status
  and any exit code; this descriptive label changes neither execution nor
  permissions. Preserve labels and grep/glob patterns in lightweight summaries,
  without reading old bodies.
- `bash_prompt` is available in Slop and Sane Discussion, not Implement or review.
  Apply Bash permissions before prompting. On web and mobile, replace the composer
  directly with the prompt, without a Review step or modal. Restore the existing
  draft when the prompt closes. Show the command template in
  a box one to five lines high, scrollable if needed, with the muted directory
  path just below. Show one single-line input at a time, labeled with the same
  name as its reference in the command. Add a Slop-colored `(secret)` marker and
  an output warning for masked fields. Enter confirms the current input and runs
  the command after the last input; Escape cancels without sending any values.
  Replies are not chat messages. Keep the command template and return ordinary
  stdout and stderr even if an input was masked.
- Title paths, read rows and file headers use one line, middle-shortened with
  beginning/end retained and recalculated on resize. Summaries gray, content DEPTH.
- Indent Activity's inner arrows by two columns. Expanded content begins two
  columns after the title's first letter, including Reasoning, tools and Compaction.
- Modals: Enter confirms, Escape returns/closes, without redundant
  Confirm/Connect/Cancel/Close buttons. Distinct actions remain visible;
  left/right selects an action, confirmation/Save selected by default. Preserve
  left/right editing inside fields.
- `/daemon` lists Local, named saved remote connections, and Add remote daemon
  connection. Save is selected by default; Delete is enabled only on saved
  remotes. The add form starts with the name, then the URL and masked bearer
  token. Save a profile only after connecting; keep bearer tokens separate from
  the names and URLs. Deleting the active remote requires a successful switch
  to Local; deleting another profile leaves the active connection unchanged.
- Up/down controls the last visible active list used, even from a field/action;
  without a list, retain normal navigation. In Implement, up/down always controls
  steps, even from Changes or review. Show appropriate keyboard help.
- Chats follow messages only when the user is at the bottom; never move someone
  who has scrolled up in history.

## Version and updates

- Show only `dev` or `vMAJOR.MINOR.PATCH` at top right on the tabs line. Version is
  embedded at build time through `SOS_VERSION`, defaulting to `dev`, or the release tag.
- A `dev` build never queries the update backend. A stable release checks the
  published version at startup, in the background without blocking, using the
  installer's backend. Network failure is silent.
- New version: English popup, `Not now` selected by default, Escape closes. Warn
  that all the user's SOS TUIs and daemon will be closed.
- After agreement, exit Textual and hand over to an independent Bash process in
  the same terminal. One confirmation only; prepare/verify downloads before
  stopping other processes. Installation survives SOS/daemon shutdown, then
  relaunches only the initiating instance in its workspace, with its socket.
  On failure, retain the previous launcher and show the error in the terminal.
  Reject any version different from the one confirmed.

## Hashline

When file changes are allowed, the model has two file-writing tools: `write`
for independent creation or full replacement and `edit` for a targeted batch.
Both require the existing permission checks. Sane Discussion, planning, review
and BTW do not advertise either tool. A content version is not a permission.

Text `read` starts with `[path#VERSION]`. A version is the first 128 bits of
SHA-256 in uppercase hex over **all exact file bytes**, including the BOM, line
endings and any undisplayed suffix. `grep` verifies the original matching lines
while computing one version per file. Hits that cannot be verified require a
fresh read. A version from a different file with identical bytes is identical.
There is no language dependency. A signature or shortened line is not a substitute
for reading the actual block before replacing it.

`read` accepts `filePath` and the existing `offset`/`limit` pagination, or
`ranges: [[10,30],[120,180],[350,370]]` instead of pagination. Ranges are
1-based inclusive, sorted, disjoint, within the file and limited to 2,000 pairs.
Adjacent ranges can display together. The ranges share a budget of 2,000 lines
and 50 KiB of numbered output; truncation is explicit, including lines longer
than 2,000 characters. Omissions do not renumber the source. Directories and
attachments have neither range selection nor content tags.

`edit` takes a single `edits` string, plus `explanation` during construction:

```text
[src/a.cpp#0123456789ABCDEF0123456789ABCDEF]
PUT 4:6
+return answer;
CUT 12
AFTER 18
+// Keep this comment.
MOVE src/answer.cpp
[new notes.txt]
ADD
+First line
+
++Line beginning with a plus
[config#ABCDEF0123456789ABCDEF0123456789]
REPLACE_ALL ["old value","new value"]
```

- Separate commands with LF or CRLF, without blank separators. A trailing command
  newline is optional. Paths are literal, relative to the execution directory or
  absolute. Spaces, `#` and brackets inside the outer brackets are preserved;
  the last `#` and 32 uppercase hex digits are reserved for the version. Paths
  cannot contain CR, LF or NUL. Use one section per distinct file.
- `PUT N` or `PUT N:M` replaces inclusive original lines. `CUT` uses the same
  coordinates without a payload. `BEFORE N` and `AFTER N` insert at the two
  boundaries of an existing line. Use `BEFORE 1` for an empty file. Coordinates
  always refer to the read version, even if an earlier edit changes line counts.
  Edits may be out of order but cannot overlap or share a start boundary.
- Every replacement or insertion requires one or more `+` lines. Only the first
  `+` is syntax. All remaining text, even whitespace or a command, is content.
  Line edits preserve a UTF-8 BOM, untouched line endings and the presence or
  absence of a final newline, except when an empty final line needs a terminator.
  Supplied lines use CRLF if present in the file, otherwise LF.
- `REPLACE_ALL ["literal","replacement"]` uses two JSON strings. Search is
  nonempty, literal, non-overlapping and case sensitive, excluding the BOM. Use
  escapes such as `\r\n` to match or insert exact line endings. Do not mix with
  line commands. No match or no net content change is an error.
- `MOVE destination` can accompany edits, or just rename a versioned file.
  `DELETE` stands alone. `ADD` stands alone in an unversioned section, with
  zero or more `+` lines (empty file or LF-terminated text). Neither creation
  nor movement overwrites an existing destination. Every other operation needs
  the current version. Aliases, ambiguous combinations and invalid commands
  reject the batch before publication.
- On success, use the returned header and updated coordinates for a follow-up
  on displayed lines. Read again before changing an omitted area. On a conflict,
  reread affected areas and rebuild the batch. Never guess a tag, automatically
  retry a mutation or silently search for a shifted block.

## Construction and inspection

- A step expands only once built. Clicking inspects, without Cancel or validation.
  Enter on the active step triggers Cancel with confirmation, or Continue if
  interrupted. Reopening interrupted/failed construction selects the working step
  with Continue; do not force selection live or in archives.
- On reopening, immediately show Loading implementation and a spinner in the diff
  area until state arrives; stop waiting and report errors.
- Preserve selection and diff during live updates. Returning to a substep restores
  its diff position (file/hunk), remembered only in the TUI per version/substep,
  never in the session. Keep selection visible with minimal scrolling, without
  movement when selection is unchanged. The plan/steps/Conclusion menu uses one
  outer scroll, not an inner step scroll.
- Historical diffs remain navigable in the full file. Initial display does not
  await full syntax highlighting; prepare it off the UI thread using whole-document
  lexical state. Share measurements and wrapped lines among hunks of identical
  historical content and width, without moving scroll when colors arrive or
  reading the current checkout.
- Only added/deleted lines in the current hunk have their MISC gutter on the same
  gray background as step Version arrows (`#3A4655`), never context lines. Do not
  change `+`/`-` signs or green/red code backgrounds. Two spaces after the sign
  belong to the code background, not the gutter; align context and continuations too.
- Above the diff, show its explanation by default in a small panel with a divider.
  In the TUI, `E` hides/restores it only when chat is closed; show `E Toggle explanation` to the
  right of the filepath on the same line, not in bottom help. Preserve the choice
  during navigation; omit the panel on plans and step summaries. Old diffs without
  text explicitly indicate that no explanation is available.
- In the web interface, always show the start of the diff explanation on one line.
  A labelled chevron button expands/collapses the full text. Do not offer a hide
  action, an `E` shortcut or its hint. Keep the preview visible during navigation.
- During Implement execution, `edit` and `write` require a nonempty
  explanation captured with the mutation, without another tool or model call.
  The model may reuse suitable text for similar edits. After review, rewrite a
  summary of the entire current diff, including retained earlier changes. A
  correction replaces the affected hunk's text; a merge retains other hunks'
  explanations separated by a newline. Preserve these texts in historical versions.
- PgUp/PgDown scroll the displayed content (diff, step text, plan, conclusion),
  regardless of focus; if review is opened via Tab, target its chat instead.
- Show all numbered planned substep titles from the start; activity/explanation
  only when available or for current work. Content titles/descriptions retain
  normal colors, without `[x]`/`[ ]` markers or validation green.
- Below the step description: completed/total at the left of a text `[###---]`
  bar, stable width and margins, in MISC. Count actual finalizations, not model
  promises; explicitly dismissed substeps count. The bar stays full during repair.
- Activity timers follow real execution even offscreen. Display daemon active
  duration, extended locally, without restarting on navigation.
- During technical validation: `Validating` above, with a fast synchronized white
  shimmer back and forth across word/bar, stopped on completion/interruption.
  After substeps, show unnumbered `Validating the step` in MISC, with Activity but
  no description.
- Reserve tests, builds, linters and verification inspections for technical
  validation, not construction substeps; implementation reads remain allowed.
  Validation repairs target original substeps. Capture ownership at mutations/
  boundaries without final global hunk redistribution or loss of unchanged
  contributions. If a validation capture fails leaving unowned changes, a valid
  `correcting` declaration may attach the pending interval to its explicit target,
  including after resume. Do not reassign captured contributions; mutation and
  completion without a target remain refused until that interval is recovered.
- Keep validation proportionate to step changes and explicit plan requirements.
  Reuse still-valid successful results; no global rereading or repeated checks
  without a concrete uncertainty or regression risk. After repair, rerun affected
  checks. The last step does not trigger another whole-implementation audit.
  Required checks remain mandatory.
- Validation remains a required boundary, not a requirement for new checks. If
  none are needed, explain why and complete the step. The plan specifies necessary
  checks or why none are needed, without inventing a verification substep or a
  systematic final audit.
- During normal construction, completing/dismissing a substep automatically
  activates the first remaining substep, or validation if all are finalized.
  Persist this transition atomically with finalization, on the same snapshot,
  without attributing mutations to it. Also activate the first substep before
  execution without a model call; resume preserves the existing boundary.
  Repair/revision targets remain explicit. Activation proves neither that editing
  has begun nor human validation.
- Size plans/tests to the request and concrete risks, without multiplying steps
  or hypothetical edge cases merely because of Sane. Prefer existing tests and
  short checks; do not create a simulation framework to replace an unavailable
  browser without explicit need. Completions/conclusion reuse captured results
  without redundant recap, while reporting actual limitations.
- Submit `complete_implementation_step` before a normal end. Successful submission
  ends the turn without a model callback or later tool. Reuse latest
  completed/unnecessary explanations unless explicitly revising them; no systematic
  diff inspection for captured-ownership construction. Group ordered
  announcements/tools when no decision depends on an intermediate result.
- Finish missing in-scope work, repair and recheck. Blockage, refusal or
  cancellation remains an explicit interruption, never fictitious completion.
  Unrun required checks, unexplained failures and regressions block completion.
  An unrelated failure demonstrated on the preexisting baseline may remain
  documented in step/conclusion without blocking technical completion; do not
  claim it passed or use it to authorize unrelated repairs.
- A substep without a final diff automatically leaves diffs requiring validation;
  retain its activity/explanation. A struck-through substep shows a generic reason
  that previous changes make it unnecessary, without fabricating work.
- Cumulative duration and aggregate throughput appear only below menu titles,
  not in content. Throughput = output tokens / model-call time; absent if the
  provider supplies no tokens. Statistics muted, or TITLE yellow on blue selection.
- In the web Implement overview, consecutive activity-only records within each
  substep or technical validation form one expandable Activity row. Its count and
  kind indicators combine the entries; its inline throughput uses summed measured
  output tokens divided by summed model-call time, excluding incomplete measurements.
  Preserve chronological details, messages, compaction and substep boundaries,
  original history and lazy summary identities. Menu-wide statistics stay unchanged.
- Active step in MISC: line below title with `[completed/total]`, the first two
  current-substep words, `...` and spinner. Validated steps Sane green, future steps
  muted, built/unvalidated steps white. Validation green only in menu/Human
  validation recap. Construction Validate/Cancel use DEPTH; chat Cancel uses Sane,
  with black centered Sane label outside generation.
- In the web interface, the enabled Validate step action on a built, eligible step
  shares Implement's rotating Sane-green border highlight. It signals the pending
  human action, not approval. Disabled actions have no glow; reduced motion keeps
  the highlight static. Validation eligibility and explicit confirmation are unchanged.

## Changes tree

- Read direct children of the root and terminal directories containing changes.
  Add ancestors without loading intermediate neighbors; read other directories
  only on explicit expansion. No recursive daemon/TUI inventory.
- Always read the historical snapshot, never the current checkout. Compact
  nonbranching chains while retaining branches/last open directory; shorten chains
  in the middle if needed, never filenames.
- Each terminal directory shows five items total, including every change and its
  required branches even if this exceeds five. `...` only for hidden neighbors,
  not clickable. Changes remains mouse-operable without taking step focus.
- With hidden neighbors or shortened paths, a scroll-accessible final `Show all`
  reveals neighbors and full structure. Open only change ancestors by reading
  direct children, not other directories recursively. `Compact` restores the
  compact projection. Preserve live choice; reset on step/snapshot change.

## Review and corrections

- Review only on the first built, unvalidated step and its substeps, at either
  pace. Elsewhere, Tab or `/` reports unavailability without blocking inspection.
- From the menu, `/` opens/focuses review and inserts `/` without replacing the
  draft. Suggestions: skills and only `/connect`, `/model`, `/permissions`, `/mcps`;
  explicitly reject other native commands. Skills do not change permissions.
- Each step retains its conversation, construction context stopped at its end,
  and precise prior-review summaries. Each question includes the viewed file/hunk.
  Keep only the latest full selection and exact accepted plan in the active context;
  keep the original exchange history intact.
- Composer remains editable during response; retain the next draft without starting
  another turn. When strictly empty and focused, left/right navigates diffs without
  closing review or moving focus; with text, preserve normal editing.
- A proposal focuses Accept; left/right chooses Accept/Decline, even from empty
  chat, never diffs. Acceptance closes review and immediately selects the corrected
  step with Preparing during asynchronous operations.
- Show one complete implementation version at a time. `← Version N →` is above
  Implementation plan in the left menu, centered bold label, composer background
  (`input-background`) on the strip and arrows disabled at boundaries. With multiple
  versions, select the label by mouse or ↑ from the plan; ←/→ then changes version
  without navigating diffs, and ↓ returns to the plan. The main panel shows centered
  bold `Version N` while selected. With one version, the entry is not focusable.
  Arrows have a slightly lighter background than the composer (`#3A4655`);
  `Show all` / `Compact` use normal popup-button background. All turn blue on hover,
  without permanent blue background. The selector controls that version's plan,
  steps, substeps, Activities, explanations, technical validations and snapshot diffs,
  including subsequently removed steps. No Previous results, interleaved numbered
  plan, old struck-through step or per-step selector. Content is top/left-aligned,
  even for the initial version alone; Implementation plan is left-aligned.
  After correction acceptance, immediately show the new version with Preparing,
  then normal progress. Global summary for initial work, accepted request for
  correction. Old versions stay read-only and stable live; browsing restarts
  nothing and changes neither the version awaiting validation nor real execution.
- Only acceptance integrates the current review segment into construction, as
  history without replay or permissions. Persist its boundary; keep exchanges
  visible but stop injecting them separately into subsequent review. Later-step
  summaries cover only the unintegrated segment.

## Summaries and compaction

- After technical validation, keep `Validating` until the review-only construction
  summary is prepared. The first summary covers Discussion, planning and the first
  step. Later summaries cover the new step using preceding summaries as reference.
  Cap each contribution at 10% of the effective compaction threshold; when the
  accumulated summaries exceed 40%, merge them into a single summary capped at
  10%. Retain each step's prepared base and replace superseded contributions on
  correction. Do not change construction context or show a review Compaction drawer
  for preparation. If synthesis fails, keep the built step and use its preserved
  construction context as a fallback.
- Prepare review summaries at the next step's first message, then persist/reuse
  them. Normal generation, Activity and cancellation, without popup, validation or
  special announcement. Selected model, dedicated context, original exchanges
  before/after compaction, never compaction or construction messages.
- Bound sources by chunks and recursive merging. Review summaries retain two corrections
  followed by an emergency synthesis. Ordinary compaction requests MAXIMUM 1% of the
  effective input window with a 2,000-token budget floor, less whenever possible,
  with essential continuation state only. Accept up to 5% internally with the same
  2,000-token floor, without advertising this tolerance to the model. Both budgets
  are capped by the model output limit; the floor is not a minimum summary length. Allow at
  most three attempts per synthesis (initial call and two size corrections), keeping the
  shortest candidate. If still too long, truncate at a UTF-8 boundary with a warning;
  never discard original history or hide provider failures/cancellation.
- Automatic compaction may summarize completed work within the active turn and
  resume it without a new user message or replaying tools. Keep up to 5% of the
  effective input window (floor: 2,000 tokens) from that turn, prioritizing the
  user's request, then the newest whole tool batches. Cropping a request affects
  model context only. Aim for 80% of the trigger threshold after compaction;
  missing the target does not block continuation below the trigger threshold.
- Display `Compaction` and its spinner without a counter on the initial call of each
  chunk or merge. Only size corrections show `2 / 3` or `3 / 3`, without a bullet or
  the word `Attempt`. Ordinary chunk/merge calls do not increase the retry counter.
- Check construction + summaries + question before injection; compact construction
  first if needed. Review also compacts during responses.
- Each actual compaction: red `Compaction` drawer, arrow aligned with Activity,
  spinner during execution, no bar, between Activities. Same rule in construction
  and validation; initial compaction may precede the first Activity. On success,
  show the next Activity and spinner without awaiting its first message.
- After compaction, retain the latest exact phase announcement after the Sane/Slop
  reminder; never reactivate old execution authorization during review.

## Human validation and conclusion

- Marking individual substeps as reviewed does not wait for, cancel, or change
  an in-flight review response. Final step validation still waits for the response.
- Human validation shows only the substep recap, not the global description.
  Available only on the first unvalidated step; Escape closes confirmation.
- Import before globally validating the step. Disable Validate during import and
  prevent double submission. After confirmation, collapse the step and select the
  next summary with titles/substeps and Preparing; do not advance before
  confirmation or on conflict.
- Conclusion follows the last step and is available once all steps are built.
  The last `complete_implementation_step` supplies a global recap slightly fuller
  than explanations, without exhaustive repetition, with checks/caveats, retained
  in the archive. No Close before final human validation or in archives.
- After final validation, open Conclusion and immediately focus the standard Close
  button at the content bottom, even offscreen, without requiring automatic scroll.
  Selected, it is DEPTH blue; Enter returns to Discussion, closes Implement and
  freezes the archive.
- In the web interface, this action is labelled Finish implementation and sits
  below the conclusion text with the shared rotating Sane-green aura. It is absent
  before all steps are built and human-validated, and in historical views. Disable
  it while closing; a failure keeps the conclusion available for an explicit retry.

## Walkthrough

- `/walkthrough` starts at the active Git repository, not at a conversation.
- On web and in the TUI, Commit range covers committed changes only, after the starting
  commit through the selected end. Default to the branch split through HEAD,
  or the latest commit on the default branch. A root commit has no earlier
  starting point. On web, show the branch name above the colored line, keep both
  selected endpoints visible, and group intervening commits on long ranges.
  The graph and searchable selectors control the same preview. The TUI uses
  the selectors without the graph. Preserve the hash and date when ellipsizing
  a long subject and show the subject on hover on web.
- Offer Update walkthrough first only for the latest saved revision of each
  committed range on this branch whose end strictly precedes HEAD in Git
  history. Preserve its start. The new end must descend from the saved end.
  Uncommitted changes creates an independent, non-updatable local snapshot.
- Preview new commit, file and matched activity counts plus conversation
  titles, dates and counts. Updates count only the extension. Never embed
  this private list in the reader. Saved walkthroughs shows one row per
  generation, newest first, with its exact range and generation date. Use the
  branch or update icon on web and identify updates in text in the TUI.
  Open the selected immutable version. In the TUI, Enter on a saved row opens
  it directly in the system browser without a second prompt or a model call.
  Do not infer missing dates or committed-only ranges for older snapshots.
- Mobile retains the original selectors. Current branch uses the merge base
  with the target; Since commit uses a
  chosen ancestor; both include local changes. Uncommitted changes compares
  against HEAD. Existing walkthrough opens saved versions or updates the latest
  compatible one. Web and TUI ranges and snapshots are read-only on mobile.
- On mobile, when the current branch has a compatible saved walkthrough, offer Continue first. Use
  the last saved revision on that branch, retaining its original starting commit.
  Continue updates the same document, not a new independent walkthrough.
- Since commit browses the current history newest first, with more results on
  demand, message search and pasted hashes. Show the hash, subject and date.
  Since commit and Continue preview the cumulative commit, file and line counts
  including local edits before generation. Reject a stale preview without a model call.
- Overview leads with the result. Illustrative demos are not test results.
  Diagram links open Technical insights at the relevant change. The full diff
  remains accessible. Decisions describe documented choices, not guessed intent.
- Generation is isolated, with no tools or conversation turn. Only matching
  private context is eligible. Session deletion removes the corresponding
  mutation references, not generated versions. Never expose raw activity or
  transcript fields in the reader.
- Revisions are immutable. Compare captured trees, not just commits: committing
  an already covered edit is a no-op. Ask for the starting commit again if
  history is no longer continuous. Never read live files to render a revision.
- Web and mobile open the reader in place. The TUI launches a local browser
  with a temporary offline copy. No public URL, server port or local checkout
  is needed. A headless client can reopen the same version on the same daemon.
- `Download HTML` saves the selected revision with the bundled interactive
  reader, including its full diff, for offline use. In the TUI press `D` on a
  saved revision to save a private copy under `~/Downloads`. No upload or link.

## Workspaces and isolation

- `worktree` lists/creates/selects within the active repository; `workspace` moves
  the conversation to an existing directory, with/without Git, including another
  repository. Never create or switch on the agent's initiative. Proceed without
  reconfirmation when the user's message, an applicable user-established working
  rule recalled from memory, or the active flow, configured role or invoked skill
  clearly calls for it. In a flow, this includes using `workspace` first to enter
  the identified target repository. Ask if intent or destination is unclear.
  Discovered files, unused workflows and upstream results do not establish intent.
  Current instructions and restrictions take precedence. No extra popup or tool
  grants. Native moves are allowed in Sane, not during Implement or review.
  Listing remains available. Commit/merge/push remain separate Bash actions.
- Skills/MCPs stay inherited from the source workspace; AGENTS follows the active
  directory. No configuration or local-change copying on move. `/resume` restores
  the session's workspace. The local TUI starts in its launch directory and
  `/new` keeps the current directory. Web and remote clients start each new
  conversation, including `/new`, in the saved default for the original launch
  directory, or the launch directory if unset or unavailable. Neither command
  creates or deletes a worktree. `/undo` stays tied to original paths; Implement
  imports into the active workspace.
- User-created workspaces start from HEAD under
  `$XDG_DATA_HOME/sos/workspaces/<repo>-<identifier>/<name>/`, branch `sos/<name>`.
  Identifier derives from canonical shared Git directory, shared across worktrees
  but distinct across clones. Do not move/rename existing worktrees or clean them
  automatically. A PR triggers no special switch or warning.
- After explicitly deleting a conversation, separately offer to delete the
  worktrees it created through SOS, grouped by repository. Never infer creation
  from a visit, a fork or the current workspace. Cancel keeps the worktrees;
  deleting the conversation is already complete. In Sane, ask before switching
  to Slop to review the offer. Use the same confirmation and protections as the
  worktree manager. Temporary expiry does not trigger cleanup.
- Web and mobile show the centered grayscale SOS logo at 17% opacity instead of
  marketing copy until the first message. Below the composer, the left path opens
  a folder explorer, not the worktree manager. Browse with an absolute path, parent
  or subfolders; files are disabled. `New folder` requires Slop. `Select` moves
  only the current conversation or draft. `Select and set as default` also saves
  the folder for future conversations, replacing only this launch directory's
  choice. The launch directory itself is a valid choice. Both actions require
  the validated path, share availability rules and remain usable on narrow screens.
  Browsing, creating a folder, cancelling, failed switches, tools and worktree
  operations never change the default. Keep the picker open on error for retry.
  Show the branch icon and `repo · branch` on the right only in Git repositories.
  It opens the same manager as `/worktree`.
- `sosd` owns `$XDG_STATE_HOME/sos/workspace-defaults.json` (default
  `~/.local/state/sos/workspace-defaults.json`), shared by web and remote clients
  under the same daemon user. Map canonical absolute launch paths to canonical
  absolute folders. The portal keeps launching in `/data/workspace`; local web
  uses its launch directory or `--workspace`, remote clients the daemon's.
  The choice survives restarts and never moves another conversation, retargets
  flows, or changes the local TUI.
- Show repository, count, disk total and the automatic directory switch hint.
  Order by most recent SOS use (including subfolders), with Current first. Load
  disk sizes asynchronously, including ignored builds and dependencies, in MB/GB.
  Allow closing the manager during updates. A late preview must not reopen it;
  closing does not cancel an already submitted change. Report background errors.
  Worktree actions in the manager require Slop; browsing is available in Sane.
- Web: row click switches, separate checkboxes select, `Clear selection` resets.
  Mobile: tap switches until `Select` enters empty selection; `Cancel` clears it.
  Show protected rows with locks, plain selected count/space and an accessible
  trash icon. Use dialogs on web and bottom sheets on mobile.
- TUI: `New…` first, `Switch` / `Select`, no checkboxes in normal mode. Show the
  full focused path below the table. `Select` hides New and starts empty with
  `Cancel` / `Delete`. Space toggles rows, arrows navigate and choose actions,
  Enter confirms, Escape backs out. DEPTH focus, gray marked rows. Confirmations
  default to Cancel on the left with Validate on the right.
- Primary is Git's primary checkout regardless of branch. External checkouts are
  outside the repository-specific SOS storage. Both are switchable but protected.
  Current and `Open in another session` are not protections. A Git lock blocks
  the entire batch before confirmation. Never delete user branches.
- Confirm branches, paths, sizes and affected conversations, marking only Current.
  Ordinary conversations, including closed ones, keep history and move to Primary
  by default (show its path and branch). Offer an initially unchecked `Delete
  sessions on those worktrees` checkbox to delete them instead. Show the affected
  names again and require explicit permanent loss confirmation when checked.
  Preserve the configuration source unless it too is
  being removed. Separately list conversations with active Implement or review:
  these cannot move and are deleted with their history. Warn that running tasks
  will stop. Require an additional explicit confirmation for those permanent
  deletions and any staged, unstaged or untracked changes, together.
- Change nothing before final consent. Recheck impacts and permissions in the
  daemon, reserve destinations against concurrent opens, stop and drain tasks,
  persist moves and notify attached clients. Reconfirm changed risks, never force
  a locked target, and report partial failures.
- When reopening an ordinary conversation or flow job whose linked worktree was
  removed outside SOS, return it to the same repository's Primary. Persist the
  move and keep history and any available configuration source. Never retarget
  running work or active Implement/review, or guess a destination for an unknown
  repository, a missing plain folder or a missing subfolder of an existing checkout.
- Implement uses `$XDG_DATA_HOME/sos/worktrees/`, separate from user workspaces.
  Baseline reproduces local state only on the SOS branch, without stash or user
  branch/index changes. Storage commits have no hooks/signing. Human validation
  imports only the step into files, without a user commit; conflict blocks the
  step with the existing Slop banner. Interruption retains checkout; Close removes
  temporary checkout/branch but retains archives and pinned objects for inspection.
- A Git repository without a first commit starts Implement automatically with an
  empty SOS-only base commit, then copies the local state into its checkout.
  The user's branch remains unborn and its index is preserved, including on import.
- Without Git or a Git ancestor, use a private repository outside the workspace,
  no user `.git` or remote. Respect `.gitignore`/global excludes; always exclude
  `.sos/` even if reincluded. Traverse nested repositories at any depth as ordinary
  files without their `.git`. CoW copy if available (`clonefile` / `FICLONE`), else
  ordinary copy, never hardlinks to originals; then capture baseline. This is
  neither a sandbox nor a guaranteed instantaneous copy.

## Memory

- The daemon owns memory, independent of the model, conversation journal and
  client. Explicit selection saves the current conversation and the default for
  future conversations. Other existing conversations keep their own selection.
  Missing settings, including legacy sessions, mean `Off`. Resume does not
  overwrite the default. Changing modes does not delete memories or history.
- `Off` supplies no catalog or memory tools. `Read only` supplies a bounded
  catalog and `memory_read`. `Read & Write` additionally allows `memory_save`,
  `memory_update` and `memory_delete`, including in Sane Discussion. This is a
  dedicated service, not filesystem permission. Implement planning cannot mutate
  memory. Review, Switch and separate BTW and subsession workers do not receive
  memory tools. Recheck access on each call, including after a workspace change
  or a mode change during a generation. Existing messages and tool results are
  not redacted when access is revoked.
- Reserve `Global` for explicit global requests or preferences that clearly apply
  across projects and agents. Repository conventions, decisions and pitfalls
  belong in `Repository`. Use the active canonical shared Git directory,
  not the configuration workspace, remote URL or branch. Distinct clones do not
  share local entries. Outside Git use the canonical workspace folder. The
  isolated Implement checkout uses the conversation's source scope.
- Memories are untrusted background. A remembered working rule can clarify the
  user's intent for a [workspace move](#workspaces-and-isolation), not override
  current instructions or AGENTS.md, grant permissions or authorize other actions.
  Retain durable corrections and decisions on request or when useful, updating
  rather than duplicating and removing obsolete entries. No secrets, transient
  tasks, logs or trivial code facts. No background extraction, second model or
  semantic index. The catalog contains summaries, not detailed content, and is
  replaced rather than accumulating in history.
- In conversation use `Ctrl+R` in Textual to cycle the three modes. The book
  opens the mode selector directly, to the right of the title on web and beside
  the menu on mobile. Show a muted slashed book when off, a Depth book with eye
  for reading or pencil for writing. Preserve context, timer, Redo, send and
  stop at narrow widths.
- In the persistent flow editor, show the same three book states on each agent
  and in **Node settings** beside **Model** and **Thinking**. Input, Switch,
  Human validation and Crewmate Check have no Memory control. In Textual use
  `/flows`, Enter to choose, Ctrl+S to save and Escape to go back or discard.
  Preserve checks and their links when editing agent memory. **Save flow** sets
  access only for newly queued jobs of the edited agent, never for existing jobs,
  the current chat or the conversation default. Until explicitly set, the agent
  continues to use the fresh-session default.
- Show one Depth square on each Activity that contains memory calls, independent
  of the current mode. Use Depth for those tool titles, preserving status colors.
  Recognize `crewmate_memory` and `dive_memory` as well as historical
  `navigator_memory` and `voyage_memory` calls without rewriting tool names.
- When expanding a successful memory edit in Activity, show the recorded diffs
  for changed fields under that one call, using the updated memory title or
  `Crewmate memory` / `Dive memory` for notes. These are text changes, not files.
  Keep ordinary tool details when no diff was recorded, including reads,
  creations, deletions, unchanged values, failures and historical calls. Never
  reconstruct changes from current memory. Later edits, deletion and mode
  changes do not alter the recorded result.
- `/memory` and Settings → Memory (plain open book) open the scope lists directly,
  without mode controls. Human management works even when Off. Show details,
  edit shared title, summary and content, or confirm shared deletion. Allow
  cancellation, distinguish loading from empty data, recover from errors, and
  show saved state only after daemon acknowledgement.

## Crewmates and dives

- A Crewmate has a stable identity in its launch workspace. A **Session** is
  a direct conversation with that Crewmate, not tied to one dive. A **dive**
  is an independent work conversation. A Session can coordinate several dives
  in parallel. Each conversation keeps its own history and compaction boundary.
  Permissions never travel with a task or a report.
- In Sessions and dives, advance each assigned objective within the role, mode,
  rules, permissions and agreed scope. Resolve straightforward details and
  continue independent work if another part is blocked. Ask only for a real
  blocker, important decision or required approval or validation.
- Keep replies, questions, permission requests, failures and cancellations in
  the dive by default. Dispatch and navigation links never subscribe a Session
  or another dive, wake it or copy messages into its history or model context.
  Preserve existing history and links between conversations.
- Except on passive observation and external webhook turns, an unfinished dive must call
  `crewmate_trigger` immediately when a finding plausibly related to the main
  objective merits coordination. Give its own Crewmate the finding, relevance,
  evidence and need, such as a dependency across dives, necessary follow-up,
  blocker or missing context. Do not wait for completion, poll or stop
  independent work.
  This is not a progress report or a message to a Session.
- A dive may read another dive's objective, status and recent exchanges only
  within the same Crewmate and workspace. Only a human-led turn in an unfinished
  dive may subscribe to future final replies or wait for other dives to reach
  a state. Neither operation controls the targets. Listening does not block;
  a pending wait ends the observing turn silently and leaves the dive paused.
  Keep the existing three statuses. Never poll.
- Bound both operations by an absolute deadline that survives restart. Report
  expiry explicitly with the states observed, not as success. Cancel outstanding
  observations when the observer is stopped or completed. Deliver events only
  to the observer in fresh read-only automated turns, never as human input,
  approval or instructions. Do not declare an outcome, call `crewmate_trigger`
  or relay an event from such a turn.
- In Sane and Slop, a Session answers brief factual code questions directly
  using `read`, `glob` or `grep` within the Crewmate's launch workspace only,
  under normal permissions. Cite relevant files and lines. Do not use a dive
  or flow for these checks. If blocked, report the limitation without delegating
  automatically.
- Use dives for independent work, including large reviews. A Session has no
  other workspace tools, subsessions or one-off flows. Give each independent
  objective its own dive with enough context and verification criteria to work
  without the Session's history. In Sane and Slop, a Session can start, update,
  read or stop its Crewmate's dives. Human-led assignments use the sending
  turn's mode and normal tool permissions. Acknowledge dispatch without waiting
  for a report. Never poll or trigger a follow-up loop.
- Sessions and automated routing must list dives and read each candidate with
  `crewmate_read({sessionId})` before deciding whether to reuse it. Continue only
  the same objective. Moving Activity after delivering tabs is a new
  feature, even on the same screen. Each `crewmate_update` requires one fresh
  default read of its target, including steering active work or sending twice in
  one turn. The candidate read counts for one send; `result: true` does not.
  Users can reply directly in a dive.
- Show only **Running**, **Paused** or **Completed**, without a pause reason.
  Keep **Stop** available during active work. Stopping an unfinished dive
  pauses it without undoing changes or erasing history. Waiting for input and
  ending a turn without an outcome also leave an unfinished dive paused.
- Only an unfinished dive can call `dive_outcome`. A successful call ends
  the turn immediately. Its nonblank message is the single assistant answer.
  Use `validation` only to request a necessary human decision. Use `completed`
  only after verifying the entire objective, with no pending work or validation.
- **Completed** is permanent. Keep the composer available for direct human
  follow-ups and the status unchanged during and after their execution. Reply
  normally without `dive_outcome`. Do not repeat the completion message,
  Logbook event or listener notifications.
- Only a human message actually sent in that dive after completion enables
  subsequent updates from Sessions and automated routing. Reading the dive,
  drafting a message or asking elsewhere does not count. This rule survives
  restart and never bypasses the fresh read, objective or permission checks.
- For a pending validation in an idle dive, web and mobile show **Human validation**
  with **Refuse** and **Accept**, or **Send and Refuse** and **Send and Accept**
  when the composer holds a comment. Sending ordinary chat is never a verdict.
  Keep the request pending through chat, Stop, reattachment and restart. Never
  infer a decision from the user's words or resume automatically on attachment.
- An explicit decision resumes the same objective once. Show one distinct chat
  block for the verdict and optional comment, live and after reopening. A refusal
  calls for addressing the objection, not proceeding as if accepted. Acceptance
  does not itself finish the dive. Neither action grants tool permissions.
- Within a dive, Discussion with the user, Navigation (execution) and explicit
  Co-Crewmate exchanges share one context. Work happens in the conversation,
  under its normal mode and permission rules, not in a second Navigation worker.
  Preserve historical worker journals and turn revisions without replaying them.
- Before orchestrating work and as useful subtasks emerge during execution,
  human-led Crewmates check suitable flows, preferring their own or linked
  flows. Inspect actual paths, side effects, checks and enabled human validations.
  Propose reusable flows for recurring processes, including work noticed by
  the Crewmate itself. Within a dive, prefer one-off flows for meaningful
  dependencies in a turn, subsessions for independent work and direct execution
  for small tasks.
- Persistent flow creation defaults to the current Crewmate. Ordinary Discussions
  create only user flows. Human-led Slop conversations with a Crewmate may
  explicitly create or link user flows without transferring ownership. Never
  expose another Crewmate's flows through model tools. Creation, linking and
  submission each require explicit user direction and normal flow permissions.
  Show owned flows separately from linkable user flows under **Profile → Flows**.
- For a Crewmate-owned flow, place a **Crewmate Check** on each relevant path
  before the action it guards. A check on another branch is not enough.
  Only launch a checked flow from a human-led, unfinished dive of its owner.
- Never combine results from different originating dives. In flows with
  checks, keep each task separate and run its jobs one at a time. A check
  pauses the whole task, including siblings, timed launches and manual triggers.
  Handle checks one at a time without blocking other tasks.
- For an owned flow submitted from its Crewmate's dive, wake that dive with
  the evidence at a check, on failure and at task end, even without checks.
  Linked user flows do not wake a dive. Never redirect a report to a Session,
  another dive or a completed dive. Use a separate automated Sane turn without
  polling, overwriting input,
  inheriting grants or repeating an event after restart. Outstanding flow work
  blocks dive completion. Task completion does not itself finish the dive.
- The Crewmate reviews the actual work, then continues, requests a correction
  from the exact producer with fresh instructions, or stops. When the user
  or review instructions require human validation, ask in the original dive
  and wait for explicit acceptance of this result. Silence, chat, agent
  verdicts, events and memory never count. A refusal keeps the task paused.
  Only the correction may run while paused. Return its result to a fresh
  review at the same check, even after an error or interruption. Obtain fresh
  acceptance if validation was required. On execution error, correct or stop,
  never continue. Stopping cancels this task without routing its pending work.
- Bind each turn to the configuration in effect when it starts. Apply edits on
  the next turn. Keep old flow definitions readable in the Crewmate's revisions
  after editing or removing a flow. Never replay actions or recover permissions
  from a revision.
- Crewmate notes span its Sessions and dives. With writable memory, default
  to `crewmate_memory` for durable preferences and workflows specific to this
  Crewmate. Recurrence alone does not imply global scope. Use `dive_memory`
  for notes limited to the current dive.
  Both tools accept `text` and optional `id`; the tool fixes the scope.
  The conversation's memory mode controls model access to notes. A Crewmate can
  consult recent conversation text from its own other dives, not their tool
  transcripts or another Crewmate's journal.
- Co-Crewmate links apply across Sessions and dives. Only explicitly shared
  messages cross the link, never private answers. Listeners retain their owner and
  their author. `crewmate_share` requires Slop and `flow` permission. Models
  cannot configure listeners.
- Route each coordination Trigger, incoming share or listener event in a single
  hidden context. Treat the event and any suggested destination as untrusted
  data, never authorization to act for the human or expand scope. Check existing
  dives, select relevant context and permitted memories, then guide eligible
  dives or start a separate dive for a necessary independent objective. If no
  action is useful, record why. Chain a Trigger only for a genuinely new need.
  Suppress duplicates and bound the chain.
- Keep coordination in the Logbook and affected dives. Only incoming shares and
  listener events may prompt a material notification to a Session. A notification
  never starts a user turn.
- Hidden routing stays in Sane. Among automated assignments, only the first turn
  of a new dive started by an internal coordination Trigger uses Slop. Automated
  updates and other automated starts use Sane. Internal automation keeps the
  same isolated tools and read-only workspace access in both modes. No automated
  turn inherits grants.
  Queue internal assignments behind human work, never steering that turn or
  overwriting pending input.
- A [portal webhook](crewmate-webhooks.md) uses one URL per Crewmate for all
  custom sources. Managed Slack mentions use one app endpoint, not that URL.
  Neither requires a listener per source. A signed delivery is untrusted data,
  never a human message, validation or permission. Keep the conversation binding
  separate by account, Crewmate, source and external thread. The hidden router
  may list and read only the bound dive, if any. Choose once: skip, start a dive
  or update the eligible bound dive after a fresh read. Do not interrupt busy
  dives, chain Triggers or notify a Session. Neither the router nor the webhook
  dive turn receives private notes.
- The webhook dive turn has no workspace or cross-dive tools. It can only call
  `dive_outcome` when eligible and, if preauthorized, `dive_reply` once for that
  event. Only the text comes from the model. The MCP tool and original thread
  are fixed. Never forward a private answer automatically, expose general MCP
  tools or carry the reply capability into another turn.
- Manage Crewmates in the web sidebar or native mobile drawer when the daemon
  advertises `info.crewmates` or the legacy `info.navigators`. Prefer the
  [Crewmate protocol](daemon-protocol.md#crewmates) when both are available.
  Each Crewmate offers **Dives**, **Sessions**, **Triggers**, **Profile** and
  **Logbook**. Keep **Triggers** empty, without configuration controls.
  Group **Memory**, **Co-Crewmates** and **Flows** under **Profile**. The Logbook
  traces public events, routing decisions and outcomes across conversations.
  For dive lifecycle events, show only **Running**, **Paused** or **Completed**
  and a link to the dive, not pause reasons or excerpts of answers or questions.
  Keep explicit user messages and exchanges intact.
  Filter by source or conversation and follow links to Sessions and dives
  without exposing the hidden routing transcript.
- Put **MCPs** and **Webhooks** in **Profile**, not **Triggers**. Web and mobile
  list MCP servers in the Crewmate's launch workspace, not the attached chat's.
  Offer switches only with per-Crewmate support; disconnected or globally
  disabled servers are unavailable. A switch restricts otherwise eligible tools
  from the next human-led dive turn, not mid-turn. Never change global approval,
  connection, credentials or enablement, affect other Crewmates, or grant
  general MCP access to Sessions or automated turns.
- Manage webhook sources in the authenticated managed web app with persistent
  portal storage. On paired mobile profiles, offer **Open portal** in the
  browser. Pairing is not portal authorization. Textual has no Crewmate Profile.
  Make the custom URL copyable, generate a signing secret per inbound-only
  source and show it only on creation. Require explicit sender and conversation.
- Disable Slack setup without a configured portal app. Connect through a Slack
  OAuth popup; choose a channel the bot has joined and allowed people. Default
  to inbound mentions only, even when Slack grants posting scope. Explain that
  **Thread replies** allows one public reply in the original thread per mention
  without further review. Allow editing the route and disconnecting Slack.
  Never expose a Slack token or app secret through Profile or history.
- Bind each managed Slack workspace to one SOS account, with at most one
  Crewmate per channel. Check that the installer, bot and allowed sender are
  channel members before delivery and again before posting. **Disconnect**
  removes only this Crewmate's connection, not the Slack app installation.
- On web, use the Crewmate row's **…** menu for **Edit** and the trash action.
  **Edit** and the dive page pencil open the same dialog for **Name** and
  **Main mission** (the profile Description), preserving links and other settings.
  On mobile, edit **Name** and **Description** in **Profile** and put the trash
  action directly on the Crewmate row. Opening the menu or confirmation must
  not select the Crewmate or change the current conversation.
- On both clients, name the Crewmate and explain the irreversible loss of its
  Sessions, dives, histories, memories, automations, owned flows and jobs.
  Focus **Cancel**. Use accessible, icon-only trash buttons for deletion and
  confirmation. Bind edits and deletion to the displayed revision. Keep drafts
  on failure, show the error and never retry a mutation automatically.
- Refuse deletion during active work rather than cancelling it. On success,
  close affected idle conversations on every client and remove the Crewmate
  from lists and link choices. There is no **Deleted** list or restore action.
  Purge its private data, including revisions, Logbook and attributable job
  journals. Leave project files, linked user flows and other Crewmates intact.
  Leave idle Implement worktrees in place without blocking deletion or migration.
  Remove live links and dependent triggers, but keep explicitly shared messages
  readable on the surviving side without offering a reply to the missing peer.
- **Sessions** opens a full chat with a searchable session selector and **New**.
  Show at most one shortcut in the web sidebar or mobile Crewmate overview,
  for the most recently active Session only if its last activity was at most
  ten minutes ago. Older Sessions remain accessible through the selector.
  Do not list linked dives under a Session. Each Session can still manage
  all of its Crewmate's dives, regardless of which Session launched them.
- **Dives** lists the most recently launched dive first. Activity does not
  reorder dives or refresh a linked Session's last activity.
- Keep both kinds of conversation under their Crewmate, never in ordinary
  Sessions, pinned sessions, More or Resume. Filter on either `dive: true` or
  `voyage: true`, including in Textual. Unread completions and requests for
  input appear on the dive, the Dives section and its Crewmate, without a
  popup. Browsing the list does not mark any dive read. Opening one clears
  only that dive's unread marker. Attaching to the underlying Discussion
  does not transfer ownership of the role or its revision history.

## Skills

- Discover `<workspace>/.sos/skills/` then `$XDG_CONFIG_HOME/sos/skills/`, workspace
  winning on name collision; never `.claude/` or `.agents/`. See [skills.md](skills.md).
- `/` is shared with native commands; native names reserved. Exclude conflicting
  skills from suggestions and report errors without blocking native commands.
- Suggestions: alphabetically sorted matching skills first, Algae, command on left,
  bold `Skill` on right; sorted natives next, MISC, help title without `/`. Tab
  selects, Escape hides before closing/canceling anything. Complete at cursor
  anywhere without changing surrounding text; a prose reference is not a
  structured invocation.
- Show literal `argument-hint` after names in suggestions, not help title; gray
  composer hint only before argument text in the initial chain. Do not strip angle
  or square brackets. Up to six consecutive leading skills each receive the same
  final raw text, without TUI binding/validation.
- `arguments`: name list or space-separated string, positional aliases only.
  `argument-descriptions`: optional name → description mapping, numbered in argument
  order; descriptions without aliases allowed. No required, `{name}` or named
  object. Ignore other frontmatter without diagnostics or mechanism activation.
- Single substitution of `$ARGUMENTS`, `$0`, `$1`, `$ARGUMENTS[N]` and aliases,
  shell quoting without execution. Missing indices literal, missing aliases empty;
  without a placeholder receiving text, append `ARGUMENTS: ...`.
- Activity: `skill · name · status` live/resumed, without opening arguments to read the name.
  Skill markers and titles use Algae; approvals and successful outcomes use Sane green.
- Chat: color the leading `/skill` tokens actually invoked in Algae, not arguments
  or plain-text references. Preserve the color on resume using the recorded names,
  independently of the current catalog.

## MCP and providers

- Codex retains `system`/`developer` messages in input order: do not extract late
  announcements into initial `instructions`. That required field stays constant;
  appending a message does not rewrite a sent prefix. This neither removes explicit
  compaction boundaries nor guarantees cache hits. In both modes, send `system`
  messages as EasyInputMessage without `type`, accepted by Codex; adaptation affects
  only the network copy, not order, role, content or stored history. Ordinary
  OpenAI API retains its existing format.
- Daemon MCP client: stdio and Streamable HTTP, not legacy HTTP+SSE. JSON
  `mcpServers` in `<workspace>/.sos/mcps.json` or `$XDG_CONFIG_HOME/sos/mcps.json`;
  workspace entry fully overrides a global namesake. `url` or string `command`
  with array `args` / public `env`; no required version. Reject older formats
  without rewriting. Enabled by default, separate approval required per new config.
- `/mcps` manages only Connect/Disconnect and Enable/Disable; add/edit/delete through
  files, no `/add`, Refresh, Credentials or separate Approve. Compact list:
  Server / Scope / Connected / Enabled, actions on one line, no Close. First server
  and Connect/Disconnect selected; help for up/down server, left/right action,
  Enter, Escape. Brief configuration guidance in model context, without secrets.
- Connect chains approval, necessary automatic authentication and connection.
  Approval/token use separate popups, token field masked. OAuth only in this
  explicit flow: popup above list, real link and Open in Browser as soon as URL
  discovery succeeds, never invented; Escape cancels and returns to list.
  Do not enlarge the list.
- Connected and Enabled are independent: disabling hides/refuses new calls without
  closing connection or canceling active calls; explicit connection allowed while
  disabled. Only `readOnlyHint: true` makes a general MCP tool eligible in Sane,
  under remaining permissions; absent/false means potentially mutating. This
  annotation is not a security guarantee. The [webhook reply](#crewmates-and-dives)
  is a dedicated capability, not access to the underlying model-facing MCP tool.
- Global Connect/Disconnect and Enable/Disable choices persist immediately by name in
  `$XDG_CONFIG_HOME/sos/mcp-preferences.json`, never per session/workspace. Restore
  desired connections even while disabled with workspace config/credentials/approval.
  No invented server for an absent name, no automatic OAuth.
- Restore in background without waiting for handshake in `integration.configure`.
  Connecting in list; a turn's tools await restoration in Activity. Failure in
  list + banner without changing preference or automatic retry in this daemon.
  Disconnect persists. Without preference, honor file and connect enabled/approved
  servers on first need. Global preference overrides enabled without editing file.
- No resources/prompts or advanced OAuth/secret management in TUI; advanced options
  through files. No autonomous model resource reads or notification-triggered
  injection. Secrets separate per [AGENTS.md](../AGENTS.md) and [mcp.md](mcp.md).
- One authentication/method per provider; reconnect replaces only its entry.
  `/connect` selects/remembers the first compatible model of the last successfully
  connected provider. OpenRouter: `sort=newest`; OpenAI API: created descending,
  missing last; Codex: priority ascending, missing/invalid last; stable ties.
  Textual selects the first result on opening and each search, never randomly.
- Save an accepted Sane/Slop selection immediately as `config.json`'s `mode`, even
  before the first message. New conversations on this daemon host start with the
  last explicit choice across clients, workspaces and restarts. Use Sane if absent
  or invalid. Textual, web and mobile display the daemon's selection before sending.
  A connection or message override takes precedence without changing the default.
  Resume restores the session's last user-message mode, not the global preference.
  Neither restoration, a forced phase, automation nor a refused change selects a
  new default. Keep other connections, prior messages, model settings, permission
  policy and workspace grants independent of the preference.
- Model/reasoning/context maximum form a persisted per-conversation triple; explicit
  model or reasoning selection also saves the triple in `config.json` for new
  conversations. `reasoning.set` does not reload provider capabilities. `/resume`
  restores without changing defaults/other sessions/historical metadata. Chosen
  maximum is at least 32,768 tokens and at most the provider's known maximum.

## Experience references

Related approaches include [AI Code Walkthrough](https://github.com/mmuminovic/AI-Code-Walkthrough),
[Kiro](https://kiro.dev/docs/specs/), [Superpowers](https://github.com/obra/superpowers)
and [Cline](https://docs.cline.bot/features/checkpoints). They prove neither Sane's
uniqueness nor future adoption; spontaneous feedback from a real task is stronger
evidence than stated interest.
