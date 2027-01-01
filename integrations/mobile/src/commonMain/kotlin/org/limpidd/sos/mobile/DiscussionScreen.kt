@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.logo_white
import org.limpidd.sos.mobile.resources.openai
import org.limpidd.sos.mobile.resources.session_anchor
import org.jetbrains.compose.resources.painterResource

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

@Composable
private fun ReplyWatchAnchor(state: MobileState, controller: MobileController, active: Boolean, modifier: Modifier) {
    val turn = state.replyWatchId
    if (turn.isBlank() || state.sessionId.isBlank() || state.work != Work.RUNNING || !state.connected ||
        state.archive || state.implementationView || state.restoring) return
    val target = ReplyTarget(state.endpoint, state.sessionId)
    val available by remember(target, turn, state.requestingWatch) {
        derivedStateOf { controller.canWatchReply(target, turn) }
    }
    if (!available) return
    var confirm by remember(target, turn) { mutableStateOf(false) }
    IconButton(onClick = { confirm = true }, enabled = !state.requestingWatch && !state.historyBusy,
        modifier = modifier.semantics { contentDescription = "Notify me when it’s done" }) {
        AnimatedSignal(Res.drawable.session_anchor, Sand, Modifier.size(32.dp), active && !confirm)
    }
    if (confirm) Confirm("Notify me when it’s done?", "Get a notification on this phone for the current reply only.",
        "Notify me", { confirm = false }) { controller.watchReply(target, turn) }
}

