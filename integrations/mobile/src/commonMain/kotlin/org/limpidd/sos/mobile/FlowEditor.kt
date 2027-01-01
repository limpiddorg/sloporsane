package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.uuid.Uuid

internal enum class FlowNodeKind(val title: String) {
    INPUT("Input"), AGENT("Agent"), SWITCH("Switch"), HUMAN_VALIDATION("Human validation"), CREWMATE_CHECK("Crewmate Check");

    fun availableFor(flow: Flow) = when (this) {
        CREWMATE_CHECK -> flow.crewmateId.isNotBlank()
        HUMAN_VALIDATION -> flow.crewmateId.isBlank()
        else -> true
    }
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newCondition() = SwitchCondition(Uuid.random().toString())

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newNode(kind: FlowNodeKind): FlowAgent {
    val id = Uuid.random().toString()
    return when (kind) {
        FlowNodeKind.INPUT -> FlowAgent(id, kind.title, "list-checks", policy = "any", input = true)
        FlowNodeKind.AGENT -> FlowAgent(id, policy = "any", notifyFailure = true, inboxFailure = true)
        FlowNodeKind.SWITCH -> FlowAgent(id, kind.title, "diamond", mode = "sane", policy = "any", switchNode = true,
            conditions = listOf(newCondition()), criterion = "", onSuccess = "", onFailure = "")
        FlowNodeKind.HUMAN_VALIDATION -> FlowAgent(id, kind.title, "user-round-check", policy = "any", humanValidation = true,
            criterion = "", onSuccess = "", onFailure = "")
        FlowNodeKind.CREWMATE_CHECK -> FlowAgent(id, kind.title, "compass", "cyan", policy = "any",
            crewmateCheck = true, criterion = "", onSuccess = "", onFailure = "")
    }
}

internal val FlowAgent.label get() = name.trim().ifEmpty { "Unnamed" }

internal fun Flow.asGraph(): Flow {
    val nodes = stages.flatten().ifEmpty { listOf(newNode(FlowNodeKind.INPUT), newNode(FlowNodeKind.AGENT)) }
    if (nodes.any { it.input }) return copy(graph = true, stages = listOf(nodes))
    // The first row includes the legacy entry point of each source cycle.
    val starts = FlowGraphLayout(nodes).rows.first().map { it.id }.toSet()
    val input = newNode(FlowNodeKind.INPUT)
    val linked = nodes.map { if (it.id in starts && it.accepts(input)) it.copy(rules = it.rules + FlowRule(input.id, "input")) else it }
    return copy(graph = true, stages = listOf(listOf(input) + linked))
}

private fun FlowAgent.withoutSource(id: String, conditionId: String? = null): FlowAgent {
    fun matches(rule: FlowRule) = rule.agentId == id && (conditionId == null || rule.conditionId == conditionId)
    val removed = rules.find(::matches) ?: return this
    val remaining = rules.filterNot(::matches)
    if (removed.event == "input") return copy(rules = remaining)
    val verdicts = remaining.filterNot { it.event == "input" }
    val count = verdicts.size
    val updated = trigger?.changePort(id, null, conditionId)?.let {
        // Disconnecting the last counted port can leave other routed results without a trigger.
        if (it.children.isEmpty()) TriggerGroup(children = verdicts.map { rule -> rule.triggerCondition() }) else it
    }
    return copy(rules = if (count < 2) remaining.map { it.copy(required = false) } else remaining,
        policy = if (count < 2) "any" else policy,
        minimum = minimum.coerceAtMost(count.coerceAtLeast(1)),
        trigger = updated)
}

internal fun FlowAgent.replacePolicy(): FlowAgent {
    val conditions = mutableListOf<TriggerCondition>()
    val links = rules.map { rule ->
        if (rule.event == "input") return@map rule
        val event = if (rule.event == "contains") "finished" else rule.event
        conditions += TriggerCondition(rule.agentId, event, rule.count, conditionId = rule.conditionId)
        FlowRule(rule.agentId, event, conditionId = rule.conditionId)
    }
    return copy(rules = links, policy = "any", minimum = 1, trigger = TriggerGroup(children = conditions))
}

// Ignore the current override when deciding whether it can be cleared. Feedback
// links only contribute models where they reach another explicit selection.
private fun FlowAgent.canInheritModel(nodes: Map<String, FlowAgent>): Boolean {
    val pending = ArrayDeque(listOf(this))
    val seen = mutableSetOf(id)
    var common: Pair<String, String>? = null
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        if (node.rules.isEmpty()) return false
        for (rule in node.rules) {
            if (rule.event == "input") return false
            if (!seen.add(rule.agentId)) continue
            val source = nodes[rule.agentId] ?: return false
            if (source.input) return false
            val selection = source.selection
            if (selection == null) {
                pending.add(source)
            } else {
                val model = selection.provider to selection.model
                if (common != null && common != model) return false
                common = model
            }
        }
    }
    return common != null
}

