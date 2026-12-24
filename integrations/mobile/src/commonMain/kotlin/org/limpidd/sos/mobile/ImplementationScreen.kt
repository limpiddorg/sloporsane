package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val StepSummary = -1
private const val TechnicalValidation = -2

@Composable
internal fun ImplementationScreen(state: MobileState, controller: MobileController, onParent: () -> Unit, onSettings: (Screen) -> Unit) {
    key(state.sessionId) { ImplementationWorkspace(state, controller, onParent, onSettings) }
}

@Composable
private fun ImplementationWorkspace(state: MobileState, controller: MobileController, onParent: () -> Unit, onSettings: (Screen) -> Unit) {
    val live = state.implementation
    val versionCount = live.int("version_count")?.coerceAtLeast(1) ?: 1
    val history = remember(state.sessionId) { LoadState<List<Record>>() }
    val action = remember { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    var pastVersion by rememberSaveable { mutableStateOf<Int?>(null) }
    val version = pastVersion ?: versionCount
    var page by rememberSaveable { mutableStateOf("step") }
    var step by rememberSaveable { mutableIntStateOf(-1) }
    var item by rememberSaveable { mutableIntStateOf(StepSummary) }
    var reviewing by rememberSaveable { mutableStateOf(false) }
    var showRevision by rememberSaveable { mutableStateOf(false) }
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
    val defaultStep = if (shown.str("status") in setOf("interrupted", "failed")) shown.int("work_step") ?: 0 else 0
    val actualIndex = (if (step < 0) defaultStep else step).coerceIn(0, (built.size - 1).coerceAtLeast(0))
    val current = built.getOrNull(actualIndex) ?: emptyRecord
    val definition = definitions.getOrNull(actualIndex) ?: emptyRecord
    val parts = current.items("substeps")
    val selectedItem = when (item) {
        StepSummary -> current.obj("whole")
        TechnicalValidation -> current.obj("validation")
        else -> parts.getOrNull(item) ?: emptyRecord
    }
    val conclusion = built.isNotEmpty() && built.all { it.obj("whole").flag("complete") }
    val allReviewed = live.str("status") == "completed" && live.items("steps").let { it.isNotEmpty() && it.all { row -> row.obj("whole").flag("reviewed") } }
    val proposal = live.str("proposed_rework")
    val revisedPlan = live.str("proposed_plan_markdown")
    val revision = live.long("revision") ?: 0L
    val reviewStep = live.int("review_step") ?: 0
    val stage = live.str("status")
    val workStep = live.int("work_step") ?: 0
    val activeStep = !archived && actualIndex == workStep && stage == "running"
    val revising = preparingCorrection || stage == "revising"
    val base = if (current.str("repository_tree").isNotEmpty()) current else built.firstOrNull { it.str("repository_tree").isNotEmpty() } ?: emptyRecord
    val zones = remember(selectedItem) { selectedItem.items("diffs").flatMap(::diffHunks).sortedWith(compareBy({ it.order == null }, { it.order ?: 0 })) }
    val positions = remember(state.sessionId) { mutableStateMapOf<Triple<Int, Int, Int>, Int>() }
    val position = Triple(version, actualIndex, item)
    val zoneIndex = (positions[position] ?: 0).coerceIn(0, (zones.size - 1).coerceAtLeast(0))
    val zone = zones.getOrNull(zoneIndex)
    val canReview = !archived && !revising && actualIndex == reviewStep && current.obj("whole").flag("complete") && !current.obj("whole").flag("reviewed") && item != TechnicalValidation
    val reviewId = current.str("review_branch")
    val revisionId = live.str("revision_branch")
    val review = state.threads[reviewId]
    val revisionThread = state.threads[revisionId]
    fun running(thread: SideThread?, id: String) = thread?.branch?.str("status") == "running" || id in pendingReview
    val liveReviewId = live.items("steps").getOrNull(reviewStep)?.str("review_branch").orEmpty()
    val reviewRunning = running(state.threads[liveReviewId], liveReviewId) || pendingReview.isNotEmpty()
    val revisionRunning = running(revisionThread, revisionId) || pendingReview.isNotEmpty()
    val evidence = if (archived) state.copy(groupDetails = emptyMap(), itemDetails = emptyMap(), decisions = emptyMap(), manualApprovals = emptyMap()) else state

    LaunchedEffect(state.threads, online) {
        if (!online) pendingReview.clear()
        else pendingReview.toMap().forEach { (id, previous) ->
            val incoming = state.threads[id] ?: return@forEach
            if (incoming.messages != previous || incoming.branch.str("status") == "running") pendingReview.remove(id)
        }
    }
    LaunchedEffect(versionCount) {
        if (preparingCorrection) preparingCorrection = false
    }
    LaunchedEffect(stage, workStep, shown.isNotEmpty()) {
        if (shown.isNotEmpty() && !archived && stage in setOf("interrupted", "failed") && page == "step" && step >= built.size) step = workStep
    }
    LaunchedEffect(version, versionCount, online) {
        if (version < versionCount && online && history.value?.getOrNull(version - 1) == null)
            history.run { fetchVersions(controller, state.sessionId, versionCount) }
    }
    var elapsed by remember(state.sessionId) { mutableLongStateOf(0) }
    LaunchedEffect(state.implementationObservedAt, online) {
        val clock = state.implementationObservedAt
        val duration = live.long("active_duration_ms") ?: 0
        elapsed = duration
        if (clock != null && stage == "running" && online) while (true) {
            elapsed = duration + clock.elapsedNow().inWholeMilliseconds
            delay(1_000)
        }
    }

    fun select(index: Int, which: Int = StepSummary) { step = index; item = which; page = "step" }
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
            allReviewed && !state.archive && !state.busy -> controller.task { controller.switchImplementation("implementation.close") }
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
                if (next.all { it.obj("whole").flag("reviewed") }) page = "conclusion"
                else select(actualIndex + 1)
            }
        })
    }
    fun rework() {
        reviewing = false; showRevision = false; select(reviewStep)
        preparingCorrection = true
        controller.task {
            action.run {
                try {
                    require(controller.state.value.canUseImplementation(state)) { "This implementation is no longer attached." }
                    controller.implementation("implementation.rework", "revision" to revision)
                }
                catch (e: Exception) { showRevision = live.flag("revision_planning"); reviewing = !showRevision; throw e }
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

    ScreenColumn {
        Panel(color = Ink) {
            Section("Implement", when { archived -> "Archived version · Read only"; autoPlan -> "Automatic planning in Sane"; else -> if (live.str("pace") == "everything") "Everything" else "Step by step" })
            FlowActions {
                TextButton(onClick = ::navigateDiscussion, enabled = !action.busy) { Text(if (allReviewed && !state.archive) "Close to Discussion" else "Discussion") }
                if (!state.archive && state.busy && !revising) OutlinedButton(onClick = {
                    confirm = ActionConfirmation("Stop ${if (autoPlan) "planning" else "construction"}?", "Completed evidence is kept. Continue explicitly when you are ready.", "Stop") { controller.cancel() }
                }, enabled = online && state.work != Work.CANCELLING) { Text("Stop", color = Rose) }
                if (!archived && stage in setOf("interrupted", "failed") && proposal.isBlank()) Button(onClick = {
                    select(workStep); request("implementation.resume")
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
            else -> {
                Panel {
                    Folding("Steps and versions", when (page) {
                        "plan" -> "Implementation plan"
                        "conclusion" -> "Conclusion"
                        else -> definition.str("title")
                    }, initial = true) {
                    if (versionCount > 1 || revising) FlowActions {
                        OutlinedButton(onClick = { pastVersion = version - 1; page = "plan"; item = StepSummary; reviewing = false; showRevision = false }, enabled = version > 1 && !action.busy && !history.busy && !revising) { Text("Previous version") }
                        Text("Version ${if (revising && version == versionCount) version + 1 else version}", color = Sky, modifier = Modifier.padding(vertical = 12.dp))
                        OutlinedButton(onClick = { pastVersion = (version + 1).takeIf { it < versionCount }; page = "plan"; item = StepSummary; reviewing = false; showRevision = false }, enabled = version < versionCount && !action.busy && !history.busy) { Text("Next version") }
                    }
                    FilterChip(page == "plan", onClick = { page = "plan"; showRevision = false }, label = { Text("Implementation plan") })
                    for ((index, plan) in definitions.withIndex()) {
                        val builtStep = built.getOrNull(index) ?: emptyRecord
                        val whole = builtStep.obj("whole")
                        val inspected = page == "step" && index == actualIndex
                        val active = !archived && index == workStep && stage == "running"
                        FilterChip(inspected, onClick = { select(index); showRevision = false }, enabled = !action.busy,
                            label = { Text("${index + 1}. ${plan.str("title")}", color = when { whole.flag("reviewed") -> SaneModeColor; inspected || whole.flag("complete") || active -> MaterialTheme.colorScheme.onSurface; else -> MaterialTheme.colorScheme.onSurfaceVariant }) },
                            modifier = Modifier.fillMaxWidth())
                        if (whole.flag("complete")) Muted(performance(whole), Modifier.padding(start = 16.dp))
                        if (active) Muted(if (builtStep.flag("preparing")) "Preparing" else "${builtStep.items("substeps").count { it.flag("finalized") }}/${plan.items("substeps").size} finalized · ${duration(elapsed)}",
                            Modifier.padding(start = 16.dp))
                        if (inspected && whole.flag("complete")) FlowActions {
                            for ((sub, def) in plan.items("substeps").withIndex()) {
                                val part = parts.getOrNull(sub) ?: emptyRecord
                                FilterChip(item == sub, onClick = { item = sub }, enabled = part.flag("complete") && !action.busy,
                                    label = { Text("${sub + 1}. ${def.str("title")}", textDecoration = if (part.flag("unnecessary")) TextDecoration.LineThrough else null) })
                            }
                            if (builtStep.obj("validation").flag("started")) FilterChip(item == TechnicalValidation,
                                onClick = { item = TechnicalValidation }, label = { Text("Technical validation") })
                        }
                    }
                    if (conclusion) FilterChip(page == "conclusion", onClick = { page = "conclusion"; showRevision = false }, label = { Text("Conclusion") })
                    if (history.busy) Progress("Loading version…")
                    Failure(history.error)
                    if (history.error.isNotEmpty() && version < versionCount) TextButton(onClick = {
                        scope.launch { history.run { fetchVersions(controller, state.sessionId, versionCount) } }
                    }, enabled = online && !history.busy) { Text("Retry version load") }
                    }
                }
                if (!archived && proposal.isNotBlank()) Panel(color = MaterialTheme.colorScheme.primaryContainer) {
                    Section(if (revisedPlan.isBlank()) "Correction proposal" else "Revised plan proposal", "Read-only review proposes changes. Only accepting starts new construction.")
                    Markdown(proposal)
                    if (revisedPlan.isNotBlank() && !showRevision) Folding("Read proposed plan") { Markdown(revisedPlan) }
                    FlowActions {
                        val enabled = online && !action.busy && !reviewRunning && !revisionRunning && !revising
                        Button(onClick = {
                            if (revisedPlan.isBlank()) rework()
                            else if (live.flag("revision_planning")) showRevision = true
                            else request("implementation.revision.open", "revision" to revision, confirmed = { showRevision = true; reviewing = false })
                        }, enabled = enabled, colors = if (revisedPlan.isBlank()) decisionButtonColors(approved = true) else ButtonDefaults.buttonColors()) {
                            Text(if (revisedPlan.isBlank()) "Accept correction" else "Discuss revised plan")
                        }
                        if (showRevision && live.flag("revision_planning")) Button(onClick = { rework() }, enabled = enabled,
                            colors = decisionButtonColors(approved = true)) { Text("Accept revised plan & correct") }
                        OutlinedButton(onClick = { request("implementation.rework.reject", "revision" to revision, confirmed = { showRevision = false }) },
                            enabled = enabled, colors = ButtonDefaults.outlinedButtonColors(contentColor = SlopModeColor)) { Text("Decline") }
                    }
                }
                if (!archived && showRevision && live.flag("revision_planning")) {
                    ReviewConversation(state, controller, "Revise the candidate plan", revisionId, revisionRunning, online && !action.busy,
                        target = ReviewDraftTarget(state.endpoint, state.sessionId, version, "revision-plan"), onSettings = onSettings,
                        skills = false, close = { showRevision = false }, candidate = revisedPlan, acceptRevision = ::rework,
                        onAccepted = { text, _ -> sendReview("pending-revision", "implementation.revision.review", "text" to text) })
                }
                if (shown.isNotEmpty()) when (page) {
                    "plan" -> Panel { Section("Accepted implementation plan"); Markdown(shown.str("accepted_plan_markdown")) }
                    "conclusion" -> if (conclusion) Panel {
                        Section("Conclusion")
                        Markdown(shown.str("conclusion").ifBlank { definitions.zip(built).joinToString("\n\n") { (plan, step) -> "## ${plan.str("title")}\n\n${step.obj("whole").str("explanation")}" } })
                        if (allReviewed && !archived) Button(onClick = ::navigateDiscussion, enabled = online && !action.busy && !state.busy) { Text("Close implementation") }
                    }
                    else -> if (current.isNotEmpty()) {
                        StepContent(definition, current, item, activeStep, revising && actualIndex == reviewStep, evidence, controller)
                        SnapshotChanges(state, controller, actualIndex, version, base, selectedItem.items("diffs"), zone?.path) { path ->
                            val target = zones.indexOfFirst { it.path == path }
                            if (target >= 0) positions[position] = target
                        }
                        if (zone != null) DiffInspection(zone, zoneIndex, zones.size, explain, { explain = !explain },
                            ask = if (canReview) ({ reviewing = true }) else null) { positions[position] = it }
                        if (canReview) Panel(color = Ink) {
                            Section("Human validation", "Review is read only. Validating imports the preserved step into the original workspace.")
                            val available = online && !action.busy && proposal.isBlank()
                            if (item in parts.indices && !parts[item].skipped()) {
                                val reviewed = parts[item].flag("reviewed")
                                TextButton(onClick = { validate(item) }, enabled = available,
                                    colors = ButtonDefaults.textButtonColors(contentColor = decisionColor(!reviewed))) {
                                    Text(if (reviewed) "Unmark substep" else "Mark substep reviewed")
                                }
                            }
                            Folding("Substep recap") {
                                definition.items("substeps").forEachIndexed { index, plan ->
                                    val part = parts.getOrNull(index) ?: emptyRecord
                                    Text("${index + 1}. ${plan.str("title")}", color = if (part.flag("reviewed")) SaneModeColor else MaterialTheme.colorScheme.onSurface)
                                    Markdown(part.str("explanation").ifBlank { if (part.skipped()) "No remaining change to validate." else plan.str("intention") })
                                }
                            }
                            FlowActions {
                                OutlinedButton(onClick = { reviewing = true }) { Text(if (reviewRunning) "Review in progress" else "Open review") }
                                Button(onClick = {
                                    if (parts.any { !it.flag("reviewed") && !it.skipped() }) confirm = ActionConfirmation("Validate all substeps?", "Some substeps are still unchecked. Validate them and import this step into the original workspace?", "Validate & import", approval = true) { validate(parts.size) }
                                    else validate(parts.size)
                                }, enabled = available && !reviewRunning, colors = decisionButtonColors(approved = true)) {
                                    Text(if (action.busy) "Validating…" else "Validate step")
                                }
                            }
                        }
                        if (reviewing && canReview) key(actualIndex) {
                            ReviewConversation(state, controller, "Read-only step review", reviewId, reviewRunning, online && !action.busy,
                                target = ReviewDraftTarget(state.endpoint, state.sessionId, version, current.str("identity")),
                                onSettings = onSettings, skills = true, close = { reviewing = false },
                                selection = zone?.let { "${it.path} · hunk ${it.index + 1}" }.orEmpty(), onAccepted = { text, invocations ->
                                    val fields = mutableListOf<Pair<String, Any?>>("step" to actualIndex, "substep" to if (item == StepSummary) parts.size else item, "text" to text)
                                    if (zone != null) fields += listOf("path" to zone.path, "hunk" to zone.index)
                                    if (invocations.isNotEmpty()) fields += "skills" to invocations
                                    sendReview("pending-step", "implementation.review", *fields.toTypedArray())
                                })
                        } else if (reviewId.isNotEmpty() && !canReview) key(version, actualIndex, reviewId) {
                            Panel {
                                Folding("Saved step review", "Read only") {
                                    val historical = version < versionCount
                                    if (historical && current.str("review_end").isEmpty() && !current.obj("whole").flag("reviewed")) {
                                        Muted("This version has no saved review boundary.")
                                    } else {
                                        LoadReviewThread(state, controller, reviewId)
                                        val saved = if (historical) review?.frozenReview(current) else review
                                        if (saved != null) ReadReviewThread(saved, evidence, controller)
                                        else if (review != null) Muted("The saved review boundary is unavailable.")
                                    }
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

private fun Record.skipped() = flag("unnecessary") || (flag("complete") && items("diffs").isEmpty())
private fun performance(item: Record) = listOf(duration(item.long("duration_ms")), throughput(item.obj("model_statistics"))).filter(String::isNotBlank).joinToString(" · ")

@Composable
private fun StepContent(plan: Record, built: Record, selected: Int, active: Boolean, revising: Boolean, state: MobileState, controller: MobileController) {
    val whole = built.obj("whole")
    val validation = built.obj("validation")
    val parts = built.items("substeps")
    val definitions = plan.items("substeps")
    val sub = parts.getOrNull(selected)
    val def = definitions.getOrNull(selected)
    Panel {
        Section(def?.str("title") ?: if (selected == TechnicalValidation) "Validating the step" else plan.str("title"))
        if ((revising || built.flag("preparing")) && state.retry.isEmpty()) Progress("Preparing…", Lagoon)
        if (selected == StepSummary) {
            val correction = built.str("correction_request")
            Markdown(correction.ifBlank { whole.str("explanation").ifBlank { plan.str("objective") } })
            val count = parts.count { it.flag("finalized") || it.flag("complete") }
            Muted("$count / ${definitions.size} finalized")
            if (definitions.isNotEmpty()) LinearProgressIndicator(progress = { (count.toFloat() / definitions.size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            for ((index, definition) in definitions.withIndex()) {
                val part = parts.getOrNull(index) ?: emptyRecord
                Text("${index + 1}. ${definition.str("title")}", textDecoration = if (part.flag("unnecessary")) TextDecoration.LineThrough else null)
                if (part.flag("unnecessary")) Muted("Previous changes make this substep unnecessary.")
                else if (part.str("explanation").isNotBlank()) Markdown(part.str("explanation"))
                else if (part.flag("started")) Markdown(definition.str("intention"))
                EvidenceActivity(part, active && state.implementation.int("work_substep") == index && !built.flag("preparing"), state, controller)
            }
            if (validation.flag("started")) {
                Muted("Validating the step")
                EvidenceActivity(validation, active && !validation.flag("complete"), state, controller)
            }
        } else if (selected == TechnicalValidation) EvidenceActivity(validation, active && !validation.flag("complete"), state, controller)
        else if (sub != null) {
            Markdown(sub.str("explanation").ifBlank { def?.str("intention").orEmpty() })
            EvidenceActivity(sub, false, state, controller)
        }
    }
}

private val TimelineRow?.showsProgress get() = this is ActivityRow || compactionStarted || checkpoint

@Composable
private fun EvidenceActivity(item: Record, active: Boolean, state: MobileState, controller: MobileController) {
    val rows = remember(item) { project(item.items("activity")) }
    val last = rows.lastOrNull()
    val working = active && state.retry.isEmpty()
    Column {
        for ((index, row) in rows.withIndex()) key(row.key) {
            TimelineGap(rows.getOrNull(index - 1), row)
            EvidenceRow(row, working && row === last, state, controller, state.compactionAttempt)
        }
    }
    if (working && !last.showsProgress) Progress("Working…", Lagoon)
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
                               close: () -> Unit, selection: String = "", candidate: String = "", acceptRevision: (() -> Unit)? = null,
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
    FollowLatest(list, true, rows.lastOrNull()?.key, rows.size)
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.96f).widthIn(max = 720.dp).fillMaxHeight(0.94f), shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Section(title, selection) }
                    TextButton(onClick = close) { Text("Back to changes") }
                }
                HorizontalDivider()
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
                    item(key = "review-context") {
                        if (candidate.isNotBlank()) Folding("Candidate plan") { Markdown(candidate) }
                        else if (state.implementation.str("proposed_rework").isNotBlank()) Muted("A correction proposal is available in Implement.")
                        LoadReviewThread(state, controller, branch)
                        if (rows.isEmpty() && branch.isEmpty()) Muted("Review does not edit files. Ask about the selected result or request a correction.")
                    }
                    itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                        TimelineGap(rows.getOrNull(index - 1), row)
                        EvidenceRow(row, live && index == rows.lastIndex, state, controller)
                    }
                }
                if (thread?.retry?.isNotEmpty() == true) RetryNotice(thread.retry)
                else if (running && !(live && rows.lastOrNull().showsProgress)) Progress("Reviewing…", Lagoon)
                Failure(thread?.branch?.str("error").orEmpty())
                Failure(send.error)
                val dictation = if (enabled) rememberDictation(state, controller, current, input, target) { value, commands ->
                    input = value
                    controller.editReviewDraft(target, Draft(value.text, commands = commands))
                } else null
                if (dictation?.recording != null) dictation.LiveDraft(input)
                else Box {
                    if (focused && catalog != null) CommandSuggestions(input, catalog) { input = it; edit(it.text) }
                    TextField(input, { input = it; edit(it.text) }, Modifier.fillMaxWidth().heightIn(max = 132.dp).onFocusChanged { focused = it.isFocused },
                        visualTransformation = catalog.draftColors(input, focused),
                        label = { Text("Review question or request") }, minLines = 2, colors = fieldColors(),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
                }
                if (!current.commands) Muted("Literal text · slash actions disabled")
                if (dictation?.recording == null) FlowActions {
                    dictation?.Button()
                    Button(onClick = {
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
                    }, enabled = ready && draft.isNotBlank()) { Text("Send to review") }
                    if (running) TextButton(onClick = {
                        controller.task { if (controller.state.value.canUseImplementation(state)) controller.implementation("implementation.review.cancel") }
                    }, enabled = state.sessionReady) { Text("Stop review", color = Rose) }
                    if (acceptRevision != null) OutlinedButton(onClick = acceptRevision, enabled = ready,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SaneModeColor)) { Text("Accept revised plan & correct") }
                }
            }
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
private fun EvidenceRow(row: TimelineRow, active: Boolean, state: MobileState, controller: MobileController, attempt: String = "") {
    when (row) {
        is MessageRow -> if (active && row.compactionStarted) CompactionDrawer(row.mode, attempt = attempt) else {
            MessageCard(row)
            if (active && row.checkpoint) ActivityCard(ActivityRow("pending:activity", mode = row.mode), state, controller, mutable = false, active = true)
        }
        is ActivityRow -> ActivityCard(row, state, controller, mutable = false, active = active)
    }
}