@Composable
internal fun DiscussionScreen(
    state: MobileState,
    controller: MobileController,
    command: (String) -> Boolean,
    onParent: () -> Unit,
    onSide: (String) -> Unit,
    onConnect: () -> Unit,
    onSessions: () -> Unit,
    locate: Pair<String, String>?,
    consumeLocate: () -> Unit,
    chatVisible: Boolean = true,
    waveAtlas: WaveAtlas = rememberWaveAtlas(),
    onWorktrees: () -> Unit = {},
    onFolders: () -> Unit = {},
    modeModifier: Modifier = Modifier,
    desktopModifier: Modifier = Modifier,
    currentDraft: () -> Draft = { state.draft },
    currentRecords: () -> List<Record> = { state.records },
    reading: SubsessionNavigation = remember { SubsessionNavigation() },
    onFlow: (String) -> Unit = {},
    onInboxBack: (() -> Unit)? = null,
    onOpenRun: (FlowRun) -> Unit = {},
    crewmateActions: CrewmateActions? = null,
) {
    var showStop by remember { mutableStateOf(false) }
    var showDefaults by remember(state.sessionId) { mutableStateOf(false) }
    var expandDraft by remember(state.sessionId) { mutableStateOf(false) }
    var confirmResend by remember { mutableStateOf(false) }
    val outgoing = state.unconfirmed.takeIf { state.latest && !state.archive && state.submittedDiveValidation == null }
    val running = state.latest && !state.archive && (state.work == Work.RUNNING || outgoing != null)
    val liveCompaction = state.latest && !state.archive && state.connected && !state.restoring && state.compacting
    val prompt = state.bashPrompt
    val generating = running && !liveCompaction && prompt == null && state.retry.isEmpty()
    val turnStart = remember(state.sessionId, state.turnRequestId, running) { kotlin.time.TimeSource.Monotonic.markNow() }
    val timeline = remember(state.endpoint, state.sessionId) { TimelineProjection() }
    val projectedHistory = timeline.update(currentRecords())
    val owner = if (crewmateActions != null) state.crewmateOwner else null
    val completed = state.completedDive
    val dive = owner?.dives?.find { it.sessionId == state.sessionId || state.sessionId.isNotBlank() && it.navigationSessionId == state.sessionId }
    val session = owner?.sessions?.find { it.sessionId == state.sessionId }
    if (owner != null && dive != null && dive.navigationSessionId.isNotBlank() && dive.navigationSessionId == state.sessionId && crewmateActions != null) {
        NavigationJournal(state, controller, owner, dive, projectedHistory, crewmateActions)
        return
    }
    var showActivity by remember(state.sessionId) { mutableStateOf(false) }
    val run = state.flowRun
    val validation = run?.humanValidation == true
    val validationContext = run?.validationContext
    val flow = remember(state.flowState, state.sessionId, projectedHistory) { state.runDiscussion(projectedHistory) }
    val evaluations = flow?.evaluations.orEmpty()
    val projected = remember(flow, projectedHistory, state.latest) { flow?.visibleRows(projectedHistory, state.latest) ?: projectedHistory }
    val checks = remember(state.flowState.runs, dive?.sessionId, projected) {
        dive?.let { DiveChecks(state.flowState.runs, it.sessionId, projected) }
    }
    val resumeRun = state.resumableFlowRun
    val resumeActivity = if (resumeRun?.status == "error" && !resumeRun.switchNode) projected.lastVisibleActivityIndex() else -1
    val planning = state.implementationView && !state.constructing
    val plan = if (planning) state.info.obj("implementation_plan") else emptyRecord
    // The journal gives the plan its position; info owns the current version and readiness.
    val planIndex = remember(projected, plan) {
        if (plan.isEmpty()) -1 else projected.indexOfLast {
            it is MessageRow && it.record["implementation_plan"] is JsonObject && it.record.str("id") == plan.str("id")
        }
    }
    val appendPlan = state.latest && plan.isNotEmpty() && planIndex < 0
    val runComposer = resumeRun != null || state.flowQueueActive || run?.awaitingDecision == true
    val drawers = rememberTurnDrawers(projected, state.latest)
    val markdown = remember(state.endpoint, state.sessionId) { MarkdownCache() }
    val liveWaits = state.latest && state.connected && !state.archive && !state.restoring &&
        (state.work == Work.RUNNING || state.work == Work.CANCELLING)
    val waits = remember(liveWaits, projected, state.liveShells, state.groupDetails) {
        if (liveWaits) waitStatuses(projected, state.liveShells, state.groupDetails) else emptyMap()
    }
    val waiting = waits.isNotEmpty() || drawers.runningAfter(projected.lastOrNull()?.key)
    val rows = remember(projected, generating, outgoing, state.mode, waiting, run?.switchNode) {
        if (run?.switchNode == true) return@remember projected
        if (outgoing == null && (!generating || waiting || projected.lastOrNull() is ActivityRow)) return@remember projected
        buildList(projected.size + 2) {
            addAll(projected)
            if (outgoing != null) add(MessageRow("outgoing:local", outgoing.messageText(),
                obj("role" to "user", "images" to outgoing.images.map { obj("name" to it.name, "mime" to it.mime) }), mode = state.mode))
            if (generating) add(ActivityRow("pending:activity", mode = lastOrNull()?.mode.orEmpty()))
        }
    }
    val activeActivity = if (generating) rows.activeActivity(waits.isNotEmpty()) else null
    if (showActivity && owner != null && dive != null && crewmateActions != null) SettingsPanel("Activity", { showActivity = false }) {
        if (dive.navigationSessionId.isNotBlank()) CrewmateLink("Navigation history", state.sessionReady) {
            crewmateActions.chat(owner.id, false, dive.navigationSessionId)
        }
        val activities = rows.filterIsInstance<ActivityRow>()
        if (activities.isEmpty()) Muted("No activity on this page.")
        for (row in activities) key(row.key) {
            ActivityCard(row, state, controller, mutable = !completed, active = row === activeActivity,
                details = controller::activity, turnStart = turnStart)
        }
    }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val draftFocused = remember { mutableStateOf(false) }
    val dismissOnPullDown = remember(focus) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Observe the drag even at the top of the history, without taking any scroll distance.
                if (source == NestedScrollSource.UserInput && available.y > 0f && draftFocused.value) focus.clearFocus()
                return Offset.Zero
            }
        }
    }
    var forceJump by remember(state.sessionId) { mutableIntStateOf(0) }
    val extras = waits.size + if (state.uncertainSend) 1 else 0
    val desktop = rememberDesktop(controller, if (chatVisible) state.desktopTarget(reading.active, currentRecords()) else null)
    val parentDesktop = desktop.takeIf { reading.active == null }
    val emptyChat = validationContext == null && parentDesktop == null && state.unavailableSession.isEmpty() && !state.implementationView &&
        !state.historyBusy && rows.isEmpty() && evaluations.isEmpty() && extras == 0 && !state.busy && !liveCompaction && state.retry.isEmpty()
    val endIndex = 1 + rows.size + evaluations.size + extras + (parentDesktop?.rowCount ?: 0) + (if (appendPlan) 1 else 0) + if (liveCompaction) 1 else 0
    // A fresh validation starts at the top of the output, even when it spans several screens.
    val followLatest = state.latest && (validationContext == null || rows.isNotEmpty())
    val list = key(state.sessionId) { rememberLazyListState(initialFirstVisibleItemIndex = if (followLatest) endIndex else 0) }
    val lastKey = evaluations.lastOrNull()?.let { "switch:${it.id}:${it.status}" } ?: rows.lastOrNull()?.key
    FollowLatest(list, followLatest, if (liveCompaction) "pending:compaction" else lastKey, endIndex, forceJump)

    LaunchedEffect(markdown, state.detailsEpoch) {
        // Let the first viewport draw before preparing the rest of this history page for scrolling.
        withFrameNanos { }
        val history = if (state.latest) projected.asReversed() else projected
        markdown.prefetch(history.asSequence().filterIsInstance<MessageRow>()
            .filter { it.record.str("role") == "assistant" && !it.checkpoint }
            .map { it.text })
    }

    LaunchedEffect(locate, state.historyBusy, state.connected) {
        val (anchor, pageAnchor) = locate ?: return@LaunchedEffect
        if (state.historyBusy || !state.connected) return@LaunchedEffect
        consumeLocate()
        controller.task {
            fun locateRow() = timeline.update(controller.state.value.records).indexOfFirst { row ->
                row.key == anchor || row is MessageRow && row.record.str("id") in listOf(anchor, pageAnchor)
            }
            var index = locateRow()
            if (index < 0 && pageAnchor.isNotEmpty()) {
                controller.loadPage("before", pageAnchor)
                index = locateRow()
            }
            if (index >= 0) list.requestScrollToItem(index + 1)
        }
    }

    fun page(direction: String) {
        controller.task {
            val anchorItem = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index in 1..rows.size }
            controller.loadPage(direction)
            val index = if (anchorItem != null && (direction == "before" || direction == "after")) {
                timeline.update(controller.state.value.records).indexOfFirst { it.key == anchorItem.key }
            } else -1
            when {
                index >= 0 -> list.requestScrollToItem(index + 1, -(anchorItem?.offset ?: 0).coerceAtMost(0))
                direction == "latest" -> forceJump++
                direction == "before" -> list.requestScrollToItem(0)
            }
        }
    }

    val background = MaterialTheme.colorScheme.background
    val gradient = remember(background) { Brush.verticalGradient(listOf(background, WorkspaceBottom)) }
    val menuFade = remember(background) {
        Brush.verticalGradient(0f to background, 0.35f to background.copy(alpha = 0.96f),
            0.65f to background.copy(alpha = 0.72f), 1f to background.copy(alpha = 0f))
    }
    val menuHeight = when {
        validation || dive != null -> 0.dp
        owner != null -> 16.dp
        else -> 72.dp
    }
    val bottomFade = remember { Brush.verticalGradient(listOf(WorkspaceBottom.copy(alpha = 0f), WorkspaceBottom)) }
    var undoAnchor by remember(state.endpoint, state.sessionId) { mutableStateOf<String?>(null) }
    if (!completed) undoAnchor?.let { anchor ->
        Confirm("Undo this turn?", "Undo this turn and all later turns, including supported file changes?" +
            if (currentDraft().blank) "" else " This also replaces your current draft and attachments.", "Undo", { undoAnchor = null }) {
            controller.task { controller.navigateTurn(false, anchor) }
        }
    }
    val parentHistory = rememberSaveableStateHolder()
    reading.selection?.let { selection ->
        // A child read from an earlier parent turn is historical, even if its ID was reused.
        val latestTurn = currentRecords().lastOrNull {
            "subsessions" in it || it.startsTurn
        }?.obj("subsessions")?.str("turn")
        SubsessionReader(reading, drawers, state, controller, state.sessionId, onSessions,
            state.canPreviewWorkspaceFiles && state.latest && latestTurn == selection.first, desktop)
        return
    }
    @Composable fun menu() {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ConversationMenu(onSessions)
            if (run == null && !state.implementationView && !state.archive) MemoryButton(state, controller)
            if (flow != null && run != null) FlowRunHeader(flow, state.sessionReady && !state.restoring, onFlow, onInboxBack, onOpenRun) {
                controller.task { controller.forkFlow(run) }
            }
        }
    }
    val files = rememberConversationFiles(state, controller)
    var unavailable by remember(state.endpoint, state.sessionId) { mutableStateOf(emptySet<String>()) }
    val target = state.annotationTarget
    var editing by remember(target) { mutableStateOf<AnnotationRequest?>(null) }
    val focusAfterSave = remember(target) { mutableStateOf(false) }
    val annotate: ((AnnotationRequest) -> Unit)? = if (target == null) null else { request -> editing = request }
    val open = turnFileViewer(state, controller, rows, markdown, flow, files = files, unavailable = unavailable, annotate = annotate)
    val imageSlots = files?.slots ?: remember { Semaphore(2) }
    Column(Modifier.fillMaxSize().background(gradient), horizontalAlignment = Alignment.CenterHorizontally) {
        if (owner != null && crewmateActions != null) Column(Modifier.widthIn(max = 832.dp)) {
            CrewmateChatBar(state, controller, owner, session ?: dive, crewmateActions) {
                ReplyWatchAnchor(state, controller, chatVisible, Modifier)
            }
        }
        if (validation && flow != null) Column(Modifier.widthIn(max = 832.dp)) {
            Box(Modifier.padding(start = 6.dp, top = 4.dp)) { menu() }
            if (validationContext == null) ValidationSummary(flow)
        }
        Box(Modifier.weight(1f).widthIn(max = 832.dp).fillMaxWidth().clipToBounds()) {
            parentHistory.ParentTimeline(state = list, modifier = Modifier.fillMaxSize().nestedScroll(dismissOnPullDown),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = menuHeight, bottom = if (state.latest) 36.dp else 56.dp)) {
                item(key = "header") {
                    val reconnect = !state.connected && !state.connecting
                    val older = evaluations.isEmpty() && state.page.flag("hasOlder")
                    val temporary = state.info.flag("ephemeral") && !state.implementationView && !older
                    if (owner != null && dive != null && crewmateActions != null) {
                        DiveDetails(state, owner, dive, crewmateActions, checks?.header.orEmpty()) { showActivity = true }
                    }
                    if (emptyChat && owner != null && state.sessionId.isBlank()) {
                        Column(Modifier.fillParentMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                            ChatIcon.Compass.Draw(Lagoon, Modifier.size(36.dp))
                            Muted(if (state.crewmateSession) "Ask a question or describe a task." else "Describe the objective of this dive.")
                        }
                    } else if (emptyChat && owner == null && !temporary) Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.foundation.Image(painterResource(Res.drawable.logo_white), "SOS", Modifier.size(135.dp), alpha = .17f)
                            if (reconnect) Muted("Open the menu to connect a daemon.")
                        }
                    } else if (reconnect || older || state.unavailableSession.isNotEmpty() || state.implementationView ||
                        state.info.str("active_implementation_id").isNotEmpty()) Panel(Modifier.padding(bottom = 12.dp), color = Ink) {
                        if (reconnect) TextButton(onClick = onConnect) { Text("Reconnect or choose a daemon") }
                        if (state.unavailableSession.isNotEmpty()) {
                            Muted("Any unsent draft stays with its original session. Resume it or explicitly start a new conversation.")
                            FlowActions {
                                TextButton(onClick = controller::retry, enabled = !state.connecting) { Text("Retry reattachment") }
                                TextButton(onClick = onSessions, enabled = state.connected) { Text("Choose a session") }
                            }
                        }
                        if (state.implementationView) {
                            FlowActions {
                                TextButton(onClick = onParent) { Text("Discussion preview") }
                                if (!state.constructing) TextButton(onClick = { controller.task { controller.switchImplementation() } }, enabled = !state.busy) { Text("Back to discussion") }
                            }
                        } else if (state.info.str("active_implementation_id").isNotEmpty()) {
                            TextButton(onClick = { controller.openImplementation("", state.info.str("active_implementation_id")) }, enabled = !state.busy) { Text("Open active implementation") }
                        }
                        if (older) TextButton(onClick = { page("before") }, enabled = state.sessionReady) { Text("Earlier messages") }
                    }
                    if (temporary) Column(Modifier.padding(bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            ChatIcon.TemporaryChat.Draw(MaterialTheme.colorScheme.onSurface, Modifier.size(17.dp))
                            Text("Temporary chat", style = MaterialTheme.typography.titleMedium)
                        }
                        Text("Auto-deletes after 30 seconds with no one connected, no work in progress and no unread notifications.",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!older && validationContext != null) key(state.endpoint, state.sessionId) {
                        ValidationHistory(validationContext, markdown) { entry ->
                            files.takeIf { chatVisible && state.canPreviewOutput(entry) }
                        }
                    }
                }
                itemsIndexed(rows, key = { _, row -> row.key }, contentType = { _, row -> row is ActivityRow }) { index, row ->
                    val planMessage = state.implementationView && row is MessageRow && row.record["implementation_plan"] is JsonObject
                    if (!planMessage || index == planIndex) TimelineGap(rows.getOrNull(index - 1), row)
                    when (row) {
                        is MessageRow -> {
                            val parent = !state.implementationView
                            val openFile = if (files != null && row.rendersWorkspaceLinks) {
                                remember(rows, index, unavailable, open) {
                                    WorkspaceLinks(rows.turnExports(index, unavailable)) { link -> open(row.key, link.offset, null) }
                                }
                            } else null
                            if (index == planIndex) ImplementationPlanDrawer(plan, state, controller)
                            else if (!planMessage) MessageCard(row, markdown, openFile = openFile, flow = flow,
                                crewmateName = owner?.name, pausedCheck = checks?.byMessage?.get(row.key),
                                highlight = state.unseenReply?.takeIf {
                                    chatVisible && state.sessionReady && !state.busy && run == null && it.matches(state.sessionId, row)
                                },
                                files = files.takeIf { chatVisible }, openImage = { number -> open(row.key, number, null) },
                                explanation = if (completed) null else state.changeExplanation(row) { controller.explainChanges(it) }, actions = {
                                val id = row.record.str("id")
                                if (run == null && parent && !state.archive && !id.startsWith("steer_")) {
                                    if (state.sessionId.isBlank() || id.isBlank()) {
                                        // Keep the outgoing message at its confirmed height until turn actions appear.
                                        Spacer(Modifier.height(TurnButtonSize))
                                    } else {
                                        val undo = state.retractable?.takeIf { it.messageId == id }
                                        val seconds = deadlineSeconds(undo?.deadline)
                                        if (undo != null && seconds > 0) {
                                            TextButton(onClick = { controller.retract(id) }, enabled = state.sessionReady && undo.undoId.isEmpty()) {
                                                Text("Undo · ${seconds}s")
                                            }
                                        } else if (!completed) TurnButton(ChatIcon.Undo, "Undo this turn", state.canNavigateTurn) { undoAnchor = id }
                                        if (!completed) TurnButton(ChatIcon.Fork, "Fork from this turn", state.canNavigateTurn) { controller.task { controller.forkTurn(id) } }
                                    }
                                }
                            }) {
                                if (parent && run == null) ObjectiveAt(row.record.str("id"), state, controller, readonly = completed) { showDefaults = true }
                            }
                        }
                        is ActivityRow -> {
                            if (index == resumeActivity && resumeRun != null) {
                                val enabled = state.sessionReady && !state.restoring && !state.sendingChange &&
                                    !state.uncertainSend && deadlineSeconds(state.sendDeadline) == 0
                                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.CenterEnd) {
                                    ConnectionAction("Resume", enabled) {
                                        controller.resumeFlow(resumeRun, quick = true)
                                        focus.clearFocus()
                                        if (state.latest) forceJump++
                                    }
                                }
                            }
                            ActivityCard(row, state, controller, mutable = !state.archive && !completed, active = row === activeActivity,
                                details = controller::activity, turnStart = turnStart, showWaits = false)
                            val screenshots = remember(row) { row.desktopImages().toList() }
                            ImageStack(screenshots.size) { number ->
                                val id = screenshots[number]
                                key(state.endpoint, state.sessionId, state.detailsEpoch, id) {
                                    SharedScreenshot(number + 1, state.sessionReady && !state.restoring && state.sessionId.isNotBlank(),
                                        load = { imageSlots.withPermit { controller.desktopImage(state.sessionId, id) } },
                                        onAvailability = { ok -> unavailable = if (ok) unavailable - id else unavailable + id },
                                        open = { open(row.key, number, it) })
                                }
                            }
                        }
                    }
                    drawers.After(row) { reading.selection = it }
                    if (!completed && row is MessageRow && row.lastPart) {
                        val anchor = row.record.str("id")
                        for (thread in state.threads.values.filter { !it.branch.flag("review") && it.branch.str("anchor") in listOf(row.key, anchor) }) {
                            TextButton(onClick = { onSide(thread.branch.str("id")) }) { Text("Side conversation · ${thread.branch.str("id")}") }
                        }
                    }
                }
                if (run != null) itemsIndexed(evaluations, key = { _, evaluation -> "switch:${evaluation.id}" }) { _, evaluation ->
                    SwitchTurn(run.agentName, evaluation)
                }
                if (appendPlan) item(key = "implementation-plan:${plan.str("id")}") {
                    Spacer(Modifier.height(12.dp))
                    ImplementationPlanDrawer(plan, state, controller)
                }
                if (liveCompaction) item(key = "pending:compaction") {
                    CompactionDrawer(rows.lastOrNull()?.mode.orEmpty(), attempt = state.compactionAttempt)
                }
                if (state.uncertainSend) item(key = "live-status") {
                    Box(Modifier.padding(top = 12.dp)) {
                        Failure("The last send was not confirmed. Check the conversation before resending the restored draft.")
                    }
                }
                if (parentDesktop != null) desktopRows(parentDesktop, state.mode, desktopModifier)
                for ((id, label) in waits) item(key = "wait:$id") {
                    WaitStatus(label, rows.lastOrNull()?.mode ?: state.mode)
                }
                // Scrolling to a message aligns its start, which can leave several screens below it.
                if (state.latest) item(key = "history-end") { Spacer(Modifier.height(0.dp)) }
                else item(key = "later") {
                    TextButton(onClick = { page("after") }, enabled = state.sessionReady) { Text("Later messages") }
                }
            }
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(30.dp).background(bottomFade))
            if (!state.historyBusy && (!state.latest || list.canScrollForward && rows.isNotEmpty())) {
                FilledTonalIconButton(
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = SelectedSurface,
                        contentColor = MaterialTheme.colorScheme.onSurface),
                    onClick = {
                        if (state.latest) scope.launch { list.animateScrollToItem(endIndex) }
                        else page("latest")
                    },
                    enabled = state.latest || state.sessionReady,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)
                        .semantics { contentDescription = "Jump to latest messages" },
                ) { VerticalArrow(Modifier.rotate(180f)) }
            }
            if (!validation && owner == null) Box(Modifier.align(Alignment.TopStart).fillMaxWidth().height(menuHeight).background(menuFade)
                .padding(start = 6.dp, top = 4.dp)) {
                menu()
                if (run == null) ReplyWatchAnchor(state, controller, chatVisible, Modifier.align(Alignment.TopEnd).padding(end = 6.dp))
                if (run == null && state.historyBusy && !state.restoring) {
                    var showBuoy by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { kotlinx.coroutines.delay(300); showBuoy = true }
                    if (showBuoy) Box(Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                        .semantics { contentDescription = "Loading history" }) {
                        LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(24.dp))
                    }
                }
            }
        }
        if (planning && plan.isEmpty() && !state.busy && !state.archive && !completed) {
            Box(Modifier.padding(horizontal = 12.dp)) {
                Panel(color = MaterialTheme.colorScheme.primaryContainer) {
                    TextButton(onClick = { controller.requestPlan() }, enabled = state.canCompose) { Text("Generate implementation plan") }
                }
            }
        }
        if (run == null && prompt == null && !state.archive && !state.compacting && (state.retry.isNotEmpty() || state.busy && !generating)) {
            Box(Modifier.widthIn(max = 832.dp).padding(horizontal = 16.dp, vertical = 4.dp)) {
                when {
                    state.retry.isNotEmpty() -> RetryNotice(state.retry)
                    state.work == Work.SENDING || state.work == Work.CANCELLING -> ChatStatus(state.work.label)
                    else -> Progress(state.work.label, Lagoon)
                }
            }
        }
        // Keep the wave layer visible, but never let scrolling messages show through below the fade.
        Box(Modifier.fillMaxWidth().background(WorkspaceBottom)) {
            if (!state.archive && (run == null || runComposer || prompt != null)) WorkspaceWaves(Modifier.matchParentSize(), chatVisible && prompt == null && !expandDraft && !showStop && !showDefaults, waveAtlas)
            Column(Modifier.widthIn(max = 832.dp).fillMaxWidth().align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
                if (dive?.diveStatus() == "paused" && state.canCompose && !state.busy && state.pendingDiveValidation == null) {
                    PausedDiveNotice()
                }
                if (state.archive) Box(Modifier.padding(16.dp)) { Muted("Archived implementation · Read only") }
                else if (prompt != null) key(state.endpoint, state.sessionId, prompt.str("questionId")) {
                    BashPrompt(prompt, enabled = state.sessionReady && !state.answering) { values ->
                        controller.replyQuestion(prompt.str("questionId"), values = values)
                    }
                }
                else if (run != null) {
                    val resume = resumeRun != null
                    val draft = currentDraft()
                    val workLabel = state.work.label.takeUnless { waits.isNotEmpty() && state.work == Work.RUNNING }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ReplyWatchAnchor(state, controller, chatVisible, Modifier.padding(start = 6.dp))
                        FlowRunStatus(run, state, runComposer, workLabel) { showStop = true }
                    }
                    if (validation) {
                        state.flowError?.let { Failure(it) }
                        if (!state.busy) ValidationActions(run, state.waitingValidation != null && !state.flowBusy,
                            withText = state.decisionDraft(draft) != null,
                            decide = { controller.decideFlow(run, it) { onInboxBack?.invoke() } },
                            back = { onFlow(run.flowId) }, onInboxBack = onInboxBack)
                    }
                    if (runComposer) key(state.endpoint, run.id, resume) {
                        FlowRunComposer(run, state, controller, resume, workLabel, draft, draftFocused, onStop = { showStop = true }) {
                            when {
                                validation -> controller.chatFlow(run)
                                resume -> controller.resumeFlow(run)
                                else -> controller.queueFlow(run)
                            }
                            focus.clearFocus()
                            if (state.latest) forceJump++
                        }
                    } else if (!state.busy && !draft.blank) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).heightIn(max = 144.dp).verticalScrollCompat()) {
                                Muted("Unsent draft")
                                SelectionContainer { Text(draft.text) }
                            }
                            Copy(draft.text, "Copy unsent draft")
                        }
                    }
                }
                else Composer(state, controller, modeModifier, currentDraft, draftFocused, annotate, focusAfterSave, owner?.name,
                    onEdit = { expandDraft = true }, onStop = { showStop = true }, onDecide = { pending, accepted ->
                        controller.decideDive(pending, accepted)
                        focus.clearFocus()
                        if (state.latest) forceJump++
                    }, onSend = {
                    val draft = currentDraft()
                    if (!draft.commands || !command(draft.text)) {
                        if (!draft.blank) {
                            if (state.uncertainSend && !state.busy) confirmResend = true
                            else {
                                controller.submit()
                                focus.clearFocus()
                                if (state.latest) forceJump++
                            }
                        }
                    }
                })
                if (run != null && !validation && (!runComposer || prompt != null) && !(run.switchNode && state.busy) && state.info.str("model").isNotBlank()) {
                    Box(Modifier.align(Alignment.End).padding(horizontal = 16.dp, vertical = 7.dp)) {
                        AgentContext(state.info, showUsage = false, showReasoning = state.info.str("reasoning").isNotBlank())
                    }
                }
                if (run == null && prompt == null && state.unavailableSession.isEmpty() && !completed) {
                    val workspace = state.info.str("workspace").ifEmpty { state.session.str("workspace") }
                    if (workspace.isNotEmpty()) WorkspacePath(workspace, state, controller, onFolders, onWorktrees)
                }
            }
        }
    }
    if (target != null) editing?.let { request ->
        val source = request.source
        ImageAnnotationEditor(source.bytes, source.name, source.previous, onCancel = { editing = null }) { annotation, png ->
            val error = controller.saveAnnotation(target, source.copy(previous = annotation), png, request.replacing)
            if (error == null) {
                editing = null
                request.closePreview()
                focusAfterSave.value = true
            }
            error
        }
    }
    if (confirmResend) Confirm("Send this draft again?", "The previous send may already be in the daemon’s history. Sending now starts a new turn in the displayed conversation.",
        "Send draft", { confirmResend = false }) { controller.submit(); focus.clearFocus(); forceJump++ }
    if (showStop) Confirm("Stop execution?", "The daemon will cancel the current operation. Accepted messages remain in history.", "Stop", { showStop = false }) { controller.cancel() }
    if (showDefaults) ImplementationSettings(state.endpoints.implementation, { showDefaults = false }, controller::saveImplementationDefaults)
    if (expandDraft) DraftEditor(currentDraft().text, { expandDraft = false }) { controller.editDraft(it, currentDraft().commands); expandDraft = false }
}