internal class FlowDraft(initial: Flow) {
    var flow by mutableStateOf(initial.asGraph())
        private set
    private val agents get() = flow.stages.single()
    private var selected by mutableStateOf(agents.first().id)
    val agent get() = agents.first { it.id == selected }
    private val byId by derivedStateOf { agents.associateBy { it.id } }
    val canInheritModel get() = agent.canInheritModel(byId)
    class Focus(val field: String, val message: String = "") {
        val onCanvas = field == "Flow name" || field == "Graph"
    }
    var focus by mutableStateOf<Focus?>(null)
        private set

    fun select(id: String) {
        selected = id
        focus = null
    }

    fun rename(name: String) {
        flow = flow.copy(name = name)
        focus = null
    }

    fun update(node: FlowAgent) {
        flow = flow.copy(stages = listOf(agents.map {
            if (node.id == it.id && node.input == it.input && node.humanValidation == it.humanValidation &&
                node.crewmateCheck == it.crewmateCheck && node.switchNode == it.switchNode) node else it
        }))
        focus = null
    }

    fun insert(kind: FlowNodeKind) {
        if (!kind.availableFor(flow)) return
        val node = newNode(kind)
        flow = flow.copy(stages = listOf(agents + node), switchSupport = flow.switchSupport || node.switchNode,
            crewmateCheckSupport = flow.crewmateCheckSupport || node.crewmateCheck)
        select(node.id)
        focus = Focus("Name")
    }

    fun addCondition() {
        if (agent.switchNode && agent.conditions.size < 4) update(agent.copy(conditions = agent.conditions + newCondition()))
    }

    fun removeCondition(id: String) {
        if (!agent.switchNode || agent.conditions.size <= 1) return
        val remaining = agent.conditions.filterNot { it.id == id }
        flow = flow.copy(stages = listOf(agents.map { node ->
            val cleaned = node.withoutSource(selected, id)
            if (node.id == selected) cleaned.copy(conditions = remaining) else cleaned
        }))
        focus = null
    }

    val canRemove get() = agents.size > 1

    fun remove() {
        if (!canRemove) return
        val remaining = (agents - agent).map { it.withoutSource(selected) }
        flow = flow.copy(stages = listOf(remaining))
        select(remaining.first().id)
    }

