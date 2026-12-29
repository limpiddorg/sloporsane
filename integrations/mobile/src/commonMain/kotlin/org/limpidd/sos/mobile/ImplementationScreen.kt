package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.launch

internal fun Record.reviewableStep(archived: Boolean): Int? {
    if (archived || str("status") == "revising") return null
    val steps = items("steps")
    val index = steps.indexOfFirst { !it.obj("whole").flag("reviewed") }
    return index.takeIf { it >= 0 && it == (int("review_step") ?: 0) && steps[it].obj("whole").flag("complete") }
}

internal fun Record.canFinishImplementation(archived: Boolean) = !archived && str("status") == "completed" &&
    items("steps").let { steps -> steps.isNotEmpty() && steps.all { it.obj("whole").let { whole -> whole.flag("reviewed") && whole.flag("complete") } } }

@Composable
internal fun ImplementationScreen(state: MobileState, controller: MobileController, onParent: () -> Unit, onSettings: (Screen) -> Unit,
                                  onSessions: () -> Unit = {}) {
    key(state.endpoint, state.sessionId) { ImplementationWorkspace(state, controller, onParent, onSettings, onSessions) }
}

@Composable
private fun ImplementationWorkspace(state: MobileState, controller: MobileController, onParent: () -> Unit, onSettings: (Screen) -> Unit,
                                    onSessions: () -> Unit) {
    val live = state.implementation
    val versionCount = live.int("version_count")?.coerceAtLeast(1) ?: 1
    val history = remember(state.sessionId) { LoadState<List<Record>>() }
    val action = remember { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    var pastVersion by rememberSaveable { mutableStateOf<Int?>(null) }
    val version = pastVersion ?: versionCount
    var page by rememberSaveable { mutableStateOf(ImplementPage.Step) }
    var step by rememberSaveable { mutableIntStateOf(-1) }
    var item by rememberSaveable { mutableIntStateOf(-1) }
    var reviewing by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val menuVisible = drawer.isOpen || drawer.targetValue == DrawerValue.Open
    var explain by rememberSaveable { mutableStateOf(true) }
    var confirm by remember { mutableStateOf<ActionConfirmation?>(null) }
    var preparingCorrection by remember { mutableStateOf(false) }
    val pendingReview = remember { mutableStateMapOf<String, List<Record>>() }
    val online = state.sessionReady
    val autoPlan = state.info.flag("auto_plan_pending")
    val archived = state.archive || version < versionCount
    val shown = if (version == versionCount) live else history.value?.getOrNull(version - 1) ?: emptyRecord
    val built = shown.items("steps")
    val definitions = shown.obj("plan").items("steps")
    val defaultStep = when {
        shown.str("status") in setOf("interrupted", "failed") -> shown.int("work_step") ?: 0
        archived -> 0
        else -> shown.reviewableStep(false) ?: shown.int("work_step") ?: 0
    }
    val actualIndex = (if (step < 0) defaultStep else step).coerceIn(0, (built.size - 1).coerceAtLeast(0))
    val current = built.getOrNull(actualIndex) ?: emptyRecord
    val definition = definitions.getOrNull(actualIndex) ?: emptyRecord
    val parts = current.items("substeps")
    val whole = current.obj("whole")
    val selectedItem = parts.getOrNull(item) ?: whole
    val conclusion = built.isNotEmpty() && built.all { it.obj("whole").flag("complete") }
    val allReviewed = live.canFinishImplementation(archived)
    val proposal = live.str("proposed_rework")
    val revisedPlan = live.str("proposed_plan_markdown")
    val revision = live.long("revision") ?: 0L
    val reviewStep = live.int("review_step") ?: 0
    val stage = live.str("status")
    val workStep = live.int("work_step") ?: 0
    val activeStep = !archived && actualIndex == workStep && stage == "running"
    val revising = !archived && (preparingCorrection || stage == "revising")
    val paused = !archived && actualIndex == workStep && stage in setOf("interrupted", "failed") && proposal.isBlank()
    val inspecting = page == ImplementPage.Diff && whole.flag("complete") && !revising
    val zones = remember(selectedItem, inspecting) { if (inspecting) selectedItem.orderedHunks() else emptyList() }
    val positions = remember { mutableStateMapOf<Triple<Int, Int, Int>, Int>() }
    val position = Triple(version, actualIndex, item)
    val zoneIndex = (positions[position] ?: 0).coerceIn(0, (zones.size - 1).coerceAtLeast(0))
    val zone = zones.getOrNull(zoneIndex)
    val eligible = live.reviewableStep(archived || revising)
    val canReview = actualIndex == eligible && page != ImplementPage.Plan && page != ImplementPage.Conclusion
    val chat = reviewing && canReview
    val revisionPlanning = live.flag("revision_planning")
    val available = online && !action.busy && !revising
    val reviewId = current.str("review_branch")
    val revisionId = live.str("revision_branch")
    val review = state.threads[reviewId]
    val revisionThread = state.threads[revisionId]
    fun running(thread: SideThread?, id: String) = thread?.branch?.str("status") == "running" || id in pendingReview
    val liveReviewId = live.items("steps").getOrNull(reviewStep)?.str("review_branch").orEmpty()
    val reviewRunning = running(state.threads[liveReviewId], liveReviewId) || pendingReview.isNotEmpty()
    val revisionRunning = running(revisionThread, revisionId) || pendingReview.isNotEmpty()
    val evidence = if (archived) state.copy(groupDetails = emptyMap(), itemDetails = emptyMap(), decisions = emptyMap(), manualApprovals = emptyMap()) else state
    val title = state.session.str("title").ifBlank { "Implementation" }
    val label = "Step ${actualIndex + 1} of ${definitions.size}"
    val displayVersion = if (revising) versionCount + 1 else version

    LaunchedEffect(state.threads, online) {
        if (!online) pendingReview.clear()
        else pendingReview.toMap().forEach { (id, previous) ->
            val incoming = state.threads[id] ?: return@forEach
            if (incoming.messages != previous || incoming.branch.str("status") == "running") pendingReview.remove(id)
        }
    }
    LaunchedEffect(shown.isNotEmpty(), version) {
        if (shown.isNotEmpty() && (step < 0 || step >= built.size)) step = actualIndex
    }
    LaunchedEffect(revising) {
        if (revising) { step = reviewStep; item = -1; page = ImplementPage.Step }
    }
    LaunchedEffect(canReview) {
        if (!canReview) {
            reviewing = false; expanded = false
            if (page == ImplementPage.Human) page = ImplementPage.Step
        }
    }
    LaunchedEffect(proposal, revisionPlanning, canReview) {
        if (proposal.isNotBlank() && canReview) reviewing = true
    }
    LaunchedEffect(version, versionCount, online) {
        if (version < versionCount && online && history.value?.getOrNull(version - 1) == null)
            history.run { fetchVersions(controller, state.sessionId, versionCount) }
    }
    fun closeDrawer() { scope.launch { drawer.close() } }
    fun select(destination: ImplementPage, index: Int, which: Int = -1) {
        if (index != actualIndex || destination == ImplementPage.Plan || destination == ImplementPage.Conclusion) reviewing = false
        step = index; item = which; page = destination; expanded = false
        closeDrawer()
    }
    fun inspect(which: Int, path: String? = null) {
        if (path != null) {
            val target = (parts.getOrNull(which) ?: whole).orderedHunks().indexOfFirst { it.path == path }
            if (target < 0) return
            positions[Triple(version, actualIndex, which)] = target
        }
        select(ImplementPage.Diff, actualIndex, which)
    }
    fun request(type: String, vararg fields: Pair<String, Any?>, confirmed: (Record) -> Unit = {}) {
        controller.task { action.run {
            require(controller.state.value.canUseImplementation(state)) { "This implementation is no longer attached." }
            controller.implementation(type, *fields).also(confirmed)
        } }
    }
    fun navigateDiscussion() {
        when {
            !online -> onParent()
            state.archive && state.info.str("active_implementation_id").isEmpty() -> controller.task { controller.switchImplementation() }
            allReviewed && !state.busy -> controller.task { controller.switchImplementation("implementation.close") }
            else -> onParent()
        }
    }
    fun validate(index: Int) {
        val final = index == parts.size
        val substep = parts.getOrNull(index)
        val kind = if (substep?.flag("reviewed") == true) "implementation.unvalidate" else "implementation.validate"
        request(kind, "step" to actualIndex, "substep" to index, "revision" to revision, confirmed = { reply ->
            val next = reply.obj("implementation").items("steps")
            if (final && next.getOrNull(actualIndex)?.obj("whole")?.flag("reviewed") == true) {
                reviewing = false
                if (next.all { it.obj("whole").flag("reviewed") }) page = ImplementPage.Conclusion
                else select(ImplementPage.Step, actualIndex + 1)
            }
        })
    }
    fun rework() {
        reviewing = false; select(ImplementPage.Step, reviewStep)
        preparingCorrection = true
        controller.task {
            action.run {
                try {
                    require(controller.state.value.canUseImplementation(state)) { "This implementation is no longer attached." }
                    controller.implementation("implementation.rework", "revision" to revision)
                }
                catch (e: Exception) { reviewing = true; throw e }
                finally { preparingCorrection = false }
            }
        }
    }

    suspend fun sendReview(pending: String, kind: String, vararg fields: Pair<String, Any?>) {
        if (pending in pendingReview) return
        pendingReview[pending] = emptyList()
        try {
            val reply = controller.implementation(kind, *fields)
            require(reply.kind == "$kind.accepted") { "The daemon did not confirm the review request." }
            val id = reply.str("branchId")
            val previous = state.threads[id]?.messages.orEmpty()
            if (id.isNotBlank() && controller.state.value.threads[id]?.messages.orEmpty() == previous) pendingReview[id] = previous
        } finally { pendingReview.remove(pending) }
    }

    if (autoPlan || live.isEmpty()) ScreenColumn {
        Panel(color = Ink) {
            Section("Implement", when { archived -> "Archived version · Read only"; autoPlan -> "Automatic planning in Sane"; else -> if (live.str("pace") == "everything") "Everything" else "Step by step" })
            FlowActions {
                TextButton(onClick = ::navigateDiscussion, enabled = !action.busy) { Text(if (allReviewed && !state.archive) "Close to Discussion" else "Discussion") }
                if (!state.archive && state.busy && !revising) OutlinedButton(onClick = {
                    confirm = ActionConfirmation("Stop ${if (autoPlan) "planning" else "construction"}?", "Completed evidence is kept. Continue explicitly when you are ready.", "Stop") { controller.cancel() }
                }, enabled = online && state.work != Work.CANCELLING) { Text("Stop", color = Rose) }
                if (!archived && stage in setOf("interrupted", "failed") && proposal.isBlank()) Button(onClick = {
                    select(ImplementPage.Step, workStep); request("implementation.resume")
                }, enabled = online && !action.busy) { Text("Continue") }
            }
            AgentContext(state.info)
            if (!online) Muted("Waiting for the daemon. The workspace below is read only until reattached.")
            Failure(action.error)
            Failure(live.str("error").takeUnless { archived }.orEmpty())
            if (!archived && state.retry.isNotEmpty()) RetryNotice(state.retry)
        }
        when {
            autoPlan -> Panel {
                Section("Implementation plan")
                if (state.busy || action.busy) {
                    if (state.retry.isEmpty()) Progress("Generating implementation plan…", Lagoon)
                } else {
                    Failure(state.info.str("auto_plan_error").ifBlank { "Automatic planning is paused." })
                    val pace = state.info.str("auto_plan_pace")
                    Button(onClick = { request("implementation.auto_plan", "pace" to pace) }, enabled = online && pace in setOf("step_by_step", "everything")) { Text("Retry auto plan") }
                }
            }
            live.isEmpty() -> Panel {
                if (action.busy || state.historyBusy) Progress("Loading implementation…")
                else {
                    Muted("Implementation state is not loaded.")
                    TextButton(onClick = { request("implementation.state") }, enabled = online) { Text("Load implementation") }
                }
            }
        }
    }

    fun closeReview() { reviewing = false; expanded = false }
    PlatformBack(menuVisible || chat) {
        when { menuVisible -> closeDrawer(); expanded -> expanded = false; else -> closeReview() }
    }
    if (!autoPlan && live.isNotEmpty()) ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = menuVisible, drawerContent = {
        ModalDrawerSheet(Modifier.widthIn(max = 396.dp).fillMaxWidth(.87f), drawerContainerColor = ImplementationSide,
            drawerShape = SosShapes.extraSmall, windowInsets = WindowInsets(0)) {
            ImplementationDrawer(state, shown, displayVersion, versionCount, archived, page, actualIndex, item,
                eligible.takeIf { proposal.isBlank() }, conclusion, !action.busy && !history.busy && !revising,
                ::closeDrawer, changeVersion = { number ->
                    pastVersion = number.takeIf { it < versionCount }
                    select(ImplementPage.Plan, -1)
                }, select = ::select) {
                SnapshotChanges(state, controller, actualIndex, version, current, selectedItem.items("diffs"), zone?.path, menuVisible) { path ->
                    if (whole.flag("complete") && !action.busy && !revising) inspect(if (inspecting) item else current.inspectablePart(path), path)
                }
            }
        }
    }) {
        Column(Modifier.fillMaxSize()) {
            val header = when (page) {
                ImplementPage.Diff -> definition.items("substeps").getOrNull(item)?.str("title") ?: definition.str("title")
                ImplementPage.Human -> definition.str("title")
                else -> title
            }
            ImplementationHeader(header, displayVersion, action.busy || state.historyBusy, onSessions, ::navigateDiscussion,
                menu = { scope.launch { drawer.open() } }, reviewing = chat, proposal = proposal.isNotBlank(),
                review = if (!canReview) null else ({ if (chat) closeReview() else reviewing = true }))
            Column(Modifier.fillMaxWidth().heightIn(max = 145.dp).verticalScrollCompat().padding(horizontal = 12.dp)) {
                if (archived) Muted("Version $version · Read-only")
                if (!online) Muted("Waiting for the daemon. The workspace below is read only until reattached.")
                Failure(action.error)
                if (!archived) Failure(live.str("error"))
                if (!archived && state.retry.isNotEmpty()) RetryNotice(state.retry)
                if (history.busy) Progress("Loading version…")
                if (version < versionCount && history.error.isNotEmpty()) {
                    Failure(history.error)
                    TextButton(onClick = { scope.launch { history.run { fetchVersions(controller, state.sessionId, versionCount) } } },
                        enabled = online && !history.busy) { Text("Retry version load") }
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val compact = chat && (expanded || maxHeight < 385.dp)
                Column(Modifier.fillMaxSize()) {
                    if (shown.isNotEmpty() && !compact) key(version, page, actualIndex, item) {
                        Box(Modifier.fillMaxWidth().weight(if (chat) .32f else 1f)) {
                            if (zone != null) {
                                val reviewed = selectedItem.flag("reviewed")
                                val mark: (@Composable () -> Unit)? = if (!canReview || item !in parts.indices || selectedItem.skipped()) null else ({
                                    val enabled = available && proposal.isBlank()
                                    val text = if (reviewed) "Unmark reviewed" else "Mark reviewed"
                                    if (chat) ImplementIcon(ChatIcon.Check, text, enabled, color = if (reviewed) SaneModeColor else SosColors.onSurface) { validate(item) }
                                    else ImplementAction(text, enabled, icon = ChatIcon.Check, neutral = true) { validate(item) }
                                })
                                DiffInspection(zone, zoneIndex, zones.size, explain, { explain = !explain }, chat, mark,
                                    selectLocal = { local ->
                                        val target = zones.indexOfFirst { it.path == zone.path && it.index == local }
                                        if (target >= 0) positions[position] = target
                                    }) { positions[position] = it }
                            } else Column(Modifier.fillMaxSize().verticalScrollCompat().padding(horizontal = 20.dp, vertical = 24.dp)) {
                                when {
                                    page == ImplementPage.Plan -> {
                                        ImplementationHeading("Version $version", "Implementation plan", title)
                                        Markdown(shown.str("accepted_plan_markdown"))
                                    }
                                    page == ImplementPage.Conclusion && conclusion -> {
                                        ImplementationHeading("Conclusion", when {
                                            archived -> "Read-only"; allReviewed -> "All steps validated"; else -> "Awaiting validation"
                                        }, title)
                                        Markdown(shown.str("conclusion").ifBlank { definitions.zip(built).joinToString("\n\n") { (plan, step) -> "## ${plan.str("title")}\n\n${step.obj("whole").str("explanation")}" } })
                                        if (allReviewed) {
                                            ActionDivider(); ActionHint("Return to Discussion")
                                            ImplementAction("Finish implementation", available && !state.busy, approval = true, click = ::navigateDiscussion)
                                        } else if (eligible != null && proposal.isBlank()) {
                                            ActionDivider(); ImplementAction("Human validation") { select(ImplementPage.Human, eligible) }
                                        }
                                    }
                                    page == ImplementPage.Human && canReview && proposal.isBlank() -> {
                                        HumanValidation(label, definition, parts, available && !reviewRunning, action.busy, ::inspect) {
                                            if (parts.any { !it.flag("reviewed") && !it.skipped() }) confirm = ActionConfirmation("Validate all substeps?",
                                                "Some substeps are still unchecked. Validate them and import this step into the original workspace?", "Validate & import", approval = true) { validate(parts.size) }
                                            else validate(parts.size)
                                        }
                                    }
                                    else -> {
                                        StepContent(label, definition, current, activeStep, paused, revising && actualIndex == reviewStep, archived, evidence, controller)
                                        if (reviewId.isNotBlank() && !canReview && !revising) {
                                            SavedReview(evidence, controller, reviewId, review, current, version < versionCount)
                                        }
                                        when {
                                            revising && !action.busy && proposal.isNotBlank() -> {
                                                ActionDivider()
                                                ImplementAction("Retry accepting corrections", online && !reviewRunning && !revisionRunning,
                                                    approval = true, click = ::rework)
                                            }
                                            activeStep && !revising -> {
                                                ActionDivider(); ActionHint(if (shown.str("pace") == "everything") "Everything" else "Step by step")
                                                ImplementAction("Cancel", available && state.work != Work.CANCELLING, icon = ChatIcon.Stop) {
                                                    confirm = ActionConfirmation("Cancel construction?", "Completed evidence is kept. Continue explicitly when you are ready.", "Cancel construction") { controller.cancel() }
                                                }
                                            }
                                            paused -> {
                                                ActionDivider(); ActionHint("Construction paused.")
                                                ImplementAction("Continue", available) { request("implementation.resume") }
                                            }
                                            whole.flag("complete") && !revising && !chat -> {
                                                val first = current.inspectablePart()
                                                if (first >= 0 || whole.items("diffs").isNotEmpty()) {
                                                    ActionDivider(); ImplementAction("Inspect changes", icon = ChatIcon.Code, neutral = true) { inspect(first) }
                                                } else if (canReview && proposal.isBlank()) {
                                                    ActionDivider(); ImplementAction("Human validation") { select(ImplementPage.Human, actualIndex) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (chat) key(actualIndex, revisionPlanning) {
                        val running = if (revisionPlanning) revisionRunning else reviewRunning
                        val substep = item.takeIf { it in parts.indices } ?: parts.size
                        val context = if (revisionPlanning) "revision-plan" else current.str("identity").ifBlank { "step-$actualIndex" }
                        Box(Modifier.fillMaxWidth().weight(.68f)) {
                            ReviewConversation(state, controller, if (revisionPlanning) "Revised plan" else "Review chat",
                                if (revisionPlanning) revisionId else reviewId, running, available, onSettings, !revisionPlanning,
                                ReviewDraftTarget(state.endpoint, state.sessionId, version, context), ::closeReview,
                                selection = when {
                                    revisionPlanning -> "Candidate plan"
                                    zone != null -> "${zone.path} · hunk ${zone.index + 1}"
                                    else -> "Step ${actualIndex + 1} · ${definition.str("title")}"
                                }, expanded = expanded, toggle = { expanded = !expanded },
                                accept = {
                                    if (revisedPlan.isBlank() || revisionPlanning) rework()
                                    else request("implementation.revision.open", "revision" to revision)
                                }, decline = { request("implementation.rework.reject", "revision" to revision) }) { text, invocations ->
                                if (revisionPlanning) sendReview("pending-revision", "implementation.revision.review", "text" to text)
                                else {
                                    val fields = mutableListOf<Pair<String, Any?>>("step" to actualIndex, "substep" to substep, "text" to text)
                                    if (zone != null) fields += listOf("path" to zone.path, "hunk" to zone.index)
                                    if (invocations.isNotEmpty()) fields += "skills" to invocations
                                    sendReview("pending-step", "implementation.review", *fields.toTypedArray())
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    confirm?.let { pending -> Confirm(pending.title, pending.body, pending.accept, { confirm = null }, pending.approval, pending.run) }
}

private fun MobileState.canUseImplementation(previous: MobileState) = sessionReady && implementationView &&
    endpoint == previous.endpoint && sessionId == previous.sessionId

private suspend fun fetchVersions(controller: MobileController, session: String, count: Int): List<Record> {
    val result = controller.implementation("implementation.history", "all" to true)
    val versions = result.items("implementations")
    require(result.kind == "implementation.history" && result.str("sessionId") == session && versions.size == count - 1) { "Versions changed while loading. Select a version again." }
    return versions
}

private val TimelineRow?.showsProgress get() = this is ActivityRow || compactionStarted || checkpoint

@Composable
internal fun EvidenceActivity(item: Record, active: Boolean, state: MobileState, controller: MobileController) {
    val rows = remember(item) { project(item.items("activity")) }
    val last = rows.lastOrNull()
    val working = active && state.retry.isEmpty()
    val waits = remember(rows, active) { if (active) waitStatuses(rows) else emptyMap() }
    val activeRow = if (last is ActivityRow) rows.activeActivity(waits.isNotEmpty()) else last
    val clock = if (working && state.sessionReady) state.implementationObservedAt?.minus(
        (state.implementation.long("active_duration_ms") ?: 0).milliseconds) else null
    Column {
        for ((index, row) in rows.withIndex()) key(row.key) {
            TimelineGap(rows.getOrNull(index - 1), row)
            EvidenceRow(row, working && row === activeRow, state, controller, state.compactionAttempt, clock, showWaits = false)
        }
        for ((id, label) in waits) key(id) { WaitStatus(label, last?.mode.orEmpty()) }
    }
    if (working && waits.isEmpty() && !last.showsProgress) {
        EvidenceRow(ActivityRow("pending:activity"), true, state, controller, clock = clock)
    }
}

@Composable
private fun LoadReviewThread(state: MobileState, controller: MobileController, branch: String) {
    if (branch.isEmpty() || branch in state.threads) return
    val load = remember(branch) { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    suspend fun fetch() = load.run {
        val result = controller.ask("btw.history", "sessionId" to state.sessionId, "branchId" to branch)
        require(result.kind == "btw.listed" && branch in controller.state.value.threads) { "The saved review is unavailable." }
        result
    }
    LaunchedEffect(state.sessionReady, branch) { if (state.sessionReady) fetch() }
    if (load.busy) Progress("Loading saved review…")
    Failure(load.error)
    if (load.error.isNotEmpty()) TextButton(onClick = { scope.launch { fetch() } }, enabled = state.sessionReady && !load.busy) { Text("Retry review load") }
}

@Composable
private fun ReviewConversation(state: MobileState, controller: MobileController, title: String, branch: String, running: Boolean,
                               enabled: Boolean, onSettings: (Screen) -> Unit, skills: Boolean, target: ReviewDraftTarget,
                               close: () -> Unit, selection: String, expanded: Boolean, toggle: () -> Unit,
                               accept: () -> Unit, decline: () -> Unit,
                               onAccepted: suspend (String, List<Record>) -> Unit) {
    val drafts by controller.reviewDrafts.collectAsState()
    val current = drafts[target] ?: Draft()
    val draft = current.text
    var input by remember(target) { mutableStateOf(TextFieldValue(draft, TextRange(draft.length))) }
    var focused by remember(target) { mutableStateOf(false) }
    val catalog = remember(state.info["skills"], current.commands, skills) {
        if (current.commands) CommandCatalog(if (skills) state.info.items("skills") else emptyList(), reviewSettings.keys) else null
    }
    LaunchedEffect(draft) { if (input.text != draft) input = TextFieldValue(draft, TextRange(draft.length)) }
    fun edit(text: String) = controller.editReviewDraft(target, current.copy(text = text))
    val send = remember(target) { LoadState<Unit>() }
    val thread = state.threads[branch]
    val ready = enabled && !running && !send.busy && (branch.isEmpty() || thread != null)
    val rows = remember(thread?.messages) { project(thread?.messages.orEmpty()) }
    val live = thread?.branch?.str("status") == "running" && thread.retry.isEmpty()
    val list = rememberLazyListState()
    val proposal = state.implementation.str("proposed_rework")
    val candidate = state.implementation.str("proposed_plan_markdown")
    val revision = state.implementation.flag("revision_planning")
    val decision = proposal.isNotBlank()
    FollowLatest(list, true, rows.lastOrNull()?.key, rows.size + if (decision) 1 else 0)
    fun submit() {
        val trimmed = draft.trim()
        val command = if (current.commands) trimmed.takeWhile { !it.isWhitespace() } else ""
        val invocations = if (current.commands && skills) skillChain(draft, state.info.items("skills")) else emptyList()
        if (command in reviewSettings && command == trimmed) { edit(""); onSettings(reviewSettings.getValue(command)) }
        else if (command.startsWith('/') && (command in nativeCommands || invocations.isEmpty())) {
            send.error = "This command is not available in read-only review."
        } else controller.task { send.run {
            require(controller.state.value.canUseImplementation(state)) { "This implementation is no longer attached." }
            onAccepted(draft, invocations)
            if (controller.reviewDrafts.value[target] == current) edit("")
        } }
    }
    val dictation = if (enabled) rememberDictation(state, controller, current, input, target) { value, commands ->
        input = value
        controller.editReviewDraft(target, Draft(value.text, commands = commands))
    } else null
    Column(Modifier.fillMaxSize().background(ImplementationSide)) {
        HorizontalDivider(color = ImplementationGutter)
        Row(Modifier.fillMaxWidth().background(Slate).padding(start = 14.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            ChatIcon.Review.Draw(Lagoon)
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ChatIcon.Lock.Draw(SosColors.onSurfaceVariant, Modifier.size(14.dp))
            Muted("Read-only")
            ImplementIcon(ChatIcon.Right, if (expanded) "Show code" else "Expand review", rotation = if (expanded) 90f else -90f, click = toggle)
            ImplementIcon(ChatIcon.Close, "Close review", click = close)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(13.dp)) {
            item(key = "review-context") {
                LoadReviewThread(state, controller, branch)
                if (rows.isEmpty() && branch.isEmpty() && !decision) Muted("Ask about the selected result or request a correction. Your question includes the current selection.")
            }
            itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                TimelineGap(rows.getOrNull(index - 1), row)
                EvidenceRow(row, live && index == rows.lastIndex, state, controller)
            }
            if (decision) item(key = "review-decision") {
                Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(CompactShape).background(Slate)
                    .border(1.dp, ImplementationGutter, CompactShape).leadingRule(Sand).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(when {
                        revision -> "Accept revised plan?"
                        candidate.isNotBlank() -> "Discuss revised plan?"
                        else -> "Accept step corrections?"
                    }, color = Sand, style = MaterialTheme.typography.titleMedium)
                    Markdown(proposal)
                    if (candidate.isNotBlank()) Folding("Candidate plan", initial = revision) { Markdown(candidate) }
                    Muted(if (!revision && candidate.isNotBlank()) "Discussion does not start construction."
                        else "Accept starts corrections; human validation is still required.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val discuss = !revision && candidate.isNotBlank()
                        ImplementAction(if (discuss) "Discuss revised plan" else "Accept", ready, Modifier.weight(1f),
                            ChatIcon.Check, approval = if (discuss) null else true, click = accept)
                        ImplementAction("Decline", ready, Modifier.weight(1f), ChatIcon.Close, approval = false, click = decline)
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (thread?.retry?.isNotEmpty() == true) RetryNotice(thread.retry)
            else if (running && !(live && rows.lastOrNull().showsProgress)) Progress("Reviewing…", Lagoon)
            Failure(thread?.branch?.str("error").orEmpty())
            Failure(send.error)
            if (!current.commands) Muted("Literal text · slash actions disabled")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChatIcon.Code.Draw(Lagoon, Modifier.size(15.dp))
                Text(selection, color = SosColors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            }
            if (dictation?.recording != null) dictation.LiveDraft(input)
            else Column(Modifier.fillMaxWidth().clip(CompactShape).background(Control).leadingRule(SaneModeColor)
                .padding(start = 13.dp, end = 6.dp, top = 7.dp, bottom = 4.dp)) {
                Box {
                    if (focused && catalog != null) CommandSuggestions(input, catalog) { input = it; edit(it.text) }
                    BasicTextField(input, { input = it; edit(it.text) }, Modifier.fillMaxWidth().heightIn(min = 32.dp, max = 96.dp)
                        .onFocusChanged { focused = it.isFocused }.semantics { contentDescription = "Review message" },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = SosColors.onSurface), cursorBrush = SolidColor(Lagoon),
                        visualTransformation = catalog.draftColors(input, focused), decorationBox = { inner ->
                            if (input.text.isEmpty()) Text("Write a message", color = SosColors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                            inner()
                        })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (running) Button(onClick = {
                        controller.task { if (controller.state.value.canUseImplementation(state)) controller.implementation("implementation.review.cancel") }
                    }, enabled = state.sessionReady, colors = decisionButtonColors(true), shape = CompactShape,
                        modifier = Modifier.semantics { contentDescription = "Stop review" }) { Text("Cancel") }
                    else Text("Sane", Modifier.background(SaneModeColor, CompactShape).padding(horizontal = 11.dp, vertical = 5.dp),
                        color = Ink, style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.weight(1f))
                    dictation?.Button()
                    FilledIconButton(onClick = ::submit, enabled = ready && draft.isNotBlank() && (!decision || revision),
                        modifier = Modifier.size(40.dp).semantics { contentDescription = "Send to review" }) {
                        ChatIcon.Up.Draw(LocalContentColor.current)
                    }
                }
            }
        }
    }
}

@Composable
private fun SavedReview(evidence: MobileState, controller: MobileController, id: String, review: SideThread?,
                        step: Record, historical: Boolean) {
    Folding("Saved step review", "Read only") {
        if (historical && step.str("review_end").isEmpty() && !step.obj("whole").flag("reviewed")) {
            Muted("This version has no saved review boundary.")
        } else {
            LoadReviewThread(evidence, controller, id)
            val saved = if (historical) review?.frozenReview(step) else review
            if (saved != null) ReadReviewThread(saved, evidence, controller)
            else if (review != null) Muted("The saved review boundary is unavailable.")
        }
    }
}

@Composable
private fun ReadReviewThread(thread: SideThread, state: MobileState, controller: MobileController) {
    val rows = remember(thread.messages) { project(thread.messages) }
    val running = thread.branch.str("status") == "running" && thread.retry.isEmpty()
    Column {
        for ((index, row) in rows.withIndex()) key(row.key) {
            TimelineGap(rows.getOrNull(index - 1), row)
            EvidenceRow(row, running && index == rows.lastIndex, state, controller)
        }
    }
    if (thread.retry.isNotEmpty()) RetryNotice(thread.retry)
    Failure(thread.branch.str("error"))
}

@Composable
private fun EvidenceRow(row: TimelineRow, active: Boolean, state: MobileState, controller: MobileController, attempt: String = "",
                        clock: kotlin.time.TimeMark? = null, showWaits: Boolean = true) {
    when (row) {
        is MessageRow -> if (active && row.compactionStarted) CompactionDrawer(row.mode, attempt = attempt) else {
            MessageCard(row)
            if (active && row.checkpoint) ActivityCard(ActivityRow("pending:activity", mode = row.mode), state, controller, mutable = false, active = true)
        }
        is ActivityRow -> ActivityCard(row, state, controller, mutable = false, active = active, turnStart = clock, showWaits = showWaits)
    }
}
