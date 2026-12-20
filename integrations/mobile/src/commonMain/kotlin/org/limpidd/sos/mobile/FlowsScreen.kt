package org.limpidd.sos.mobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.session_anchor

@Composable
internal fun UnreadBell(failed: Boolean) {
    ChatIcon.Bell.Draw(if (failed) Rose else Mint, Modifier.size(18.dp).semantics { contentDescription = "Unread results" })
}

@Composable
internal fun FlowSignals(flows: List<Flow>, runs: List<FlowRun>) {
    val running = remember(flows, runs) {
        val enabled = flows.associate { flow -> flow.id to flow.stages.flatten().filter { !it.input && it.notify }.map { it.id }.toSet() }
        runs.any { it.status == "running" && enabled[it.flowId]?.contains(it.agentId) == true }
    }
    if (running) LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant)
    if (runs.any { it.unread }) UnreadBell(runs.any { it.unread && it.status != "success" })
}

@Composable
private fun FlowHeader(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        IconButton(onClick = back, modifier = Modifier.semantics { contentDescription = "Back" }) {
            ChatIcon.Back.Draw(LocalContentColor.current, Modifier.size(22.dp))
        }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        actions()
    }
}

private enum class FlowTab { ALL_JOBS, JOBS }
private data class FlowView(val tab: FlowTab = FlowTab.ALL_JOBS, val agentId: String = "")