    fun toggle(output: FlowOutput, target: String, flowTriggers: Boolean = true) {
        val node = agents.first { it.id == target }
        val source = agents.firstOrNull { it.id == output.source } ?: return
        if (!node.accepts(source) || output !in source.outputs) return
        val rule = node.rules.find { it.agentId == output.source && it.conditionId == output.conditionId }
        val updated = when {
            rule == null -> {
                val link = FlowRule(output.source, output.event, conditionId = output.conditionId)
                val linked = node.copy(rules = node.rules + link)
                when {
                    output.event == "input" || !node.ordinaryAgent -> linked
                    node.trigger != null -> linked.copy(trigger = node.trigger.addCondition(link))
                    node.verdictRules.isNotEmpty() -> linked
                    flowTriggers -> linked.replacePolicy()
                    else -> linked.copy(policy = "any")
                }
            }
            rule.event == output.event -> node.withoutSource(output.source, output.conditionId)
            else -> {
                val event = when (rule.event) {
                    "finished", "contains" -> if (output.event == "success") "failure" else "success"
                    else -> "finished"
                }
                node.copy(rules = node.rules.map { if (it == rule) it.copy(event = event, match = "") else it },
                    trigger = node.trigger?.changePort(output.source, event))
            }
        }
        update(updated)
        select(target)
    }

    fun prepareSave(modelSelection: Boolean = true): Flow? {
        if (flow.name.isBlank()) {
            focus = Focus("Flow name", "Enter a flow name.")
            return null
        }
        if (agents.none { node -> node.rules.any { it.event == "input" } }) {
            val target = if (agents.any { it.switchNode }) "an agent or Switch" else "an agent"
            focus = Focus("Graph", "Connect an input node to $target to start the flow.")
            return null
        }
        val nodes = agents.map { node ->
            fun invalid(field: String, message: String): Flow? {
                select(node.id)
                focus = Focus(field, message)
                return null
            }
            if (node.name.isBlank()) return invalid("Name", "Enter a node name.")
            if (node.gate) {
                if (node.rules.isEmpty()) return invalid("When to trigger", "Connect an agent’s Success or Failure output to ${node.label}.")
                if (node.crewmateCheck && node.instructions.isBlank()) return invalid("Review instructions", "Enter review instructions for ${node.label}.")
            } else if (node.switchNode) {
                if (node.conditions.size !in 1..4) return invalid("Conditions", "A Switch needs 1 to 4 conditions.")
                for ((index, condition) in node.conditions.withIndex()) {
                    if (condition.name.isBlank()) return invalid("Name:${condition.id}", "Name condition ${index + 1} for ${node.label}.")
                    if (condition.criterion.isBlank()) return invalid("Satisfied when:${condition.id}",
                        "Describe when ${condition.name.trim()} is satisfied.")
                }
            } else if (!node.input) {
                if (node.instructions.isBlank()) return invalid("Instructions", "Enter instructions for ${node.label}.")
                if (node.criterion.isBlank()) return invalid("What counts as success?", "Enter a success criterion for ${node.label}.")
                if (node.onSuccess.isBlank()) return invalid("Output on success", "Describe the output on success for ${node.label}.")
                if (node.onFailure.isBlank()) return invalid("Output on failure", "Describe the output on failure for ${node.label}.")
            }
            if (modelSelection && !node.input && !node.gate && node.selection == null && !node.canInheritModel(byId)) {
                return invalid("Model", "Select a model for ${node.label}.")
            }
            node.copy(name = node.name.trim(), conditions = node.conditions.map { it.copy(name = it.name.trim(), criterion = it.criterion.trim()) })
        }
        focus = null
        return flow.copy(name = flow.name.trim(), stages = listOf(nodes))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FlowEditor(initial: Flow, runs: List<FlowRun>, busy: Boolean, canSave: Boolean, error: String?, onSave: (Flow) -> Unit,
                        onCancel: () -> Unit, flowTriggers: Boolean, flowTimers: Boolean = false, modelController: MobileController? = null,
                        flowHumanValidation: Boolean = false, flowSwitch: Boolean = false, defaultMemoryMode: MemoryMode? = null,
                        flowCrewmateCheck: Boolean = false) {
    // Live updates to runs and notifications must not replace an in-progress edit.
    val draft = remember(initial.id) { FlowDraft(initial) }
    var settings by remember(initial.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (initial.id.isEmpty()) "New flow" else "Edit flow", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = onCancel, enabled = !busy) { Text("Cancel") }
            Button(onClick = {
                val flow = draft.prepareSave(modelSelection = modelController != null)
                if (flow != null) onSave(flow) else settings = draft.focus?.onCanvas == false
            }, enabled = canSave, shape = CompactShape, modifier = Modifier.heightIn(min = 48.dp)) { Text("Save flow") }
        }
        Failure(draft.focus?.takeIf { it.onCanvas }?.message.orEmpty().ifEmpty { error.orEmpty() })
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.weight(1f).verticalScrollCompat().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                draft.Input("Flow name", draft.flow.name, !busy, modifier = Modifier.weight(1f), change = draft::rename)
                AddNodeButton(!busy, draft.flow, flowHumanValidation, flowSwitch, flowCrewmateCheck) { kind -> draft.insert(kind); settings = true }
            }
            FlowGraphViewport(draft.flow.id) { vertical ->
                FlowGraph(draft.flow, runs, draft.agent.id, { draft.select(it); settings = true },
                    onConnect = { output, target -> draft.toggle(output, target, flowTriggers) }, enabled = !busy, vertical = vertical,
                    memoryButton = if (defaultMemoryMode == null) null else { agent ->
                        AgentMemory(agent, defaultMemoryMode, !busy, compact = true, update = draft::update)
                    })
            }
        }
    }
    if (settings) ModalBottomSheet(onDismissRequest = { settings = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Slate) {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Node settings", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (draft.agent.crewmateCheck) {
                    FlowAgentIcon(draft.agent)
                    Text(FlowNodeKind.CREWMATE_CHECK.title, style = MaterialTheme.typography.titleSmall)
                }
            }
            Failure(draft.focus?.message.orEmpty())
            Column(Modifier.weight(1f, fill = false).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                NodeSettings(draft, !busy, modelController, defaultMemoryMode)
                if (!draft.agent.switchNode && !draft.agent.crewmateCheck) {
                    if (initial.id.isNotEmpty() && !draft.agent.input) Muted("Saving updates notifications and rechecks pending results. New jobs use the saved settings.")
                    if (flowTriggers && !draft.agent.input && !draft.agent.humanValidation) TriggerSettings(draft, !busy, flowTimers)
                }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (draft.canRemove) DeleteButton("Remove node", !busy) { draft.remove(); settings = false }
                Spacer(Modifier.weight(1f))
                Button(onClick = { settings = false }, shape = CompactShape, modifier = Modifier.heightIn(min = 48.dp)) { Text("Done") }
            }
        }
    }
}