@Composable
private fun ChatStatus(label: String) {
    Surface(Modifier.fillMaxWidth(), shape = CompactShape, color = Slate,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(6.dp)) { drawCircle(Lagoon) }
            if (LocalReducedMotion.current) Muted(label)
            else Crossfade(label, animationSpec = tween(180, easing = CubicBezierEasing(.16f, 1f, .3f, 1f))) { Muted(it) }
        }
    }
}

private val TurnButtonSize = 36.dp

@Composable
private fun TurnButton(icon: ChatIcon, label: String, enabled: Boolean, action: () -> Unit) {
    IconButton(onClick = action, enabled = enabled, modifier = Modifier.size(TurnButtonSize).semantics { contentDescription = label },
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
        icon.Draw(LocalContentColor.current)
    }
}

@Composable
private fun WorkspacePath(path: String, state: MobileState, controller: MobileController, onFolders: () -> Unit, onWorktrees: () -> Unit) {
    val git = remember(path, state.endpoint) { LoadState<Record>() }
    LaunchedEffect(git, state.sessionReady, state.busy) {
        if (state.sessionReady && !state.busy) git.run { controller.ask("workspace.info") }
    }
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f).clickable(enabled = state.sessionReady && !state.busy && !state.implementationView && state.newCrewmateChat == null,
            role = Role.Button, onClickLabel = "Choose workspace", onClick = onFolders).heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            ChatIcon.Folder.Draw(color, Modifier.size(15.dp))
            LeadingEllipsisText(path, Modifier.weight(1f), style = style, color = color)
        }
        git.value?.takeIf { it.str("workspace") == path && it.str("branch").isNotEmpty() }?.let { repo ->
            Row(Modifier.weight(1.2f).clickable(enabled = state.sessionReady && !state.archive && state.newCrewmateChat == null, role = Role.Button,
                onClickLabel = "Open worktrees", onClick = onWorktrees).heightIn(min = 44.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.End)) {
                ChatIcon.Branch.Draw(color, Modifier.size(15.dp))
                LeadingEllipsisText("${repo.str("repository")} · ${repo.branchLabel()}", Modifier.weight(1f, fill = false), style = style, color = color)
            }
        }
    }
}

