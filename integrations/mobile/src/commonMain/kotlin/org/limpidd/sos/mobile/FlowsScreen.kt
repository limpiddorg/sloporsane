package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.job_success
import org.limpidd.sos.mobile.resources.job_torn
import org.limpidd.sos.mobile.resources.session_anchor
import org.limpidd.sos.mobile.resources.session_hand

internal data class FlowIndicators(val running: Int, val awaitingDecision: Boolean)

// A waiting job still needs attention if the daemon omitted the action flag.
private val FlowRun.needsDecision get() = status == "waiting" && !crewmateCheck

// Only graph nodes show decisions. The open flow's header filters activity by the agents' activity preference.
internal fun flowIndicators(runs: List<FlowRun>, notifyFlows: List<Flow>? = null): FlowIndicators {
    val enabled = notifyFlows?.associate { flow ->
        flow.id to flow.stages.flatten().filter { !it.input && it.notify }.map { it.id }.toSet()
    }
    val running = runs.count { !it.humanValidation && it.status == "running" && (enabled == null || enabled[it.flowId]?.contains(it.agentId) == true) }
    val awaitingDecision = notifyFlows == null && runs.any { it.needsDecision }
    return FlowIndicators(running, awaitingDecision)
}

// A validator answering a follow-up is running, not waiting for intervention.
private fun List<FlowRun>.menuIndicators() = FlowIndicators(count { it.status == "running" }, any { it.needsDecision })

internal fun FlowState.menuIndicators(): FlowIndicators {
    val visible = flows.mapTo(mutableSetOf()) { it.id }
    return runs.filter { it.flowId in visible }.menuIndicators()
}

@Composable
internal fun FlowBuoy(modifier: Modifier, label: String = "Running") {
    LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant, modifier.semantics { contentDescription = label })
}

@Composable
internal fun FlowMenuIcon(running: Boolean) {
    val icon = Modifier.size(28.dp)
    if (running) FlowBuoy(icon) else ChatIcon.Flows.Draw(LocalContentColor.current, icon.padding(4.dp))
}

@Composable
internal fun ValidationHand(modifier: Modifier) {
    AnimatedSignal(Res.drawable.session_hand, Coral, modifier.semantics { contentDescription = "Awaiting decision" }, true)
}

@Composable
internal fun InboxSignals(state: FlowState) {
    val icon = Modifier.size(28.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.inbox.any { (_, jobs) -> jobs.any { it.awaitingDecision } }) ValidationHand(icon)
        if (state.clearableNotifications.isNotEmpty()) AnimatedSignal(Res.drawable.session_anchor, Sand,
            icon.semantics { contentDescription = "Unread results" }, active = true)
    }
}

@Composable
internal fun FlowSignals(runs: List<FlowRun>, notifyFlows: List<Flow>? = null) {
    val (running, awaitingDecision) = remember(runs, notifyFlows) { flowIndicators(runs, notifyFlows) }
    val paused = notifyFlows == null && runs.any { it.taskPaused }
    if (running == 0 && !awaitingDecision && !paused) return
    val icon = Modifier.size(if (notifyFlows == null) 24.dp else 28.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (running > 0) FlowBuoy(icon, if (notifyFlows == null) "$running running" else "Running")
        if (awaitingDecision) ValidationHand(icon)
        if (paused) TaskPausedIcon()
    }
}

@Composable
private fun RunningJobBuoy() {
    LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(24.dp).semantics { stateDescription = "Running" })
}

@Composable
internal fun JobStatusSignal(status: String, label: String) {
    val icon = Modifier.size(24.dp).semantics { stateDescription = label }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    when (status) {
        "queued", "waiting" -> ChatIcon.Clock.Draw(muted, icon.padding(3.dp))
        "running" -> RunningJobBuoy()
        "blocked" -> AnimatedSignal(Res.drawable.session_hand, Coral, icon, active = true)
        "success" -> AnimatedSignal(Res.drawable.job_success, flowStatusColor(status), icon, active = true)
        "failure", "error" -> AnimatedSignal(Res.drawable.job_torn, flowStatusColor(status), icon, active = true)
        "cancelled" -> ChatIcon.Close.Draw(muted, icon.padding(3.dp))
        else -> Muted(status)
    }
}