@Composable
private fun AddNodeButton(enabled: Boolean, flow: Flow, flowHumanValidation: Boolean, flowSwitch: Boolean,
                          flowCrewmateCheck: Boolean, insert: (FlowNodeKind) -> Unit) {
    var choosing by remember(enabled) { mutableStateOf(false) }
    Box {
        SecondaryButton("Add node", enabled, ChatIcon.Plus) { choosing = true }
        DropdownMenu(choosing, { choosing = false }, containerColor = Slate, shape = CompactShape) {
            for (kind in FlowNodeKind.entries) {
                if (!kind.availableFor(flow)) continue
                if (kind == FlowNodeKind.CREWMATE_CHECK && !flowCrewmateCheck) continue
                if (kind == FlowNodeKind.HUMAN_VALIDATION && !flowHumanValidation) continue
                if (kind == FlowNodeKind.SWITCH && !flowSwitch) continue
                DropdownMenuItem({ Text(kind.title) }, {
                    if (choosing) {
                        choosing = false
                        insert(kind)
                    }
                })
            }
            DropdownMenuItem({ Text("Cancel") }, { choosing = false })
        }
    }
}

@Composable
private fun FlowDraft.Input(label: String, value: String, enabled: Boolean, lines: Int = 1,
                            modifier: Modifier = Modifier, field: String = label, change: (String) -> Unit) {
    val request = focus?.takeIf { it.field == field }
    val target = remember { FocusRequester() }
    Field(label, value, change, lines = lines, enabled = enabled, modifier = modifier.focusRequester(target),
        isError = !request?.message.isNullOrEmpty())
    LaunchedEffect(request) { if (request != null) target.requestFocus() }
}