@Composable
internal fun FollowLatest(list: LazyListState, latest: Boolean, lastKey: String?, lastIndex: Int, force: Int = 0) {
    var following by rememberSaveable { mutableStateOf(true) }
    var appliedForce by remember(list) { mutableIntStateOf(force) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, forward) ->
            if (scrolling) following = !forward else if (!forward) following = true
        }
    }
    LaunchedEffect(list, latest, lastKey, lastIndex, force) {
        val forced = appliedForce != force
        appliedForce = force
        if (latest && (following || forced) && lastIndex > 0) list.scrollToItem(lastIndex)
    }
}

@Composable
private fun PlanDrawer(title: String, plan: Record, stack: String = "", modifier: Modifier = Modifier,
                       access: @Composable () -> Unit = {}, actions: @Composable ColumnScope.() -> Unit) {
    Panel(modifier, color = SaneModeColor.copy(alpha = .08f)) {
        Folding(title, color = SaneModeColor) {
            Column(Modifier.drawBehind {
                drawLine(SaneModeColor, Offset.Zero, Offset(0f, size.height), 3.dp.toPx())
            }.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Markdown(plan.text())
                if (stack.isNotBlank()) { Section("Stack"); Markdown(stack) }
            }
            actions()
        }
        access()
    }
}

@Composable
private fun ImplementationPlanDrawer(plan: Record, state: MobileState, controller: MobileController) {
    val input = LocalInputModeManager.current
    PlanDrawer("Implementation plan", plan, modifier = Modifier.focusProperties { canFocus = input.inputMode != InputMode.Touch }) {
        if (!state.archive && !state.completedDive) Button(onClick = { controller.task { controller.acceptPlan() } },
            modifier = Modifier.align(Alignment.CenterHorizontally),
            enabled = state.sessionReady && state.info.flag("implementation_plan_ready") && !state.busy,
            colors = decisionButtonColors(approved = true)) { Text("Implement") }
    }
}