@Composable
private fun TaskPausedIcon() {
    ChatIcon.PauseCircle.Draw(Sand, Modifier.size(24.dp).padding(3.dp).semantics { stateDescription = "Task paused" })
}

@Composable
internal fun JobSignal(run: FlowRun) {
    val icon = Modifier.size(24.dp)
    when {
        run.taskPaused -> TaskPausedIcon()
        run.status == "queued" && run.humanValidation -> Unit
        run.switchNode && run.status == "success" -> Box(icon.semantics { stateDescription = run.statusLabel }, contentAlignment = Alignment.Center) {
            FlowAgentIcon(FlowAgent(icon = "diamond"))
        }
        else -> JobStatusSignal(run.status, run.statusLabel.replaceFirstChar { it.uppercase() })
    }
}

@Composable
internal fun FlowBack(back: () -> Unit) {
    IconButton(onClick = back, modifier = Modifier.semantics { contentDescription = "Back" }) {
        ChatIcon.Back.Draw(LocalContentColor.current, Modifier.size(22.dp))
    }
}

@Composable
private fun FlowHeader(live: FlowState, index: FlowActivityIndex?, onSessions: () -> Unit, back: () -> Unit,
    actions: @Composable RowScope.() -> Unit) {
    val flow = index?.flow
    val menu = if (index == null) remember(live) { live.menuIndicators() } else null
    Row(Modifier.fillMaxWidth().padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (flow == null) ConversationMenu(onSessions) else FlowBack(back)
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (menu != null && menu.running > 0) FlowBuoy(Modifier.size(28.dp))
            Text(flow?.name ?: "Flows", Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            flow?.version?.let { Muted("v$it") }
            if (index != null) FlowSignals(index.runs, listOf(index.flow))
        }
        actions()
    }
}

internal val MobileState.flowUnavailable get() = flowBusy || !connected || !agentFlows

private fun MobileController.openJob(run: FlowRun, open: (String) -> Unit) {
    if (run.conversationId.isNotBlank()) open(run.conversationId) else if (run.unreadResult) readFlow(run)
}

@Composable
internal fun FlowError(state: MobileState, controller: MobileController) {
    state.flowError?.let { error ->
        Failure(error)
        TextButton(onClick = { controller.listFlows() }, enabled = !state.flowUnavailable) { Text("Retry") }
    }
}

@Composable
private fun FlowList(state: MobileState, controller: MobileController, select: (String) -> Unit) {
    val live = state.flowDashboard
    val grouped = remember(live.runs) { live.runs.groupBy { it.flowId } }
    var removing by remember { mutableStateOf<Flow?>(null) }
    val target = removing?.takeIf { it in live.flows }
    if (target == null) {
        // A refresh may remove, edit or lock the flow while confirmation is open.
        if (removing != null) SideEffect { removing = null }
        FlowError(state, controller)
        if (state.flowRetention && live.retentionError.isNotBlank()) Failure(live.retentionError)
    } else {
        fun dismiss() { if (!state.updatingFlow) removing = null }
        AlertDialog(onDismissRequest = ::dismiss, title = { Text("Delete flow?") }, text = {
            Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("This permanently deletes “${target.name}” and all its jobs, tasks and pending triggers. Conversations are kept.")
                state.flowError?.let { Failure(it) }
            }
        }, dismissButton = { TextButton(onClick = ::dismiss, enabled = !state.updatingFlow) { Text("Cancel") } }, confirmButton = {
            DeleteButton("Confirm deletion of flow ${target.name}", !state.flowUnavailable) { controller.removeFlow(target) }
        })
    }
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
        if (live.flows.isEmpty()) item { if (state.flowUnavailable) Progress("Loading flows…") else Muted("No flows yet.") }
        items(live.flows, key = { it.id }) { item ->
            val runs = grouped[item.id].orEmpty()
            val indicators = remember(runs) { runs.menuIndicators() }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable { select(item.id) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowMenuIcon(indicators.running > 0)
                    Column(Modifier.weight(1f)) {
                        Text(item.name, style = MaterialTheme.typography.titleMedium)
                        if (!item.canDelete && !indicators.awaitingDecision && indicators.running == 0 && runs.none { it.status == "queued" }) {
                            Muted("Update the daemon to delete flows.")
                        }
                    }
                    ChatIcon.Right.Draw(MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DeleteButton("Delete flow ${item.name}", item.canDelete && !state.flowUnavailable) { removing = item }
            }
        }
    }
}