@Composable
internal fun Modifier.choiceBackground(active: Boolean) = semantics { selected = active }
    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (active) .08f else 0f))

@Composable
private fun NodeSettings(draft: FlowDraft, enabled: Boolean, modelController: MobileController?, defaultMemoryMode: MemoryMode?) {
    val agent = draft.agent
    var choosing by remember { mutableStateOf(false) }
    if (agent.humanValidation) {
        AgentCheck("Enable", agent.humanValidationEnabled, enabled) { draft.update(agent.copy(humanValidationEnabled = it)) }
        Muted("When disabled, this node succeeds immediately without human validation or notification.")
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!agent.switchNode && !agent.crewmateCheck) IconButton(onClick = { choosing = true }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "Choose icon and color" }) {
            FlowAgentIcon(agent)
        }
        draft.Input("Name", agent.name, enabled) { if (it.length <= 42) draft.update(agent.copy(name = it)) }
    }
    if (choosing && enabled) AgentIconPicker(agent, { choosing = false }) { draft.update(it); choosing = false }
    if (agent.input) return
    if (agent.switchNode) {
        if (modelController != null) FlowModelSettings(modelController, agent.selection, draft.canInheritModel, enabled, modelOnly = true) {
            draft.update(agent.copy(selection = it))
        }
        SwitchConditions(draft, enabled)
        return
    }
    if (agent.gate) {
        if (agent.humanValidation || agent.rules.isNotEmpty()) Muted("When to trigger")
        if (agent.humanValidation && agent.rules.isEmpty()) Muted("Connect an agent’s Success or Failure output to this node.")
        for (rule in agent.rules) {
            val source = draft.flow.stages.single().first { it.id == rule.agentId }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowAgentIcon(source)
                val label = source.outputLabel(FlowOutput(source.id, rule.event))
                Text(verdictSuffix("${source.label} / $label", label, flowVerdictColor(rule.event)), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (agent.crewmateCheck) {
            draft.Input("Review instructions", agent.instructions, enabled, 3) { draft.update(agent.copy(instructions = it)) }
            return
        }
        if (agent.humanValidationEnabled) Muted("Each matching result creates a separate job for you to approve or reject.")
        AgentCheck("Push notifications", agent.notifyArrival, enabled) { draft.update(agent.copy(notifyArrival = it)) }
        Muted("When a decision is needed, it appears in Inbox even if push is off.")
        return
    }
    Row(Modifier.selectableGroup(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Muted("Mode")
        for (mode in listOf("slop", "sane")) {
            Row(Modifier.clip(CompactShape).choiceBackground(agent.mode == mode)
                .selectable(agent.mode == mode, enabled = enabled, role = Role.RadioButton) { draft.update(agent.copy(mode = mode)) }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ModeGlyph(mode)
                Text(mode.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.titleSmall)
            }
        }
    }
    Muted(if (agent.mode == "slop") "This agent can make changes, subject to your permissions." else "This agent has read-only access.")
    if (modelController != null) FlowModelSettings(modelController, agent.selection, draft.canInheritModel, enabled) {
        draft.update(agent.copy(selection = it))
    }
    if (defaultMemoryMode != null) AgentMemory(agent, defaultMemoryMode, enabled, compact = false, update = draft::update)
    draft.Input("Instructions", agent.instructions, enabled, 3) { draft.update(agent.copy(instructions = it)) }
    draft.Input("What counts as success?", agent.criterion, enabled, 2) { draft.update(agent.copy(criterion = it)) }
    draft.Input("Output on success", agent.onSuccess, enabled, 2) { draft.update(agent.copy(onSuccess = it)) }
    draft.Input("Output on failure", agent.onFailure, enabled, 2) { draft.update(agent.copy(onFailure = it)) }
    Text("Push notifications", style = MaterialTheme.typography.titleMedium)
    FlowActions {
        AgentCheck("Running", agent.notifyRunning, enabled) { draft.update(agent.copy(notifyRunning = it)) }
        AgentCheck("Success", agent.notifySuccess, enabled, SaneModeColor) { draft.update(agent.copy(notifySuccess = it)) }
        AgentCheck("Failure", agent.notifyFailure, enabled, SlopModeColor) { draft.update(agent.copy(notifyFailure = it)) }
    }
    Text("Receive in Inbox", style = MaterialTheme.typography.titleMedium)
    FlowActions {
        AgentCheck("Running", agent.inboxRunning, enabled) { draft.update(agent.copy(inboxRunning = it)) }
        AgentCheck("Success", agent.inboxSuccess, enabled, SaneModeColor) { draft.update(agent.copy(inboxSuccess = it)) }
        AgentCheck("Failure", agent.inboxFailure, enabled, SlopModeColor) { draft.update(agent.copy(inboxFailure = it)) }
    }
    HorizontalDivider()
    AgentCheck("Show activity while running", agent.notify, enabled) { draft.update(agent.copy(notify = it)) }
}

@Composable
private fun AgentMemory(agent: FlowAgent, defaultMode: MemoryMode, enabled: Boolean, compact: Boolean, update: (FlowAgent) -> Unit) {
    val current = agent.memoryMode ?: defaultMode
    var choosing by remember(agent.id) { mutableStateOf(false) }
    if (compact) {
        IconButton(onClick = { choosing = true }, enabled = enabled, modifier = Modifier.size(48.dp)
            .semantics { contentDescription = "Memory for ${agent.label}: ${current.label}" }) {
            MemoryIcon(current, Depth)
        }
    } else SettingsGroup {
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button) { choosing = true }
            .heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MemoryIcon(current, Depth)
            Text("Memory", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(current.label, style = MaterialTheme.typography.titleSmall)
            Chevron(MaterialTheme.colorScheme.onSurfaceVariant, -90f)
        }
    }
    if (choosing) SettingsPanel("Memory", { choosing = false }) {
        Muted("New jobs for ${agent.label}")
        MemoryModeChoices(current, enabled, Depth) { mode ->
            // Even the displayed default is an explicit choice when tapped.
            update(agent.copy(memoryMode = mode))
            choosing = false
        }
    }
}

@Composable
private fun SwitchConditions(draft: FlowDraft, enabled: Boolean) {
    val agent = draft.agent
    val rows = agent.conditions
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Conditions", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        IconButton({ draft.removeCondition(rows.last().id) }, enabled = enabled && rows.size > 1,
            modifier = Modifier.semantics { contentDescription = "Decrease conditions" }) {
            Text("−", style = MaterialTheme.typography.titleLarge)
        }
        Text("${rows.size}/4", style = MaterialTheme.typography.labelLarge)
        IconButton(draft::addCondition, enabled = enabled && rows.size < 4,
            modifier = Modifier.semantics { contentDescription = "Increase conditions" }) {
            ChatIcon.Plus.Draw(LocalContentColor.current)
        }
    }
    for ((index, row) in rows.withIndex()) key(row.id) {
        fun edit(updated: SwitchCondition) = draft.update(agent.copy(conditions = rows.map { if (it.id == row.id) updated else it }))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            draft.Input("Name", row.name, enabled, modifier = Modifier.weight(1f), field = "Name:${row.id}") { edit(row.copy(name = it)) }
            if (rows.size > 1) DeleteButton("Remove condition ${index + 1}", enabled) { draft.removeCondition(row.id) }
        }
        draft.Input("Satisfied when", row.criterion, enabled, lines = 2, field = "Satisfied when:${row.id}") { edit(row.copy(criterion = it)) }
    }
}