@Composable
internal fun ObjectiveAt(message: String, state: MobileState, controller: MobileController, readonly: Boolean = false, settings: () -> Unit = {}) {
    val turn = state.info.items("objective_plan_turns").find { it.str("message_id") == message } ?: return
    val id = turn.str("objective_id")
    val plan = state.info.items("objective_plans").find { it.str("id") == id } ?: return
    val branch = state.info.items("implementation_branches").find { it.str("objective_id") == id }
    val title = if (turn.flag("updated")) "Objective plan · updated" else "Objective plan"
    PlanDrawer(title, plan, plan.str("objective_stack"), access = {
        if (!readonly && branch != null) TextButton(onClick = { controller.openImplementation(id, branch.str("id")) }, enabled = state.connected && !state.busy) { Text("Implementation${if (branch.flag("frozen")) " archive" else ""}") }
    }) {
        if (!readonly && branch == null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically) {
            val available = state.sessionReady && !state.busy && state.explainingTurn.isEmpty() && state.info.str("active_implementation_id").isEmpty()
            Button(onClick = { controller.openImplementation(id) }, enabled = available,
                colors = ButtonDefaults.buttonColors(containerColor = SaneModeColor, contentColor = Ink)) { Text("Implement") }
            IconButton(onClick = settings, modifier = Modifier.semantics { contentDescription = "Implementation settings" }) {
                ChatIcon.Settings.Draw(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(21.dp))
            }
        }
    }
}