@Composable
internal fun FlowsScreen(state: MobileState, controller: MobileController, initialFlow: String, home: () -> Unit, open: (String) -> Unit) {
    var selected by remember { mutableStateOf(initialFlow) }
    var editing by remember { mutableStateOf<Flow?>(null) }
    var adding by remember { mutableStateOf(false) }
    var view by remember(selected) { mutableStateOf(FlowView()) }
    var deleteId by remember(selected) { mutableStateOf<String?>(null) }
    var confirming by remember(selected) { mutableStateOf<FlowBatch?>(null) }
    val live = state.flowState
    val deleting = deleteId?.let { id -> live.runs.find { it.flowId == selected && it.id == id && it.canDelete } }
    if (deleteId != null && deleting == null) SideEffect { deleteId = null }
    val busy = state.flowBusy || !state.connected || !state.agentFlows
    fun back() {
        if (state.updatingFlow && (editing != null || adding || deleting != null)) return
        when {
            confirming != null -> confirming = null
            deleting != null -> deleteId = null
            adding -> adding = false
            editing != null -> editing = null
            selected.isNotEmpty() -> selected = ""
            else -> home()
        }
    }
    PlatformBack(true, ::back)
    editing?.let { draft ->
        // A refresh from a running agent must not dismiss the keyboard during an edit.
        FlowEditor(draft, live.runs, state.updatingFlow, !busy, state.flowError, { updated ->
            controller.saveFlow(updated) { id ->
                selected = id
                editing = null
                view = FlowView()
            }
        }, ::back, flowTriggers = state.flowTriggers)
        return
    }
    val current = live.flows.find { it.id == selected }
    val graph = remember(current) { current?.asGraph() }
    val index = remember(live, graph, state.flowTriggers) { graph?.let { FlowActivityIndex(live, it, state.flowTriggers) } }
    if (confirming != null && index == null) SideEffect { confirming = null }
    val selectedAgent = index?.agents?.get(view.agentId)
    if (index != null && view.agentId.isNotEmpty() && view.agentId !in index.nodes) SideEffect { view = view.copy(agentId = "") }
    Column(Modifier.fillMaxSize()) {
        FlowHeader(index?.flow?.name ?: "Flows", ::back) {
            if (index == null) {
                Button(onClick = { editing = Flow() }, enabled = !busy, shape = CompactShape) { Text("New flow") }
            } else {
                FlowSignals(listOf(index.flow), index.runs)
                if (selectedAgent == null) {
                    Button(onClick = { adding = true }, enabled = !busy, shape = CompactShape) { Text("Add task") }
                }
            }
        }
        if (!adding && deleting == null) state.flowError?.let { error ->
            Failure(error)
            TextButton(onClick = { controller.listFlows() }, enabled = !busy) { Text("Retry") }
        }
        if (index == null) {
            val grouped = remember(live.runs) { live.runs.groupBy { it.flowId } }
            LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                if (live.flows.isEmpty()) item { if (busy) Progress("Loading flows…") else Muted("No flows yet.") }
                items(live.flows, key = { it.id }) { item ->
                    Row(Modifier.fillMaxWidth().clickable { selected = item.id }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ChatIcon.Flows.Draw(LocalContentColor.current)
                        Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (item.paused) Muted("Paused")
                        FlowSignals(listOf(item), grouped[item.id].orEmpty())
                        ChatIcon.Right.Draw(MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            return@Column
        }
        val flow = index.flow
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { controller.pauseFlow(flow.id, !flow.paused) }, enabled = !busy) {
                Text(if (flow.paused) "Resume flow" else "Pause flow")
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { editing = flow }, enabled = !busy) { Text("Edit flow") }
        }
        FlowActivity(index, view, selectedAgent, busy, { confirming = it }, { deleteId = it }, { view = it }) { run ->
            if (run.sessionId.isNotBlank()) open(run.sessionId) else if (run.unread) controller.readFlow(run.id)
        }
        confirming?.let { batch ->
            val currentBatch = batch in index.batches[batch.agentId].orEmpty()
            AlertDialog(onDismissRequest = ::back, title = { Text("Trigger ${batch.agentName} now?") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("The trigger conditions are incomplete. This will send all ${batch.resultsLabel} to ${batch.agentName} " +
                        "and reset this batch’s counters.")
                    if (!currentBatch) Failure("This batch changed. Cancel and review the pending results.")
                }
            }, dismissButton = { TextButton(onClick = ::back) { Text("Cancel") } }, confirmButton = {
                Button(enabled = !busy && currentBatch, onClick = {
                    confirming = null
                    controller.triggerFlow(batch)
                }) { Text("Trigger now") }
            })
        }
        if (deleting != null) {
            AlertDialog(onDismissRequest = ::back, title = { Text("Delete job?") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${deleting.label} · ${deleting.status}")
                    Muted("This removes the job and its waiting results from the flow. The task and conversation history are kept.")
                    state.flowError?.let { Failure(it) }
                }
            }, dismissButton = { TextButton(onClick = ::back, enabled = !state.updatingFlow) { Text("Cancel") } }, confirmButton = {
                DeleteButton("Delete job", !busy) { controller.deleteFlowRun(deleting.id) }
            })
        }
        if (adding) {
            var request by remember { mutableStateOf("") }
            AlertDialog(onDismissRequest = { if (!busy) adding = false }, title = { Text("Add task") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field("What needs to be done?", request, { request = it }, lines = 4, enabled = !state.updatingFlow)
                    state.flowError?.let { Failure(it) }
                }
            }, dismissButton = { TextButton(onClick = ::back, enabled = !busy) { Text("Cancel") } }, confirmButton = {
                Button(enabled = !busy && request.isNotBlank(), onClick = {
                    controller.submitFlow(flow.id, request) {
                        adding = false
                        view = FlowView(if (flow.paused) FlowTab.JOBS else FlowTab.ALL_JOBS)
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
    val byTask = runs.groupBy { it.taskId }
    val byAgent = runs.groupBy { it.agentId }
    val batches = live.batches.filter { flowTriggers && it.flowId == flow.id }.groupBy { it.agentId }
    // Frozen jobs may still target an agent removed from the current graph.
    val previousBatches = batches.filterKeys { it !in agents }.values.flatten()
    // A result can be batched for one recipient and still be in another's legacy queue.
    val queues = live.queues.filter { it.flowId == flow.id }.groupBy { it.agentId }.mapValues { (agent, rows) ->
        val batched = batches[agent]?.flatMapTo(mutableSetOf()) { it.runIds } ?: return@mapValues rows
        rows.map { it.copy(runIds = it.runIds - batched) }.filter { it.runIds.isNotEmpty() }
    }.filterValues { it.isNotEmpty() }
    val pendingCounts = (batches.keys + queues.keys).associateWith { agent ->
        batches[agent].orEmpty().sumOf { it.runIds.size } + queues[agent].orEmpty().sumOf { it.runIds.size }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowActivity(index: FlowActivityIndex, view: FlowView, agent: FlowAgent?, busy: Boolean,
                         confirm: (FlowBatch) -> Unit, delete: (String) -> Unit, onView: (FlowView) -> Unit, open: (FlowRun) -> Unit) {
    val tab = view.tab
    val showTasks = tab == FlowTab.JOBS && agent == null
    val agentRuns = agent?.let { index.byAgent[it.id].orEmpty() }
    val runs = remember(index, view) {
        (if (tab == FlowTab.ALL_JOBS) index.runs else agentRuns.orEmpty()).sortedByDescending { it.status == "running" }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
        item {
            val selected = index.nodes[view.agentId] ?: index.firstInput
            FlowGraph(index.flow, index.runs, selected?.id, { onView(FlowView(FlowTab.JOBS, it)) }, pendingCounts = index.pendingCounts)
        }
        items(index.runs.filter { it.unread }, key = { "unread:${it.id}" }) { run ->
            TextButton(onClick = { open(run) }, modifier = Modifier.fillMaxWidth(), shape = CompactShape) {
                UnreadBell(run.status != "success")
                Text("${run.label} · ${run.status}", Modifier.weight(1f).padding(start = 8.dp))
                ChatIcon.Right.Draw(LocalContentColor.current)
            }
        }
        item {
            FlowRow(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    @Composable fun button(target: FlowTab, label: String) {
                        TextButton(onClick = { onView(view.copy(tab = target)) }, shape = CompactShape,
                            modifier = Modifier.semantics { selected = tab == target }, colors = ButtonDefaults.textButtonColors(
                                containerColor = if (tab == target) SelectedSurface else MaterialTheme.colorScheme.background)) { Text(label) }
                    }
                    button(FlowTab.ALL_JOBS, "All Jobs ${index.runs.size}")
                    button(FlowTab.JOBS, "Jobs ${agentRuns?.size ?: index.tasks.size}")
                }
                val count = if (showTasks) index.tasks.count { it.status == "running" } else runs.count { it.status == "running" }
                Muted((if (index.flow.paused) "Paused · " else "") + "$count running")
            }
        }
        val pending = when {
            agent == null -> index.previousBatches
            tab == FlowTab.JOBS -> index.batches[agent.id].orEmpty()
            else -> emptyList()
        }
        for (batch in pending) {
            item { PendingBatch(batch, busy, confirm) }
            items(batch.runIds, key = { "pending:${batch.agentId}:$it" }) { id -> index.byId[id]?.let { PendingJob(it, open) } }
        }
        if (showTasks) {
            if (index.tasks.isEmpty()) item { Muted("No tasks yet.") }
            items(index.tasks, key = { "task:${it.id}" }) { task ->
                val related = index.byTask[task.id].orEmpty()
                val target = related.firstOrNull { it.status == "running" && it.sessionId.isNotEmpty() }
                    ?: related.firstOrNull { it.sessionId.isNotEmpty() }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().clickable(enabled = target != null) { target?.let(open) }.padding(vertical = 10.dp)) {
                    Text("#${task.id} ${task.request}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Muted(task.statusLabel)
                }
                TaskRuns(related, open)
            }
        } else {
            if (tab == FlowTab.JOBS && agent != null) item { WaitingResults(agent, index, open) }
            if (runs.isEmpty()) item { Muted("No jobs yet.") }
            items(runs, key = { it.id }) { run ->
                HorizontalDivider()
                FlowRunRow(run, index.requests[run.taskId].orEmpty(), busy, open, delete)
                if (run.sessionId.isEmpty() && run.output.isNotBlank()) Failure(run.output)
            }
        }
    }
}

@Composable
private fun FlowRunRow(run: FlowRun, request: String, busy: Boolean, open: (FlowRun) -> Unit, delete: (String) -> Unit) {
    val enabled = !busy && run.canDelete
    val label = run.label
    var menu by remember(run.id, enabled) { mutableStateOf<Boolean?>(null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(enabled = run.sessionId.isNotEmpty()) { open(run) }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (run.status == "running") LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant)
            else if (run.status != "queued") AnimatedSignal(Res.drawable.session_anchor, Sand, Modifier.size(32.dp), true)
            Column(Modifier.weight(1f)) {
                Text(run.agentName, style = MaterialTheme.typography.titleMedium)
                Text("${run.numberLabel} $request", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(run.status.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.labelLarge,
                color = if (run.status == "failure" || run.status == "error") Rose else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            IconButton({ menu = true }, Modifier.semantics { contentDescription = "More actions: $label" }, enabled = enabled) {
                ConversationEllipsis()
            }
            menu?.let { expanded -> DropdownMenu(expanded, { menu = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
                DropdownMenuItem({ Text("Delete job", color = Rose) }, { menu = false; delete(run.id) })
            } }
        }
    }
}

@Composable
private fun TaskRuns(runs: List<FlowRun>, open: (FlowRun) -> Unit) {
    if (runs.isEmpty()) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Muted("Jobs", Modifier.width(84.dp))
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            runs.forEach { run ->
                TextButton(onClick = { open(run) }, enabled = run.sessionId.isNotEmpty()) {
                    if (run.status == "running") LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(run.label)
                    if (run.status == "failure" || run.status == "error") Text(" · ${run.status}", color = Rose)
                }
            }
        }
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
        Row(Modifier.weight(1f).clickable(enabled = run.sessionId.isNotBlank(), onClickLabel = "Open conversation") { open(run) }
            .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { FlowVerdict(run.status, run.label) }
            if (run.sessionId.isNotBlank()) ChatIcon.Right.Draw(MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (run.output.isNotBlank()) {
            var expanded by remember(run.id) { mutableStateOf(false) }
            TextButton(onClick = { expanded = true }) { Text("Output") }
            if (expanded) AlertDialog(onDismissRequest = { expanded = false }, title = { FlowVerdict(run.status, run.label) },
                text = { Text(run.output, Modifier.verticalScrollCompat()) },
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
        Muted((if (agent.scope == "flow") "Across tasks · " else "") + "Oldest first")
        for (source in agent.rules.filterNot { it.event == "input" }.map { it.agentId }.toSet() + pending.keys) {
            val ids = pending[source].orEmpty()
            val name = index.agents[source]?.name ?: index.byId[ids.firstOrNull()]?.agentName ?: source
            Muted("$name · ${ids.size} waiting")
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                ids.mapNotNull { index.byId[it] }.forEach { run ->
                    TextButton(enabled = run.sessionId.isNotBlank(), onClick = { open(run) }) { Text(run.numberLabel) }
                }
            }
        }
    }
}