@Composable
private fun TriggerSettings(draft: FlowDraft, enabled: Boolean, flowTimers: Boolean) {
    val agent = draft.agent
    val group = agent.trigger
    val rules = agent.verdictRules
    Muted("When to trigger")
    if (rules.isEmpty()) {
        val source = when {
            draft.flow.stages.single().any { it.switchNode || it.crewmateCheck } -> "a node"
            draft.flow.stages.single().any { it.humanValidation } -> "an agent or human validation"
            else -> "a Success or Failure"
        }
        Muted("Connect $source output to add a condition.")
    }
    if (group != null) {
        val sources = draft.flow.stages.single().associateBy { it.id }
        FlowTriggerTree(group, sources, rules, enabled, flowTimers) { draft.update(agent.copy(trigger = it)) }
    } else if (rules.isNotEmpty()) {
        for (rule in rules.filter { it.event == "condition" }) {
            val source = draft.flow.stages.single().first { it.id == rule.agentId }
            Muted("${source.label} / ${source.outputLabel(FlowOutput(source.id, rule.event, rule.conditionId))}")
        }
        val policy = if (agent.policy == "minimum") "minimum ${agent.minimum}" else agent.policy
        Muted(buildString {
            append("Existing policy: $policy. Replacing it starts with OR and keeps result counts. Each launch sends all pending results and resets the counters.")
            if (rules.any { it.required }) append(" Required sources will become optional.")
            if (rules.any { it.event == "contains" }) append(" Text filters will be removed and either verdict will count.")
        })
        TextButton(onClick = { draft.update(agent.replacePolicy()) }, enabled = enabled) { Text("Replace policy") }
    }
}