@Composable
internal fun ImplementationSettings(defaults: ImplementationDefaults, close: () -> Unit, save: (ImplementationDefaults) -> Unit) {
    var draft by remember { mutableStateOf(defaults) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text("Implementation settings") }, text = {
        Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ImplementationChoice("Implementation plan", "Review plan first", "Auto plan", draft.reviewFirst,
                if (draft.reviewFirst) "Review and adjust the plan before you start construction."
                else "Start construction automatically when the plan is ready.") { draft = draft.copy(reviewFirst = it) }
            ImplementationChoice("Implementation pace", "Step by step", "Everything", draft.stepByStep,
                if (draft.stepByStep) "Wait for your validation after each step before building the next."
                else "Build all steps in sequence. You still validate each step before import.") { draft = draft.copy(stepByStep = it) }
            if (failed) Failure("Could not save settings on this device.")
        }
    }, confirmButton = {
        Button(onClick = {
            try { save(draft); close() } catch (_: Exception) { failed = true }
        }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
private fun ImplementationChoice(title: String, first: String, second: String, firstSelected: Boolean,
                                 detail: String, select: (Boolean) -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        for (isFirst in listOf(true, false)) {
            val selected = firstSelected == isFirst
            val color = if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f) else Color.Transparent
            Row(Modifier.fillMaxWidth().background(color, CompactShape)
                .selectable(selected, role = Role.RadioButton) { select(isFirst) }.heightIn(min = 44.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RadioButton(selected, onClick = null)
                Text(if (isFirst) first else second, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Muted(detail)
    }
}

private enum class ModelPanel { PREFERENCES, CONTEXT }

@Composable
private fun PendingBanner(draft: Draft, enabled: Boolean, recall: () -> Unit) {
    var expanded by remember(draft) { mutableStateOf(false) }
    val divider = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f)
    Row(Modifier.fillMaxWidth().clip(CompactShape).background(Slate), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClickLabel = if (expanded) "Collapse pending message" else "Read pending message") {
            expanded = !expanded
        }.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Pending", color = Lagoon, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
            VerticalDivider(Modifier.height(16.dp), color = divider)
            if (expanded) Column(Modifier.weight(1f).heightIn(max = 144.dp).verticalScrollCompat().padding(vertical = 8.dp)) {
                if (draft.text.isNotBlank()) Text(draft.text, style = MaterialTheme.typography.bodyMedium)
                draft.attachments.forEach { Muted(it.name) }
            } else Text(draft.text.ifBlank { draft.attachments.firstOrNull()?.name.orEmpty() }, Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = recall, enabled = enabled, modifier = Modifier.semantics { contentDescription = "Move pending message back to draft" }) {
            ChatIcon.Undo.Draw(LocalContentColor.current, Modifier.size(20.dp))
        }
    }
}

@Composable
private fun FlowRunComposer(run: FlowRun, state: MobileState, controller: MobileController, resume: Boolean,
                            workLabel: String?, draft: Draft, draftFocused: MutableState<Boolean>, onStop: () -> Unit, send: () -> Unit) {
    val enabled = state.sessionReady && !state.restoring
    val focus = remember { FocusRequester() }
    var input by remember { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    LaunchedEffect(draft.text) { if (draft.text != input.text) input = TextFieldValue(draft.text, TextRange(draft.text.length)) }
    val waitSeconds = deadlineSeconds(state.sendDeadline)
    val label = when {
        run.validationContext != null -> "Message validator…"
        run.humanValidation -> "Message ${run.sourceName}…"
        run.switchNode -> "Message ${run.agentName} to re-evaluate all conditions"
        resume -> "Message ${run.agentName} to resume this job"
        else -> "Message ${run.agentName}"
    }
    val action = when {
        run.humanValidation -> "Send message"
        run.switchNode -> "Re-evaluate Switch"
        resume -> "Resume job"
        else -> "Queue message"
    }
    val hint = when {
        run.switchNode && waitSeconds > 0 -> "Re-evaluate in ${waitSeconds}s"
        waitSeconds > 0 -> if (resume) "Resume in ${waitSeconds}s" else "Send in ${waitSeconds}s"
        run.humanValidation -> "Ask a question"
        else -> action
    }
    val canSend = if (run.humanValidation) state.waitingValidation != null && !state.flowBusy else resume || state.canQueue
    var confirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.flowQueueActive) state.pending?.let { pending ->
            PendingBanner(pending, state.canQueue) { controller.unqueue(state.queueId) }
        }
        ComposerSurface(draftFocused.value) {
            ComposerBody(enabled, focus) {
                FlowComposerHeading(run, hint)
                ComposerField(input, label, focus, draftFocused, enabled = enabled, onEdit = {
                    input = it
                    controller.editDraft(it.text, commands = false)
                })
                val showStop = state.busy && state.permission.isEmpty() && state.question.isEmpty()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    FlowComposerStatus(run, state, resume, workLabel, Modifier.weight(1f))
                    ComposerButtons(action, enabled && !state.sendingChange && canSend && waitSeconds == 0 &&
                        draft.text.isNotBlank() && draft.attachments.isEmpty(),
                        onSend = { if ((resume || run.humanValidation) && state.uncertainSend) confirm = true else send() },
                        onStop = if (showStop) onStop else null, canStop = state.sessionReady && state.work != Work.CANCELLING)
                }
            }
        }
    }
    val retry = when {
        run.switchNode -> " Sending now re-evaluates this Switch."
        resume -> " Sending now resumes this job."
        else -> ""
    }
    if (confirm) Confirm("Send this draft again?", "The previous send may already be in the daemon’s history.$retry",
        action, { confirm = false }) { confirm = false; send() }
}

@Composable
private fun ComposerSurface(focused: Boolean, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = CompactShape, color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = if (focused) .18f else .10f)),
        content = content)
}

@Composable
private fun ComposerBody(enabled: Boolean, focus: FocusRequester, content: @Composable ColumnScope.() -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    Column(Modifier.pointerInput(enabled, keyboard, focus) {
        // The text field and buttons consume their own taps first.
        if (enabled) detectTapGestures(onTap = {
            focus.requestFocus()
            keyboard?.show()
        })
    }.padding(4.dp), content = content)
}

@Composable
private fun ComposerField(input: TextFieldValue, placeholder: String, focus: FocusRequester, focused: MutableState<Boolean>,
                          enabled: Boolean, readOnly: Boolean = false,
                          transformation: VisualTransformation = draftQuotes,
                          sendOnEnter: (() -> Unit)? = null,
                          onEdit: (TextFieldValue) -> Unit) {
    val textStyle = MaterialTheme.typography.bodyLarge
    BasicTextField(input, onEdit, modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { focused.value = it.isFocused }
        .onPreviewKeyEvent {
            if (sendOnEnter == null || it.key != Key.Enter || it.isShiftPressed) false else {
                if (it.type == KeyEventType.KeyDown) sendOnEnter()
                true
            }
        },
        enabled = enabled, readOnly = readOnly, maxLines = 5, textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
        visualTransformation = transformation, cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = { innerTextField ->
            Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 4.dp)) {
                if (input.text.isEmpty()) Text(placeholder, style = textStyle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                innerTextField()
            }
        })
}

@Composable
private fun ComposerButtons(action: String, canSend: Boolean, onSend: () -> Unit, onStop: (() -> Unit)?, canStop: Boolean) {
    val colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.onSurface,
        contentColor = Ink, disabledContainerColor = Color(0xFF2E343B), disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
    FilledIconButton(onClick = onSend, enabled = canSend, shape = CompactShape, colors = colors,
        modifier = Modifier.size(48.dp).semantics { contentDescription = action }) { VerticalArrow() }
    if (onStop != null) FilledIconButton(onClick = onStop, enabled = canStop, shape = CompactShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = ButtonSurface, contentColor = MaterialTheme.colorScheme.onSurface),
        modifier = Modifier.size(48.dp).semantics { contentDescription = "Cancel execution" }) {
        val color = LocalContentColor.current
        Canvas(Modifier.size(14.dp)) { drawRect(color) }
    }
}