@Composable
private fun FlowSharingDialog(state: MobileState, controller: MobileController, flowId: String, close: () -> Unit, select: (String) -> Unit) {
    val importing = flowId.isEmpty()
    val submitting = state.flowOperation == "flow.import"
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    fun export() {
        error = null
        controller.exportFlow(flowId, { error = it }) { text = it }
    }
    LaunchedEffect(flowId) { if (!importing) export() }
    AlertDialog(onDismissRequest = { if (!submitting) close() }, title = {
        Text(if (importing) "Import flow" else "Export flow")
    }, text = {
        Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (importing) "Paste a flow string to create a new flow in this workspace. No tasks will start."
                else "This string includes instructions and settings. It is not encrypted.")
            if (importing || text.isNotEmpty()) {
                OutlinedTextField(text, { text = it; error = null }, Modifier.fillMaxWidth(),
                    label = { Text("Flow string") }, textStyle = MaterialTheme.typography.bodySmall,
                    minLines = 7, maxLines = 7, readOnly = !importing || submitting, isError = error != null,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
            } else if (state.flowBusy) Progress("Exporting flow…")
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }, dismissButton = {
        TextButton(onClick = close, enabled = !submitting) { Text(if (importing) "Cancel" else "Close") }
    }, confirmButton = {
        when {
            importing -> TextButton(enabled = !state.flowUnavailable && text.isNotBlank(), onClick = {
                error = null
                controller.importFlow(text, { error = it }, select)
            }) { Text("Import") }
            text.isEmpty() -> TextButton(enabled = !state.flowUnavailable, onClick = ::export) { Text("Retry") }
            else -> {
                @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
                var copied by remember { mutableStateOf(false) }
                LaunchedEffect(copied) { if (copied) { delay(1_400); copied = false } }
                TextButton(onClick = {
                    runCatching { clipboard.setText(AnnotatedString(text)) }
                        .onSuccess { copied = true; error = null }
                        .onFailure { error = "Could not copy. Select and copy the flow string manually." }
                }) { Text(if (copied) "Copied" else "Copy") }
            }
        }
    })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FlowsScreen(state: MobileState, controller: MobileController, initialFlow: String, onSessions: () -> Unit,
                         onBackToProfile: (() -> Unit)? = null, open: (String) -> Unit) {
    var selected by remember(initialFlow) { mutableStateOf(initialFlow) }
    var editing by remember(selected) { mutableStateOf<Flow?>(null) }
    var adding by remember(selected) { mutableStateOf(false) }
    var sharingFlowId by remember(selected, state.flowSharing) { mutableStateOf<String?>(null) }
    var nodeId by remember(selected) { mutableStateOf(state.flowRun?.takeIf {
        it.humanValidation && selected == initialFlow && it.flowId == selected
    }?.agentId.orEmpty()) }
    var jobs by remember { mutableStateOf(FlowJobSelection()) }
    var confirming by remember(selected) { mutableStateOf<FlowBatch?>(null) }
    val live = state.flowDashboard
    val current = live.flows.find { it.id == selected }
    val busy = state.flowUnavailable
    if (selected.isNotEmpty() && current == null && !busy && state.flowError == null) SideEffect { selected = "" }
    fun back() {
        if (state.updatingFlow && (editing != null || adding || jobs.confirming)) return
        when {
            confirming != null -> confirming = null
            jobs.confirming -> jobs = jobs.copy(confirming = false)
            adding -> adding = false
            editing != null -> editing = null
            jobs.ids != null -> jobs = jobs.copy(ids = null)
            onBackToProfile != null && selected == initialFlow -> onBackToProfile()
            else -> selected = ""
        }
    }
    // On the list, let MobileApp dismiss the drawer before leaving Flows.
    // A local function reference compares equal even when it captures a different flow's state.
    PlatformBack(current != null || editing != null) { back() }
    editing?.let { draft ->
        // A refresh from a running agent must not dismiss the keyboard during an edit.
        FlowEditor(draft, live.runs, state.updatingFlow, !busy, state.flowError, { updated ->
            controller.saveFlow(updated) { id ->
                selected = id
                editing = null
                nodeId = ""
            }
        }, ::back, flowTriggers = state.flowTriggers, flowTimers = state.flowTimers,
            flowHumanValidation = state.flowHumanValidation, flowSwitch = state.flowSwitch,
            flowCrewmateCheck = state.flowCrewmateCheck,
            modelController = controller.takeIf { state.flowModelSelection }, defaultMemoryMode = live.defaultMemoryMode)
        return
    }
    sharingFlowId?.let { flowId ->
        FlowSharingDialog(state, controller, flowId, { sharingFlowId = null }) { id ->
            sharingFlowId = null
            selected = id
        }
    }
    val graph = remember(current) { current?.asGraph() }
    val index = remember(live, graph, state.flowTriggers) { graph?.let { FlowActivityIndex(live, it, state.flowTriggers) } }
    if (confirming != null && index == null) SideEffect { confirming = null }
    val node = index?.nodes?.get(nodeId) ?: index?.firstInput
    if (index != null && nodeId.isNotEmpty() && nodeId !in index.nodes) SideEffect { nodeId = "" }
    val tabs = remember(index, node) { index?.jobTabs(node).orEmpty() }
    val active = jobs.active(tabs)
    val selection = jobs.forTab(active)
    if (selection != jobs) SideEffect { jobs = selection }
    val deleting = if (selection.confirming) selection.ids.orEmpty() else emptySet()
    Column(Modifier.fillMaxSize()) {
        FlowHeader(live, index, onSessions, ::back) {
            if (index == null) {
                FlowRow(Modifier.weight(3f), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    if (state.flowRetention) FlowRetentionAction(state, controller)
                    if (state.flowSharing) TextButton(onClick = { sharingFlowId = "" }, enabled = !busy) { Text("Import") }
                    Button(onClick = { editing = Flow() }, enabled = !busy, shape = CompactShape) { Text("New flow") }
                }
            }
        }
        if (index == null) {
            FlowList(state, controller) { selected = it }
            return@Column
        }
        if (!adding && deleting.isEmpty()) FlowError(state, controller)
        val flow = index.flow
        val requiresDive = index.nodes.values.any { it.crewmateCheck }
        FlowGraphViewport(flow.id) { vertical ->
            Column {
                // Leave the overlay aligned under Back without adding a row above the graph.
                FlowRow(Modifier.fillMaxWidth().padding(start = 48.dp, end = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    if (state.flowSharing) TextButton(onClick = { sharingFlowId = flow.id }, enabled = !busy) { Text("Export") }
                    SecondaryButton("Edit flow", !busy, ChatIcon.Pencil) { editing = flow }
                    if (node?.input == true && !requiresDive) Button(onClick = { adding = true }, enabled = !busy, shape = CompactShape,
                        modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                        ChatIcon.Plus.Draw(LocalContentColor.current)
                        Spacer(Modifier.width(8.dp))
                        Text("Add task")
                    }
                }
                FlowActivity(index, node, busy, vertical, tabs, active, selection, select = { jobs = it },
                    confirm = { confirming = it }, onSelect = { nodeId = it }, open = { controller.openJob(it, open) })
            }
        }
        confirming?.let { batch ->
            // A refreshed clock sample does not change the confirmed set of results.
            val currentBatch = index.batches[batch.agentId]?.find { it.canTrigger && it.version == batch.version &&
                it.provider == batch.provider && it.taskId == batch.taskId && it.runIds == batch.runIds }
            AlertDialog(onDismissRequest = ::back, title = { Text("Trigger ${batch.agentName} now?") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("The trigger conditions are incomplete. This will send all ${batch.resultsLabel} to ${batch.agentName} " +
                        "and reset this batch’s counters.")
                    if (currentBatch == null) Failure("This batch changed. Cancel and review the pending results.")
                }
            }, dismissButton = { TextButton(onClick = ::back) { Text("Cancel") } }, confirmButton = {
                Button(enabled = !busy && currentBatch != null, shape = CompactShape, onClick = {
                    confirming = null
                    currentBatch?.let(controller::triggerFlow)
                }) { Text("Trigger now") }
            })
        }
        if (deleting.isNotEmpty()) {
            val label = if (deleting.size == 1) "Delete job" else "Delete ${deleting.size} jobs"
            AlertDialog(onDismissRequest = ::back, title = { Text("$label?") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    deleting.forEach { id ->
                        val run = index.byId.getValue(id)
                        Text(verdictSuffix("${run.label} · ${run.statusLabel}", run.statusLabel, run.verdictColor))
                    }
                    Muted("This removes the selected jobs and their waiting results from the flow. Tasks and conversation history are kept.")
                    state.flowError?.let { Failure(it) }
                }
            }, dismissButton = { TextButton(onClick = ::back, enabled = !state.updatingFlow) { Text("Cancel") } }, confirmButton = {
                DeleteButton(label, !busy) {
                    controller.deleteFlowRuns(deleting, selection::visibleRuns) { jobs = FlowJobSelection(selection.key) }
                }
            })
        }
        if (adding && !requiresDive) {
            var request by remember { mutableStateOf("") }
            AlertDialog(onDismissRequest = { if (!busy) adding = false }, title = { Text("Add task") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field("What needs to be done?", request, { request = it }, lines = 4, enabled = !state.updatingFlow)
                    state.flowError?.let { Failure(it) }
                }
            }, dismissButton = { TextButton(onClick = ::back, enabled = !busy) { Text("Cancel") } }, confirmButton = {
                Button(enabled = !busy && request.isNotBlank(), shape = CompactShape, onClick = {
                    controller.submitFlow(flow.id, request) {
                        adding = false
                        nodeId = ""
                    }
                }) { Text("Add task") }
            })
        }
    }
}

