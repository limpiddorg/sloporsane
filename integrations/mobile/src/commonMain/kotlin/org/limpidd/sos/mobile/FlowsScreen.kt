package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.session_anchor

@Composable
private fun UnreadBell(failed: Boolean) {
    ChatIcon.Bell.Draw(if (failed) Rose else Mint, Modifier.size(18.dp).semantics { contentDescription = "Unread results" })
}

@Composable
internal fun FlowSignals(flows: List<Flow>, runs: List<FlowRun>) {
    val running = remember(flows, runs) {
        val enabled = flows.associate { flow -> flow.id to flow.stages.flatten().filter { it.notify }.map { it.id }.toSet() }
        runs.any { it.status == "running" && enabled[it.flowId]?.contains(it.agentId) == true }
    }
    if (running) LoadingBuoy(Lagoon)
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

private enum class FlowTab { ALL_RUNS, RUNS, TASKS }
private data class FlowView(val tab: FlowTab = FlowTab.ALL_RUNS, val agentId: String = "")

@Composable
internal fun FlowsScreen(state: MobileState, controller: MobileController, initialFlow: String, home: () -> Unit, open: (String) -> Unit) {
    var selected by remember { mutableStateOf(initialFlow) }
    var editing by remember { mutableStateOf<Flow?>(null) }
    var adding by remember { mutableStateOf(false) }
    var view by remember(selected) { mutableStateOf(FlowView()) }
    var deleteId by remember(selected) { mutableStateOf<String?>(null) }
    val live = state.flowState
    val deleting = deleteId?.let { id -> live.runs.find { it.flowId == selected && it.id == id && it.canDelete } }
    if (deleteId != null && deleting == null) SideEffect { deleteId = null }
    val busy = state.flowBusy || !state.connected || !state.agentFlows
    fun back() {
        if (state.updatingFlow && (editing != null || adding || deleting != null)) return
        when {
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
        FlowEditor(draft, state.updatingFlow, !busy, state.flowError, { updated ->
            controller.saveFlow(updated) { id ->
                selected = id
                editing = null
                view = FlowView()
            }
        }, ::back)
        return
    }
    val index = remember(live, selected) {
        live.flows.find { it.id == selected }?.let { FlowActivityIndex(live, it) }
    }
    val selectedAgent = index?.agents?.get(view.agentId)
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
        FlowActivity(index, view, selectedAgent, busy, { deleteId = it }, { view = it }) { run ->
            if (run.sessionId.isNotBlank()) open(run.sessionId) else if (run.unread) controller.readFlow(run.id)
        }
        if (deleting != null) {
            AlertDialog(onDismissRequest = ::back, title = { Text("Delete run?") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${deleting.label} · ${deleting.status}")
                    Muted("This removes the run and its waiting results from the flow. The task and conversation history are kept.")
                    state.flowError?.let { Failure(it) }
                }
            }, dismissButton = { TextButton(onClick = ::back, enabled = !state.updatingFlow) { Text("Cancel") } }, confirmButton = {
                DeleteButton("Delete run", !busy) { controller.deleteFlowRun(deleting.id) }
            })
        }
        if (adding) {
            var request by remember { mutableStateOf("") }
            AlertDialog(onDismissRequest = { if (!busy) adding = false }, title = { Text("Add task") }, text = {
                Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field("What needs to be done?", request, { request = it }, lines = 4, enabled = !state.updatingFlow)
                    for (agent in flow.stages.flatten()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ModeGlyph(agent.mode)
                            Text("${agent.name} · ${agent.mode.replaceFirstChar { it.uppercase() }}", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Muted("Sane agents have read-only access. Slop agents can make changes, subject to your permissions.")
                    state.flowError?.let { Failure(it) }
                }
            }, dismissButton = { TextButton(onClick = ::back, enabled = !busy) { Text("Cancel") } }, confirmButton = {
                Button(enabled = !busy && request.isNotBlank(), onClick = {
                    controller.submitFlow(flow.id, request) {
                        adding = false
                        view = FlowView(if (flow.paused) FlowTab.TASKS else FlowTab.ALL_RUNS)
                    }
                }) { Text("Add task") }
            })
        }
    }
}

// Keep links across tasks even when the user filters the list to a single agent.
internal class FlowActivityIndex(live: FlowState, val flow: Flow) {
    val agents = flow.stages.flatten().associateBy { it.id }
    val runs = live.runs.asReversed().filter { it.flowId == flow.id }
    val tasks = live.tasks.asReversed().filter { it.flowId == flow.id }
    val requests = tasks.associate { it.id to it.request }
    val byId = runs.associateBy { it.id }
    val byTask = runs.groupBy { it.taskId }
    val byAgent = runs.groupBy { it.agentId }
    val children = mutableMapOf<String, MutableList<FlowRun>>()
    val queues = live.queues.filter { it.flowId == flow.id }.groupBy { it.agentId }
    init {
        for (run in runs) for (parent in run.parents) children.getOrPut(parent) { mutableListOf() }.add(run)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowActivity(index: FlowActivityIndex, view: FlowView, agent: FlowAgent?, busy: Boolean,
                         delete: (String) -> Unit, onView: (FlowView) -> Unit, open: (FlowRun) -> Unit) {
    val tab = if (view.tab == FlowTab.RUNS && agent == null) FlowTab.ALL_RUNS else view.tab
    val agentRuns = index.byAgent[view.agentId].orEmpty()
    val runs = remember(index, tab, agent) {
        (if (tab == FlowTab.RUNS) agentRuns else index.runs).sortedByDescending { it.status == "running" }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
        item { FlowGraph(index, agent, onView) }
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
                    @Composable fun button(target: FlowTab, label: String, enabled: Boolean = true) {
                        TextButton(onClick = { onView(view.copy(tab = target)) }, enabled = enabled, shape = CompactShape,
                            modifier = Modifier.semantics { selected = tab == target }, colors = ButtonDefaults.textButtonColors(
                                containerColor = if (tab == target) SelectedSurface else MaterialTheme.colorScheme.background)) { Text(label) }
                    }
                    button(FlowTab.ALL_RUNS, "All Runs ${index.runs.size}")
                    button(FlowTab.RUNS, if (agent == null) "Runs" else "Runs ${agentRuns.size}", enabled = agent != null)
                    button(FlowTab.TASKS, "Tasks ${index.tasks.size}")
                }
                val count = runs.count { it.status == "running" }
                Muted((if (index.flow.paused) "Paused · " else "") + "$count running")
            }
        }
        if (tab == FlowTab.TASKS) {
            if (index.tasks.isEmpty()) item { Muted("No tasks yet.") }
            items(index.tasks, key = { "task:${it.id}" }) { task ->
                val related = index.byTask[task.id].orEmpty()
                val target = related.firstOrNull { it.status == "running" && it.sessionId.isNotEmpty() }
                    ?: related.firstOrNull { it.sessionId.isNotEmpty() }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().clickable(enabled = target != null) { target?.let(open) }.padding(vertical = 10.dp)) {
                    Text("#${task.id} ${task.request}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Muted(task.status.replaceFirstChar { it.uppercase() })
                }
                RelatedRuns("Runs", related, open)
            }
        } else {
            if (tab == FlowTab.RUNS && agent != null) item { WaitingResults(agent, index, open) }
            if (runs.isEmpty()) item { Muted("No runs yet.") }
            items(runs, key = { it.id }) { run ->
                HorizontalDivider()
                FlowRunRow(run, index.requests[run.taskId].orEmpty(), busy, open, delete)
                if (run.sessionId.isEmpty() && run.output.isNotBlank()) Failure(run.output)
                RelatedRuns("Triggered", index.children[run.id].orEmpty(), open)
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
            if (run.status == "running") LoadingBuoy(Lagoon)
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
                DropdownMenuItem({ Text("Delete run", color = Rose) }, { menu = false; delete(run.id) })
            } }
        }
    }
}