@Composable
private fun Composer(state: MobileState, controller: MobileController, modeModifier: Modifier,
                     currentDraft: () -> Draft, draftFocused: MutableState<Boolean>, annotate: ((AnnotationRequest) -> Unit)?,
                     focusAfterSave: MutableState<Boolean>, crewmateName: String?, onEdit: () -> Unit, onStop: () -> Unit,
                     onDecide: (CrewmateConversation, Boolean) -> Unit, onSend: () -> Unit) {
    val draft = currentDraft()
    var input by remember(state.sessionId) { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    var attaching by remember { mutableStateOf(false) }
    val draftFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val canChangeModel = state.sessionReady && !state.archive && !state.completedDive
    val focus = LocalFocusManager.current
    var modelPanel by remember(state.endpoint, state.sessionId, state.info["provider"], state.info["model"], canChangeModel) {
        mutableStateOf<ModelPanel?>(null)
    }
    fun openPanel(panel: ModelPanel) { focus.clearFocus(); modelPanel = panel }
    var editPreview by remember(draft.text) { mutableStateOf(false) }
    val attachment = key(state.endpoint, state.sessionId, state.info.str("workspace")) {
        rememberAttachments { result ->
            result.onSuccess(controller::addAttachment).onFailure { controller.error(it.message ?: "Could not read the attachment.") }
        }
    }
    val enabled = state.canCompose
    val dictation = if (enabled) rememberDictation(state, controller, draft, input) { value, commands ->
        input = value
        controller.editDraft(value.text, commands)
    } else null
    val recording = dictation?.recording != null
    if (focusAfterSave.value && enabled && !recording) LaunchedEffect(focusAfterSave) {
        draftFocus.requestFocus()
        keyboard?.show()
        focusAfterSave.value = false
    }
    val waitSeconds = deadlineSeconds(state.sendDeadline)
    val blocked = !enabled || state.answering || state.sendingChange || state.explainingTurn.isNotEmpty() || waitSeconds > 0
    val disabledSend = blocked || draft.blank
    val validation = state.pendingDiveValidation
    LaunchedEffect(draft.text) { if (draft.text != input.text) input = TextFieldValue(draft.text, TextRange(draft.text.length)) }
    val catalog = remember(state.info["skills"], draft.commands, state.discussionCommands) {
        if (draft.commands) CommandCatalog(state.info.items("skills"), state.discussionCommands) else null
    }
    val resize = if (LocalReducedMotion.current) Modifier else Modifier.animateContentSize(tween(240, easing = CubicBezierEasing(.22f, 1f, .36f, 1f)))
    if (validation != null && !recording) ValidationPanel {
        Text("Human validation", style = MaterialTheme.typography.titleMedium)
        ValidationButtons(!blocked && draft.attachments.isEmpty(), withText = draft.text.isNotBlank(), dive = true) {
            onDecide(validation, it)
        }
    }
    Box(Modifier.fillMaxWidth().then(resize)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!recording && draft.attachments.isNotEmpty()) FlowActions {
                draft.attachments.forEachIndexed { index, asset ->
                    var inspect by remember(asset) { mutableStateOf(false) }
                    AssistChip(onClick = { inspect = true }, modifier = Modifier.widthIn(max = 240.dp),
                        label = { Text(asset.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = if (asset is ImageAsset) {
                            { key(asset) {
                                attachmentPreview(asset, 192)?.let { thumbnail ->
                                    Image(thumbnail, "Attached image thumbnail", Modifier.size(64.dp, 44.dp))
                                }
                            } }
                        } else null)
                    if (inspect) AlertDialog(onDismissRequest = { inspect = false }, title = { Text(asset.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        text = {
                            when (asset) {
                                is ImageAsset -> Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val preview = attachmentPreview(asset)
                                    if (annotate != null) TextButton(onClick = {
                                        try {
                                            annotate(AnnotationRequest(asset.annotationSource(), IndexedValue(index, asset)) { inspect = false })
                                        } catch (_: IllegalArgumentException) {
                                            inspect = false
                                            controller.error("Could not open this image for annotation.")
                                        }
                                    }) {
                                        ChatIcon.Pencil.Draw(LocalContentColor.current)
                                        Spacer(Modifier.width(6.dp))
                                        Text(if (asset.annotation == null) "Annotate" else "Edit annotation")
                                    }
                                    if (preview != null) Image(preview, contentDescription = "Attached image preview", modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp))
                                    Muted("${asset.mime} · ${asset.size / 1024} KiB")
                                }
                                is DocumentAsset -> Text(asset.text, Modifier.heightIn(max = 280.dp).verticalScrollCompat())
                            }
                        },
                        confirmButton = { TextButton(onClick = { inspect = false }) { Text("Done") } },
                        dismissButton = { TextButton(onClick = { inspect = false; controller.removeAttachment(index) }) { Text("Remove", color = Rose) } })
                }
            }
            val pasted = draft.text.length >= 200 || draft.text.count { it == '\n' } >= 2
            if (pasted && !recording) TextButton(onClick = { editPreview = true }) { Text("Preview draft · ${draft.text.length} characters") }
            if (!draft.commands) Muted("Literal text · slash actions disabled")
            if (dictation?.recording == null) state.pending?.let { pending ->
                PendingBanner(pending, state.sessionReady && !state.sendingChange) { controller.unqueue(state.queueId) }
            }
            ComposerSurface(draftFocused.value) {
                if (catalog != null && enabled && draftFocused.value && !recording && !attaching) {
                    CommandSuggestions(input, catalog) {
                        input = it
                        controller.editDraft(it.text, draft.commands)
                    }
                }
                if (dictation?.recording != null) dictation.LiveDraft(input)
                else ComposerBody(enabled, draftFocus) {
                    ComposerContext(state, waitSeconds, draft.blank, onContext = { openPanel(ModelPanel.CONTEXT) },
                        redo = { controller.task { controller.navigateTurn(true) } })
                    val placeholder = when {
                        state.unavailableSession.isNotEmpty() -> "Resume a session to send"
                        !state.implementationView && state.info.str("active_implementation_id").isNotEmpty() -> "Finish implementation first"
                        state.busy -> "Draft next message"
                        crewmateName != null && state.currentDive?.diveStatus() == "paused" -> "Reply to $crewmateName"
                        else -> "Message ${crewmateName ?: "SOS"}"
                    }
                    ComposerField(input, placeholder, draftFocus, draftFocused,
                        enabled = !state.archive && state.unavailableSession.isEmpty(), readOnly = !enabled,
                        sendOnEnter = onSend.takeIf { validation != null && !disabledSend },
                        transformation = catalog.draftColors(input, draftFocused.value)) {
                        input = it
                        controller.editDraft(it.text, draft.commands)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            IconButton(
                                onClick = { attaching = true }, enabled = enabled,
                                modifier = Modifier.semantics { contentDescription = "Composer tools" },
                            ) {
                                val color = LocalContentColor.current
                                Canvas(Modifier.size(20.dp)) {
                                    val arm = 6.dp.toPx()
                                    val weight = 1.5.dp.toPx()
                                    drawLine(color, center - Offset(arm, 0f), center + Offset(arm, 0f), weight, StrokeCap.Round)
                                    drawLine(color, center - Offset(0f, arm), center + Offset(0f, arm), weight, StrokeCap.Round)
                                }
                            }
                            DropdownMenu(expanded = attaching && enabled, onDismissRequest = { attaching = false }, shape = CompactShape, containerColor = WorkspaceBottom) {
                                DropdownMenuItem(text = { Text("Attach image") }, onClick = { attaching = false; attachment.pickImage() })
                                DropdownMenuItem(text = { Text("Attach file") }, onClick = { attaching = false; attachment.pickFile() })
                            }
                        }
                        val slop = state.mode == "slop"
                        Button(
                            onClick = { controller.setMode(if (slop) "sane" else "slop") },
                            enabled = enabled && !state.implementationView && state.pendingMode == null,
                            shape = CompactShape,
                            colors = ButtonDefaults.buttonColors(containerColor = if (slop) SlopModeColor else SaneModeColor,
                                contentColor = Ink),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = modeModifier.semantics {
                                role = Role.Switch
                                toggleableState = if (slop) ToggleableState.On else ToggleableState.Off
                                contentDescription = if (slop) "Switch to Sane mode" else "Switch to Slop mode"
                            },
                        ) { Text(if (slop) "Slop" else "Sane") }
                        // Wrap the quota above the model rather than shrinking its touch target.
                        FlowRow(Modifier.weight(1f), itemVerticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (canChangeModel) 7.dp else 13.dp, Alignment.End)) {
                            state.codexRemainingPercent?.let { CodexRemaining(it) }
                            AgentContext(state.info, showUsage = false, selectable = canChangeModel) { openPanel(ModelPanel.PREFERENCES) }
                        }
                        dictation?.Button()
                        ComposerButtons(if (state.busy) "Queue message" else "Send message",
                            !disabledSend && (!state.busy || state.canQueue), onSend,
                            onStop = if (state.busy) onStop else null, canStop = state.connected && state.work != Work.CANCELLING)
                    }
                }
            }
        }
    }
    when (modelPanel) {
        ModelPanel.PREFERENCES -> ModelSettingsSheet(state, controller) { modelPanel = null }
        ModelPanel.CONTEXT -> ContextBudgetDialog(state, controller, close = { modelPanel = null })
        null -> Unit
    }
    if (editPreview) AlertDialog(onDismissRequest = { editPreview = false }, title = { Text("Draft preview") }, text = {
        Column(Modifier.heightIn(max = 380.dp).verticalScrollCompat()) { Text(draft.text) }
    }, confirmButton = { TextButton(onClick = { editPreview = false; onEdit() }) { Text("Edit") } }, dismissButton = { TextButton(onClick = { editPreview = false }) { Text("Close") } })
}