@Composable
private fun AgentCheck(label: String, checked: Boolean, enabled: Boolean, tint: Color = Color.Unspecified, change: (Boolean) -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Checkbox(checked, null, Modifier.size(20.dp), enabled = enabled)
        val color = if (enabled) tint else Color.Unspecified
        Text(label, Modifier.verdictContrast(color), style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

private val agentColors by lazy { mapOf("mist" to SosColors.onSurfaceVariant, "cyan" to Lagoon, "yellow" to Sand, "coral" to Coral, "algae" to Mint) }
private val agentPaths by lazy { mapOf(
    "bot" to "M4 8H20V20H4Z M12 8V4H9 M9 13V15 M15 13V15 M2 12V16 M22 12V16",
    "code-xml" to "M7 6L1 12L7 18 M17 6L23 12L17 18 M14 4L10 20",
    "scan-search" to "M3 8V3H8 M16 3H21V8 M21 16V21H16 M8 21H3V16 M15 11A4 4 0 1 1 7 11A4 4 0 1 1 15 11 M14 14L17 17",
    "flask-conical" to "M8 3H16 M10 3V9L3 21H21L14 9V3 M7 14H17",
    "git-pull-request" to "M5 8A2 2 0 1 1 5 4A2 2 0 1 1 5 8V16 M5 16A2 2 0 1 1 5 20A2 2 0 1 1 5 16 M19 16A2 2 0 1 1 19 20A2 2 0 1 1 19 16V10Q19 6 15 6H11L14 3 M11 6L14 9",
    "shield-check" to "M12 2L21 6V12Q21 18 12 22Q3 18 3 12V6Z M8 12L11 15L16 9",
    "bug" to "M6 11Q6 6 12 6Q18 6 18 11V16A6 6 0 0 1 6 16Z M8 3L10 6 M16 3L14 6 M3 7L6 10 M21 7L18 10 M2 14H6 M18 14H22 M6 18L3 21 M18 18L21 21 M12 13V22",
    "list-checks" to "M3 7L5 9L9 4 M12 7H21 M3 17L5 19L9 14 M12 17H21",
    "notebook-pen" to "M19 3H5V21H19V17 M3 7H7 M3 12H7 M3 17H7 M11 16L12 12L19 5L22 8L15 15Z",
    "book-open" to "M12 6Q8 3 2 4V19Q8 18 12 21Q16 18 22 19V4Q16 3 12 6V21",
    "lightbulb" to "M9 17Q9 15 7 13A7 7 0 1 1 17 13Q15 15 15 17Z M10 21H14",
    "git-merge" to "M6 7A2 2 0 1 1 6 3A2 2 0 1 1 6 7V17 M6 17A2 2 0 1 1 6 21A2 2 0 1 1 6 17 M6 7Q6 17 16 17 M16 17A2 2 0 1 1 20 17A2 2 0 1 1 16 17",
    "message-square" to "M3 4H21V18H8L3 22Z",
    "pen-tool" to "M3 3L17 7L19 15L15 19L7 17Z M3 3L10 10 M14 12A2 2 0 1 1 10 12A2 2 0 1 1 14 12 M15 19L18 22L22 18L19 15",
    "file-text" to "M5 3H14L19 8V21H5ZM14 3V8H19 M9 12H15 M9 16H15",
    "layers" to "M2 7L12 2L22 7L12 12Z M2 12L12 17L22 12 M2 17L12 22L22 17",
    "scroll-text" to "M5 3H16Q19 3 19 6V17 M8 21H19Q22 21 22 17H11Q11 21 8 21Q5 21 5 17V3Q2 3 2 8H5 M9 8H15 M9 12H13",
    "search" to "M18 10A8 8 0 1 1 2 10A8 8 0 1 1 18 10 M16 16L22 22",
    "user-round" to "M17 7A5 5 0 1 1 7 7A5 5 0 1 1 17 7 M3 21A9 9 0 0 1 21 21",
    "user-round-check" to "M14 7A5 5 0 1 1 4 7A5 5 0 1 1 14 7 M1 21A8 8 0 0 1 17 21 M16 9L18 11L23 6",
    "sparkles" to "M10 3L13 10L20 13L13 16L10 23L7 16L1 13L7 10Z M19 2V8 M16 5H22",
).mapValues { PathParser().parsePathString(it.value).toPath() } }

@Composable
internal fun FlowAgentIcon(agent: FlowAgent) {
    val color = agentColors[agent.color] ?: SosColors.onSurfaceVariant
    when (agent.icon) {
        "compass" -> ChatIcon.Compass.Draw(color)
        "diamond" -> Canvas(Modifier.size(18.dp)) {
            drawPath(diamondPath(size), color, style = Stroke(1.5.dp.toPx(), join = StrokeJoin.Round))
        }
        "brain" -> BrainIcon(color)
        "git-branch" -> ChatIcon.Branch.Draw(color)
        "files" -> ChatIcon.Copy.Draw(color)
        "terminal" -> ChatIcon.Terminal.Draw(color)
        else -> Canvas(Modifier.size(18.dp)) {
            scale(size.width / 24f, pivot = Offset.Zero) {
                drawPath(agentPaths[agent.icon] ?: agentPaths.getValue("bot"), color,
                    style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentIconPicker(agent: FlowAgent, close: () -> Unit, apply: (FlowAgent) -> Unit) {
    var preview by remember { mutableStateOf(agent) }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Slate) {
        Column(Modifier.verticalScrollCompat().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Section("Node icon")
            FlowActions {
                for (icon in agentPaths.keys + listOf("brain", "git-branch", "files", "terminal")) {
                    IconButton(onClick = { preview = preview.copy(icon = icon) }, modifier = Modifier.clip(CompactShape)
                        .choiceBackground(preview.icon == icon).semantics { contentDescription = icon }) { FlowAgentIcon(preview.copy(icon = icon)) }
                }
            }
            FlowActions {
                for ((name, color) in agentColors) {
                    IconButton(onClick = { preview = preview.copy(color = name) }, modifier = Modifier.clip(CompactShape)
                        .choiceBackground(preview.color == name).semantics { contentDescription = name }) {
                        Box(Modifier.size(18.dp).background(color, CircleShape))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("Cancel") }
                Button(onClick = { apply(preview) }) { Text("Apply") }
            }
        }
    }
}