@Composable
private fun RelatedRuns(label: String, runs: List<FlowRun>, open: (FlowRun) -> Unit) {
    if (runs.isEmpty()) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Muted(label, Modifier.width(84.dp))
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            runs.forEach { run ->
                TextButton(onClick = { open(run) }, enabled = run.sessionId.isNotEmpty()) {
                    if (run.status == "running") LoadingBuoy(Lagoon)
                    Text(run.label)
                    if (run.status == "failure" || run.status == "error") Text(" · ${run.status}", color = Rose)
                }
            }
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
        for (source in agent.rules.map { it.agentId }.toSet() + pending.keys) {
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

@Composable
private fun FlowGraph(index: FlowActivityIndex, selected: FlowAgent?, onView: (FlowView) -> Unit) {
    val gap = 10.dp
    val width = 148.dp
    val line = MaterialTheme.colorScheme.outline
    val stages = index.flow.stages
    @Composable fun node(active: Boolean, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
        Surface(selected = active, onClick = onClick, shape = CompactShape, modifier = Modifier.width(width),
            color = if (active) SelectedSurface else Slate) {
            Row(Modifier.heightIn(min = 50.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp), content = content)
        }
    }
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            node(selected == null, { onView(FlowView(FlowTab.TASKS)) }) {
                ChatIcon.Flows.Draw(LocalContentColor.current)
                Text("Input", style = MaterialTheme.typography.titleSmall)
            }
            stages.forEachIndexed { i, stage ->
                val previousCount = if (i == 0) 1 else stages[i - 1].size
                Canvas(Modifier.width((width + gap) * maxOf(previousCount, stage.size)).height(28.dp)) {
                    fun x(position: Int, count: Int) = center.x + (position - (count - 1) / 2f) * (width + gap).toPx()
                    for (a in 0 until previousCount) for (b in stage.indices) {
                        val start = x(a, previousCount)
                        val end = x(b, stage.size)
                        drawPath(Path().apply {
                            moveTo(start, 0f)
                            cubicTo(start, center.y, end, center.y, end, size.height - 2.dp.toPx())
                        }, line, style = Stroke(1.dp.toPx()))
                        for (sign in listOf(-1, 1)) drawLine(line, Offset(end, size.height - 2.dp.toPx()),
                            Offset(end + sign * 4.dp.toPx(), size.height - 7.dp.toPx()), 1.dp.toPx())
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    stage.forEach { agent ->
                        val runs = index.byAgent[agent.id].orEmpty()
                        val running = runs.count { it.status == "running" }
                        node(selected?.id == agent.id, { onView(FlowView(FlowTab.RUNS, agent.id)) }) {
                            FlowAgentIcon(agent)
                            Text(agent.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (runs.any { it.unread }) UnreadBell(runs.any { it.unread && it.status != "success" })
                            if (running > 0 && agent.notify) LoadingBuoy(Lagoon, Modifier.size(20.dp))
                            if (running > 0) Muted(running.toString())
                        }
                    }
                }
            }
        }
    }
}