@Composable
private fun VerticalArrow(modifier: Modifier = Modifier) {
    val color = LocalContentColor.current
    Canvas(modifier.size(20.dp)) {
        val arm = 6.dp.toPx()
        val tip = center - Offset(0f, arm)
        val wing = 5.dp.toPx()
        val weight = 1.5.dp.toPx()
        drawLine(color, tip, center + Offset(0f, arm), weight, StrokeCap.Round)
        drawLine(color, tip, tip + Offset(-wing, wing), weight, StrokeCap.Round)
        drawLine(color, tip, tip + Offset(wing, wing), weight, StrokeCap.Round)
    }
}

@Composable
private fun CodexRemaining(percent: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Image(painterResource(Res.drawable.openai), contentDescription = null, modifier = Modifier.size(16.dp))
        Text("$percent%", Modifier.semantics { contentDescription = "Codex remaining: $percent%" },
            style = MaterialTheme.typography.labelSmall, color = Color.White, fontWeight = FontWeight.Medium,
            fontSize = 11.5.sp, maxLines = 1)
    }
}

@Composable
internal fun AgentContext(info: Record, showUsage: Boolean = true, selectable: Boolean = false, showReasoning: Boolean = true,
                          onClick: () -> Unit = {}) {
    val target = if (!selectable) Modifier else Modifier.width(IntrinsicSize.Max).heightIn(min = 48.dp)
        .clickable(role = Role.Button, onClickLabel = "Change model and reasoning", onClick = onClick).padding(horizontal = 6.dp)
    Column(target, verticalArrangement = Arrangement.Center) {
        Text(info.str("model").ifEmpty { "No model" }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
        if (showReasoning) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val secondary = MaterialTheme.colorScheme.onSurfaceVariant
            BrainIcon(secondary)
            Text(reasoningLabel(info.str("reasoning")).ifEmpty { "Default" }, Modifier.weight(1f, fill = false),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = secondary)
            if (selectable) Chevron(secondary)
        }
        if (showUsage) Muted(contextUsage(info).toString())
    }
}

@Composable
private fun deadlineSeconds(deadline: kotlin.time.TimeMark?): Int {
    if (deadline == null) return 0
    fun remaining() = (-deadline.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0)
    var ms by remember(deadline) { mutableLongStateOf(remaining()) }
    LaunchedEffect(deadline) {
        while (ms > 0) {
            kotlinx.coroutines.delay((ms - 1) % 1_000 + 1)
            ms = remaining()
        }
    }
    return ((ms + 999) / 1_000).toInt()
}

@Composable
private fun ComposerContext(state: MobileState, waitSeconds: Int, draftBlank: Boolean, onContext: () -> Unit, redo: () -> Unit) {
    val usage = remember(state.info) { contextUsage(state.info) }
    val editable = state.sessionReady && !state.archive && !state.completedDive && state.info.str("provider").isNotEmpty() && state.info.str("model").isNotEmpty()
    val showRedo = !state.completedDive && !state.implementationView && state.sessionId.isNotBlank() && state.info.flag("can_redo")
    // Keep the draft's expanded touch bounds from clipping the context button for accessibility.
    Box(Modifier.fillMaxWidth().zIndex(1f), contentAlignment = Alignment.Center) {
        Text(androidx.compose.ui.text.buildAnnotatedString {
            append(usage.counts)
            if (usage.counts != "-") {
                pushStyle(androidx.compose.ui.text.SpanStyle(color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold))
                append(" [${usage.percentage}]")
                pop()
            }
        }, Modifier.padding(horizontal = if (waitSeconds > 0 || showRedo) TurnButtonSize else 0.dp)
            .then(if (editable) Modifier.clickable(role = Role.Button, onClickLabel = "Set context limit", onClick = onContext) else Modifier)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics { contentDescription = if (usage.counts == "-") "Context usage unavailable" else "Context usage: $usage" },
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, fontFamily = FontFamily.Monospace, maxLines = 1)
        if (waitSeconds > 0) {
            Text("${waitSeconds}s", Modifier.align(Alignment.CenterStart).padding(start = 4.dp)
                .semantics { contentDescription = "Send available in $waitSeconds seconds" },
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        }
        if (showRedo) {
            var confirmRedo by remember(state.endpoint, state.sessionId) { mutableStateOf(false) }
            Box(Modifier.align(Alignment.CenterEnd)) {
                TurnButton(ChatIcon.Redo, "Redo last turn", state.canNavigateTurn) {
                    if (draftBlank) redo() else confirmRedo = true
                }
            }
            if (confirmRedo) Confirm("Redo last turn?", "Replace your current draft and attachments and restore the next undone turn?",
                "Redo", { confirmRedo = false }, run = redo)
        }
    }
}

internal data class ContextUsage(val used: Long?, val capacity: Long?) {
    private fun count(n: Long?) = n?.toString()?.reversed()?.chunked(3)?.joinToString(" ")?.reversed() ?: "-"
    val counts = if (used == null && capacity == null) "-" else "${count(used)} / ${count(capacity)}"
    val percentage = if (used != null && capacity != null) "${(used * 100.0 / capacity).roundToInt()}%" else "-"
    override fun toString() = if (counts == "-") counts else "$counts [$percentage]"
}

internal fun contextUsage(info: Record): ContextUsage {
    val used = info.long("last_turn_used_context")?.takeIf { it >= 0 }
    val capacity = info.long("total_context")?.takeIf { it > 0 }
    return ContextUsage(used, capacity)
}

@Composable
private fun DraftEditor(text: String, close: () -> Unit, save: (String) -> Unit) {
    var draft by remember { mutableStateOf(text) }
    AlertDialog(onDismissRequest = close, title = { Text("Edit draft") }, text = {
        Field("Message", draft, { draft = it }, lines = 2, modifier = Modifier.heightIn(min = 200.dp, max = 470.dp),
            visualTransformation = draftQuotes)
    }, confirmButton = { Button(onClick = { save(draft) }) { Text("Keep draft") } }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