internal class FlowActivityIndex(live: FlowState, val flow: Flow, flowTriggers: Boolean = true) {
    val nodes = flow.stages.flatten().associateBy { it.id }
    val agents = nodes.filterValues { !it.input }
    val firstInput = nodes.values.firstOrNull { it.input }
    val runs = live.runs.asReversed().filter { it.flowId == flow.id }
    val tasks = live.tasks.asReversed().filter { it.flowId == flow.id }
    val requests = tasks.associate { it.id to it.request }
    val byId = runs.associateBy { it.id }
    // Keep the job ID for navigation, but display the exact result waiting in the batch.
    val pendingById = buildMap {
        for (run in runs) {
            put(run.switchActivation.ifBlank { run.id }, run)
            for (previous in run.switchHistory) put(previous.id, run.copy(
                status = previous.status, output = previous.output, results = previous.results))
        }
    }
    val byTask = runs.asReversed().groupBy { it.taskId }
    val byAgent = runs.groupBy { it.agentId }
    val batches = live.batches.filter { flowTriggers && it.flowId == flow.id }.groupBy { it.agentId }
    // Older daemons may still report batches for agents removed from the current graph.
    val previousBatches = batches.filterKeys { it !in agents }.values.flatten()
    // A result can be batched for one recipient and still be in another's legacy queue.
    val queues = live.queues.filter { it.flowId == flow.id }.groupBy { it.agentId }.mapValues { (agent, rows) ->
        val batched = batches[agent]?.flatMapTo(mutableSetOf()) { it.runIds } ?: return@mapValues rows
        rows.map { it.copy(runIds = it.runIds - batched) }.filter { it.runIds.isNotEmpty() }
    }.filterValues { it.isNotEmpty() }
    val pendingCounts = (batches.keys + queues.keys).associateWith { agent ->
        batches[agent].orEmpty().sumOf { it.runIds.size } + queues[agent].orEmpty().sumOf { it.runIds.size }
    }

    fun taskLabel(task: FlowTask): String {
        val input = task.inputName.trim().ifEmpty { nodes[task.inputId]?.takeIf { it.input }?.label ?: task.inputId }
        val prefix = if (input.isBlank()) "" else "$input "
        return "$prefix#${task.taskNumber ?: task.id} ${task.request}"
    }
}

@Composable
internal fun FlowTab(selected: Boolean, select: () -> Unit, horizontalPadding: Dp = 10.dp, content: @Composable () -> Unit) {
    Box(Modifier.clip(CompactShape)
        .then(if (selected) Modifier.background(SelectedSurface) else Modifier)
        .selectable(selected, role = Role.Tab) { if (!selected) select() }
        .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = horizontalPadding, vertical = 6.dp),
        contentAlignment = Alignment.Center) { content() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobTabs(tabs: List<FlowJobTab>, selection: FlowJobSelection, select: (FlowJobSelection) -> Unit) {
    FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (tab in tabs) {
            val selected = tab.key == selection.key
            FlowTab(selected, { select(selection.forTab(tab)) }) {
                val color = flowVerdictColor(tab.key.filter) ?:
                    if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                Text("${tab.label} ${tab.runs.size}", Modifier.verdictContrast(color), style = MaterialTheme.typography.labelLarge, color = color)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowActivity(index: FlowActivityIndex, node: FlowAgent?, busy: Boolean, vertical: Boolean,
                         tabs: List<FlowJobTab>, active: FlowJobTab?, selection: FlowJobSelection, select: (FlowJobSelection) -> Unit,
                         confirm: (FlowBatch) -> Unit, onSelect: (String) -> Unit, open: (FlowRun) -> Unit) {
    val agent = node?.takeUnless { it.input }
    var expandedTask by rememberSaveable(index.flow.id, agent?.id) { mutableStateOf<String?>(null) }
    val all = index.byAgent[agent?.id].orEmpty()
    val runs = active?.runs.orEmpty()
    val jobs = selection.ids
    val divider = MaterialTheme.colorScheme.onSurface.copy(alpha = .1f)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        item {
            HorizontalDivider(color = divider)
            FlowGraph(index.flow, index.runs, node?.id, onSelect, pendingCounts = index.pendingCounts, vertical = vertical)
            HorizontalDivider(color = divider)
        }
        item {
            FlowRow(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Column {
                    val count = if (agent == null) index.tasks.count { it.status == "running" } else all.count { it.status == "running" }
                    Text(if (agent == null) "Tasks ${index.tasks.size}" else "Jobs ${all.size}", Modifier.semantics { stateDescription = "$count running" },
                        style = MaterialTheme.typography.titleMedium)
                    if (jobs != null) Muted("${jobs.size} selected")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (agent != null) {
                        SelectionButton(jobs != null, !busy && (jobs != null || runs.any { it.canDelete })) {
                            select(selection.copy(ids = if (jobs == null) emptySet() else null))
                        }
                        if (jobs != null) DeleteButton("Delete selected jobs", !busy && jobs.isNotEmpty()) { select(selection.copy(confirming = true)) }
                    }
                }
            }
        }
        val pending = if (agent == null) index.previousBatches else index.batches[agent.id].orEmpty()
        for (batch in pending) {
            item { PendingBatch(batch, busy, confirm) }
            items(batch.runIds, key = { "pending:${batch.agentId}:$it" }) { id -> index.pendingById[id]?.let { PendingJob(it, open) } }
        }
        if (agent == null) {
            if (index.tasks.isEmpty()) item { Muted("No tasks yet.") }
            items(index.tasks, key = { "task:${it.id}" }) { task ->
                val related = index.byTask[task.id].orEmpty()
                HorizontalDivider(color = divider)
                val expanded = expandedTask == task.id && related.isNotEmpty()
                TaskRow(task, index.taskLabel(task), related, expanded, open) { expandedTask = if (expanded) null else task.id }
            }
        } else {
            item { WaitingResults(agent, index, open) }
            item { JobTabs(tabs, selection, select) }
            if (runs.isEmpty()) item { Muted(if (all.isEmpty()) "No jobs yet." else "No jobs in this tab.") }
            items(runs, key = { it.id }) { run ->
                HorizontalDivider(color = divider)
                val checked = jobs?.contains(run.id)
                FlowRunRow(run, index.requests[run.taskId].orEmpty(), busy, checked) {
                    if (jobs == null) open(run)
                    else select(selection.copy(ids = if (checked == true) jobs - run.id else jobs + run.id))
                }
                if (run.sessionId.isEmpty() && !run.crewmateCheck) {
                    if (run.switchNode) FlowJobOutput(run)
                    else if (run.output.isNotBlank()) Failure(run.output)
                }
            }
        }
    }
}

@Composable
private fun FlowRunRow(run: FlowRun, request: String, busy: Boolean, checked: Boolean?, click: () -> Unit) {
    val enabled = if (checked != null) !busy && run.canDelete else run.canOpenOrRead
    Row(Modifier.fillMaxWidth()
        .then(if (checked == true) Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f)) else Modifier)
        .semantics { if (checked != null) selected = checked }
        .clickable(enabled = enabled, onClick = click)
        .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (checked != null) SelectionMark(checked, run.canDelete)
        JobSignal(run)
        Column(Modifier.weight(1f)) {
            if (run.humanValidation) {
                Text(request.ifBlank { "Task #${run.taskId}" }, style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Muted("${run.numberLabel} · ${run.sourceName}")
                FlowStatus(run)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(run.agentName, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    FlowStatus(run)
                }
                Text("${run.numberLabel} $request", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (run.crewmateCheck) {
                    if (run.checkDetail.isNotEmpty()) Muted(run.checkDetail)
                    if (checked == null && run.diveId.isNotBlank()) Text("Open original dive", color = Lagoon, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (run.crewmateCheck && run.diveId.isNotBlank() && checked == null) ChatIcon.Right.Draw(Lagoon)
    }
}

internal fun taskTriggerGroups(runs: List<FlowRun>): List<List<FlowRun>> {
    val groups = mutableListOf<MutableList<FlowRun>>()
    for (run in runs) {
        val group = groups.lastOrNull()
        val first = group?.first()
        // A join may also consume older results. Only the last parent triggered these siblings.
        if (group != null && first != null && !first.manual && !run.manual && first.flowVersion == run.flowVersion &&
            first.parents.lastOrNull() == run.parents.lastOrNull() &&
            (run.parents.isNotEmpty() || (first.previousContext.isNullOrEmpty() && run.previousContext.isNullOrEmpty())) &&
            group.none { it.agentId == run.agentId }) {
            group.add(run)
        } else groups.add(mutableListOf(run))
    }
    return groups
}

@Composable
private fun TaskRow(task: FlowTask, label: String, runs: List<FlowRun>, expanded: Boolean, open: (FlowRun) -> Unit, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = runs.isNotEmpty(),
        onClickLabel = if (expanded) "Collapse job history" else "Expand job history", onClick = toggle),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        when {
            runs.any { it.needsDecision } -> JobStatusSignal("waiting", "Awaiting decision")
            runs.any { it.taskPaused } -> TaskPausedIcon()
            runs.any { it.status == "running" } -> RunningJobBuoy()
            runs.any { it.status == "queued" } -> JobStatusSignal("queued", "Queued")
        }
        Muted(when (runs.size) { 0 -> "No jobs"; 1 -> "1 job"; else -> "${runs.size} jobs" })
        if (runs.isNotEmpty()) Chevron(MaterialTheme.colorScheme.onSurfaceVariant, if (expanded) 0f else -90f)
    }
    if (!expanded) return
    val groups = remember(runs) { taskTriggerGroups(runs) }
    var anchor by rememberSaveable(task.flowId, task.id) { mutableStateOf<String?>(null) }
    val page = groups.indexOfFirst { it.first().id == anchor }.takeIf { it >= 0 } ?: groups.lastIndex
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(Slate, CompactShape)) {
        if (groups.size > 1) TriggerNavigation(page, groups.lastIndex) { target ->
            anchor = if (target == groups.lastIndex) null else groups[target].first().id
        }
        groups[page].forEach { run ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = run.canOpenOrRead,
                onClickLabel = when {
                    run.crewmateCheck -> "Open original dive"
                    run.sessionId.isNotBlank() -> "Open conversation"
                    else -> "Mark as read"
                }) { open(run) }
                .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JobSignal(run)
                Column(Modifier.weight(1f)) {
                    FlowVerdict(run.statusLabel, run.label.replace('\n', ' ').replace('\r', ' '), run.verdictColor)
                    if (run.output.isNotBlank()) Text(run.output, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (run.crewmateCheck && run.diveId.isNotBlank()) Text("Open original dive", color = Lagoon, style = MaterialTheme.typography.labelLarge)
                }
                if (run.conversationId.isNotBlank()) ChatIcon.Right.Draw(MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun TriggerNavigation(page: Int, last: Int, goTo: (Int) -> Unit) {
    @Composable fun arrow(label: String, icon: ChatIcon, target: Int, reverse: Boolean = false) {
        IconButton(onClick = { goTo(target) }, enabled = target in 0..last && target != page,
            modifier = Modifier.semantics { contentDescription = label }) {
            icon.Draw(LocalContentColor.current, Modifier.size(20.dp).rotate(if (reverse) 180f else 0f))
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        arrow("First step", ChatIcon.Last, 0, reverse = true)
        arrow("Previous step", ChatIcon.Right, page - 1, reverse = true)
        Muted("${page + 1} of ${last + 1}")
        arrow("Next step", ChatIcon.Right, page + 1)
        arrow("Latest step", ChatIcon.Last, last)
    }
}

private val FlowBatch.resultsLabel get() = if (runIds.size == 1) "1 result" else "${runIds.size} results"

@Composable
private fun PendingBatch(batch: FlowBatch, busy: Boolean, confirm: (FlowBatch) -> Unit) {
    val count = batch.runIds.size
    val scope = if (batch.taskId.isEmpty()) "Across tasks" else "Task #${batch.taskId}"
    Panel(Modifier.padding(vertical = 8.dp)) {
        Text("Pending results for ${batch.agentName}", style = MaterialTheme.typography.titleMedium)
        Muted("$scope · Version ${batch.version} · ${batch.provider}")
        FlowTriggerTree(batch.trigger)
        if (batch.hint.isNotBlank()) Muted(batch.hint)
        Muted("$count pending · Oldest first")
        if (batch.canTrigger && count > 0) Button(onClick = { confirm(batch) }, enabled = !busy, shape = CompactShape) {
            Text("Trigger now with ${batch.resultsLabel}")
        }
    }
}

@Composable
private fun PendingJob(run: FlowRun, open: (FlowRun) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(enabled = run.conversationId.isNotBlank(), onClickLabel = "Open conversation") { open(run) }
            .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            JobSignal(run)
            Box(Modifier.weight(1f).padding(start = 4.dp)) { FlowVerdict(run.statusLabel, run.label, run.verdictColor) }
            if (run.conversationId.isNotBlank()) ChatIcon.Right.Draw(MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (run.output.isNotBlank() || run.results.isNotEmpty()) {
            var expanded by remember(run.id) { mutableStateOf(false) }
            TextButton(onClick = { expanded = true }) { Text("Output") }
            if (expanded) AlertDialog(onDismissRequest = { expanded = false }, title = { FlowVerdict(run.statusLabel, run.label, run.verdictColor) },
                text = { Column(Modifier.verticalScrollCompat()) { FlowJobOutput(run) } },
                confirmButton = { TextButton(onClick = { expanded = false }) { Text("Close") } })
        }
    }
}

@Composable
private fun WaitingResults(agent: FlowAgent, index: FlowActivityIndex, open: (FlowRun) -> Unit) {
    val pending = index.queues[agent.id].orEmpty().associate { it.sourceId to it.runIds }
    if (pending.values.none { it.isNotEmpty() }) return
    Panel {
        Text("Results waiting for ${agent.name}", style = MaterialTheme.typography.titleMedium)
        Muted("Oldest first")
        for (source in agent.rules.filterNot { it.event == "input" }.map { it.agentId }.toSet() + pending.keys) {
            val ids = pending[source].orEmpty()
            val name = index.agents[source]?.name ?: index.pendingById[ids.firstOrNull()]?.agentName ?: source
            Muted("$name · ${ids.size} waiting")
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                ids.mapNotNull { index.pendingById[it] }.forEach { run ->
                    TextButton(enabled = run.conversationId.isNotBlank(), onClick = { open(run) }) {
                        JobSignal(run)
                        Text(run.numberLabel, Modifier.padding(start = 4.dp))
                    }
                }
            }
        }
    }
}
