package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.uuid.Uuid

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newAgent() = FlowAgent(id = Uuid.random().toString())

private fun newRule(source: FlowAgent) = FlowRule(agentId = source.id)
private val FlowAgent.label get() = name.trim().ifEmpty { "Unnamed" }

// A rule follows its source ID, not its position in a row of parallel agents.
private fun Flow.syncRules() = copy(stages = stages.mapIndexed { i, stage ->
    val previous = stages.getOrNull(i - 1).orEmpty()
    stage.map { agent ->
        val existing = agent.rules.associateBy { it.agentId }
        agent.copy(
            rules = previous.map { existing[it.id] ?: newRule(it) },
            scope = if (previous.isEmpty()) "task" else agent.scope,
            policy = if (previous.size < 2 || (previous.size == 2 && agent.policy == "minimum")) "all" else agent.policy,
            minimum = agent.minimum.coerceAtMost(previous.size.coerceAtLeast(1)),
        )
    }
})

internal class FlowDraft(initial: Flow) {
    var flow by mutableStateOf(initial.copy(stages = initial.stages.ifEmpty { listOf(listOf(newAgent())) }).syncRules())
        private set
    var stage by mutableIntStateOf(0)
        private set
    private var position by mutableIntStateOf(0)
    val agent get() = flow.stages[stage][position]
    val sources get() = flow.stages.getOrNull(stage - 1).orEmpty()
    var expanded by mutableStateOf(false)
    class Focus(val field: String, val message: String = "")
    var focus by mutableStateOf<Focus?>(null)
        private set

    fun select(index: Int, agentIndex: Int) {
        stage = index
        position = agentIndex
        expanded = false
        focus = null
    }

    fun rename(name: String) {
        flow = flow.copy(name = name)
        focus = null
    }

    fun update(node: FlowAgent) {
        val stages = flow.stages.toMutableList()
        stages[stage] = stages[stage].toMutableList().apply { set(position, node) }
        flow = flow.copy(stages = stages)
        focus = null
    }

    fun insert(at: Int? = null) {
        val stages = flow.stages.toMutableList()
        val node = newAgent()
        if (at == null) stages[stage] = stages[stage] + node else stages.add(at, listOf(node))
        flow = flow.copy(stages = stages).syncRules()
        val index = at ?: stage
        select(index, stages[index].lastIndex)
        focus = Focus("Name")
    }

    val canRemove get() = flow.stages.size > 1 || flow.stages[stage].size > 1

    fun remove() {
        if (!canRemove) return
        val stages = flow.stages.toMutableList()
        val remaining = stages[stage] - agent
        if (remaining.isEmpty()) stages.removeAt(stage) else stages[stage] = remaining
        flow = flow.copy(stages = stages).syncRules()
        select(stage.coerceAtMost(stages.lastIndex), 0)
    }

    fun resetRules() = update(agent.copy(rules = sources.map(::newRule), policy = "all", minimum = 1, scope = "task"))

    fun prepareSave(): Flow? {
        if (flow.name.isBlank()) {
            focus = Focus("Flow name", "Enter a flow name.")
            return null
        }
        val stages = flow.stages.mapIndexed { i, row -> row.mapIndexed { j, node ->
            fun invalid(field: String, message: String, rules: Boolean = false): Flow? {
                select(i, j)
                expanded = rules
                focus = Focus(field, message)
                return null
            }
            if (node.name.isBlank()) return invalid("Name", "Enter an agent name.")
            if (node.instructions.isBlank()) return invalid("Instructions", "Enter instructions for ${node.label}.")
            if (node.criterion.isBlank()) return invalid("What counts as success?", "Enter a success criterion for ${node.label}.")
            if (node.onSuccess.isBlank()) return invalid("Output on success", "Describe the output on success for ${node.label}.")
            if (node.onFailure.isBlank()) return invalid("Output on failure", "Describe the output on failure for ${node.label}.")
            val minimum = if (node.policy == "minimum") node.minimum else 1
            val rules = node.rules.mapIndexed { k, rule ->
                val source = flow.stages[i - 1][k]
                if (rule.count < 1) return invalid("count-$k", "Enter a positive whole number.", true)
                if (node.scope == "task" && source.scope == "task" && rule.count > 1)
                    return invalid("count-$k", "Choose Across tasks to collect more than one result from ${source.label}.", true)
                if (rule.event == "contains" && rule.match.isBlank())
                    return invalid("match-$k", "Enter the text to find in ${source.label} output.", true)
                rule.copy(match = if (rule.event == "contains") rule.match else "", required = node.policy == "minimum" && rule.required)
            }
            if (minimum !in 1..rules.size.coerceAtLeast(1))
                return invalid("Minimum rules", "Enter a whole number from 1 to ${rules.size}.", true)
            node.copy(name = node.name.trim(), minimum = minimum, rules = rules)
        } }
        focus = null
        return flow.copy(name = flow.name.trim(), stages = stages)
    }
}

@Composable
internal fun FlowEditor(initial: Flow, busy: Boolean, canSave: Boolean, error: String?, onSave: (Flow) -> Unit, onCancel: () -> Unit) {
    // Live updates to runs and notifications must not replace an in-progress edit.
    val draft = remember(initial.id) { FlowDraft(initial) }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (initial.id.isEmpty()) "New flow" else "Edit flow", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = onCancel, enabled = !busy) { Text("Cancel") }
            Button(onClick = { draft.prepareSave()?.let(onSave) }, enabled = canSave) { Text("Save flow") }
        }
        Failure(draft.focus?.message.orEmpty().ifEmpty { error.orEmpty() })
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.weight(1f).verticalScrollCompat().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            draft.Input("Flow name", draft.flow.name, !busy, change = draft::rename)
            FlowStages(draft, !busy)
            key(draft.agent.id) { AgentSettings(draft, !busy) }
            if (initial.id.isNotEmpty()) Muted("Notifications apply immediately after saving. Other changes apply to new tasks only.")
        }
    }
}

@Composable
private fun FlowDraft.Input(label: String, value: String, enabled: Boolean, lines: Int = 1, field: String = label,
                            modifier: Modifier = Modifier, numeric: Boolean = false, change: (String) -> Unit) {
    val request = focus?.takeIf { it.field == field }
    val target = remember { FocusRequester() }
    Field(label, value, change, lines = lines, enabled = enabled, modifier = modifier.focusRequester(target),
        isError = !request?.message.isNullOrEmpty(),
        keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default)
    LaunchedEffect(request) { if (request != null) target.requestFocus() }
}

@Composable
private fun FlowStages(draft: FlowDraft, enabled: Boolean) {
    Panel {
        draft.flow.stages.forEachIndexed { index, stage ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Muted("Stage ${index + 1}")
                Column(Modifier.weight(1f)) {
                    FlowActions {
                        stage.forEachIndexed { position, agent ->
                            Row(Modifier.clip(CompactShape).choiceBackground(agent.id == draft.agent.id)
                                .selectable(agent.id == draft.agent.id, enabled = enabled, role = Role.Button) { draft.select(index, position) }
                                .heightIn(min = 48.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FlowAgentIcon(agent)
                                Text(agent.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                IconButton(onClick = { draft.insert(index + 1) }, enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = "Add agent at position ${index + 2}" }) {
                    ChatIcon.Plus.Draw(LocalContentColor.current)
                }
            }
        }
    }
}

@Composable
private fun Modifier.choiceBackground(active: Boolean) = semantics { selected = active }
    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (active) .08f else 0f))

@Composable
private fun AgentSettings(draft: FlowDraft, enabled: Boolean) {
    val agent = draft.agent
    var choosing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Agent", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = { draft.insert() }, enabled = enabled) { Text("Add parallel agent") }
        if (draft.canRemove) IconButton(onClick = draft::remove, enabled = enabled, modifier = Modifier.size(48.dp)
            .clip(CompactShape).background(SlopModeColor.copy(alpha = .14f)).semantics { contentDescription = "Remove agent" },
            colors = IconButtonDefaults.iconButtonColors(contentColor = SlopModeColor)) { TrashIcon() }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { choosing = true }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "Choose icon and color" }) {
            FlowAgentIcon(agent)
        }
        draft.Input("Name", agent.name, enabled) { if (it.length <= 42) draft.update(agent.copy(name = it)) }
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
    draft.Input("Instructions", agent.instructions, enabled, 3) { draft.update(agent.copy(instructions = it)) }
    draft.Input("What counts as success?", agent.criterion, enabled, 2) { draft.update(agent.copy(criterion = it)) }
    draft.Input("Output on success", agent.onSuccess, enabled, 2) { draft.update(agent.copy(onSuccess = it)) }
    draft.Input("Output on failure", agent.onFailure, enabled, 2) { draft.update(agent.copy(onFailure = it)) }
    Muted("Notify me")
    FlowActions {
        AgentCheck("Running", agent.notify, enabled) { draft.update(agent.copy(notify = it)) }
        AgentCheck("Success", agent.notifySuccess, enabled) { draft.update(agent.copy(notifySuccess = it)) }
        AgentCheck("Failure", agent.notifyFailure, enabled) { draft.update(agent.copy(notifyFailure = it)) }
    }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, role = Role.Button) { draft.expanded = !draft.expanded },
        verticalAlignment = Alignment.CenterVertically) {
        Text("Start rules", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Chevron(MaterialTheme.colorScheme.onSurfaceVariant, if (draft.expanded) 180f else 0f)
    }
    if (draft.expanded && draft.sources.isNotEmpty()) StartRules(draft, enabled)
    Muted(draft.ruleSummary())
    if (draft.expanded && draft.sources.isNotEmpty()) Muted("This agent takes the oldest matching results first and uses each one only once.")
    if (choosing && enabled) AgentIconPicker(agent, { choosing = false }) { draft.update(it); choosing = false }
}

@Composable
private fun AgentCheck(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Checkbox(checked, null, Modifier.size(20.dp), enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

private val outcomes = mapOf("success" to "Success", "failure" to "Failure", "finished" to "Success or failure", "contains" to "Output contains…")
private val scopes = mapOf("task" to "The same task", "flow" to "Across tasks")

@Composable
private fun RuleChoice(label: String, value: String, options: Map<String, String>, enabled: Boolean, change: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Button(onClick = { expanded = true }, enabled = enabled, shape = CompactShape,
            colors = ButtonDefaults.buttonColors(containerColor = WorkspaceBottom, contentColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = label },
            contentPadding = PaddingValues(horizontal = 12.dp)) {
            Text(options[value] ?: value, Modifier.weight(1f))
            Chevron(MaterialTheme.colorScheme.onSurfaceVariant, if (expanded) 180f else 0f)
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
            options.forEach { (key, text) ->
                DropdownMenuItem(text = { Text(text) }, modifier = Modifier.choiceBackground(key == value), enabled = enabled,
                    onClick = { expanded = false; change(key) })
            }
        }
    }
}

@Composable
private fun StartRules(draft: FlowDraft, enabled: Boolean) {
    val node = draft.agent
    val sources = draft.sources
    fun updateRule(i: Int, rule: FlowRule) = draft.update(node.copy(rules = node.rules.toMutableList().apply { set(i, rule) }))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("When to start ${node.label}", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = draft::resetRules, enabled = enabled) { Text("Reset rules") }
    }
    node.rules.forEachIndexed { i, rule ->
        val source = sources[i]
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowAgentIcon(source)
                Text(source.label, style = MaterialTheme.typography.titleSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    RuleChoice("Outcome from ${source.label}", rule.event, outcomes, enabled) { updateRule(i, rule.copy(event = it)) }
                }
                draft.Input("Count", rule.count.displayCount(), enabled, field = "count-$i", numeric = true, modifier = Modifier.width(92.dp)) {
                    updateRule(i, rule.copy(count = it.toIntOrNull() ?: 0))
                }
            }
            if (rule.event == "contains") draft.Input("Text to find in ${source.label} output", rule.match, enabled, field = "match-$i") {
                updateRule(i, rule.copy(match = it))
            }
        }
    }
    if (sources.size > 1) {
        Muted("Rules needed to start")
        val policies = if (sources.size == 2) mapOf("any" to "Either rule", "all" to "Both rules")
            else mapOf("any" to "Any rule", "all" to "All rules", "minimum" to "Choose how many")
        RuleChoice("Rules needed to start", node.policy, policies, enabled) { draft.update(node.copy(policy = it)) }
    }
    if (node.policy == "minimum") {
        draft.Input("Minimum rules", node.minimum.displayCount(), enabled, numeric = true) { draft.update(node.copy(minimum = it.toIntOrNull() ?: 0)) }
        Muted("Always require")
        FlowActions {
            node.rules.forEachIndexed { i, rule ->
                AgentCheck(sources[i].label, rule.required, enabled) { updateRule(i, rule.copy(required = it)) }
            }
        }
    }
    Muted("Count results from")
    RuleChoice("Count results from", node.scope, scopes, enabled) { draft.update(node.copy(scope = it)) }
    if (node.scope == "task" && node.rules.any { it.count > 1 }) Muted("Choose Across tasks to combine results from different tasks.")
}

private fun Int.displayCount() = if (this == 0) "" else toString()

private fun FlowDraft.ruleSummary(): String {
    if (sources.isEmpty()) return if (expanded) "Each new task starts this agent." else "Starts when a task arrives"
    val names = sources.map { it.label }
    val conditions = if (agent.policy == "minimum") {
        val required = names.filterIndexed { i, _ -> agent.rules[i].required }
        "at least ${agent.minimum.displayCount().ifEmpty { "…" }} of ${names.size} rules" +
            if (required.isEmpty()) "" else ", including ${required.joinToString(" and ")}"
    } else agent.rules.mapIndexed { i, rule ->
        val singular = rule.count == 1
        val noun = when (rule.event) {
            "success" -> if (singular) "success" else "successes"
            "failure" -> if (singular) "failure" else "failures"
            "finished" -> if (singular) "completed run" else "completed runs"
            else -> if (singular) "result" else "results"
        }
        "${rule.count.displayCount().ifEmpty { "…" }} $noun from ${names[i]}" +
            if (rule.event == "contains") " containing “${rule.match}”" else ""
    }.joinToString(if (agent.policy == "any") " or " else " and ")
    return "Wait for $conditions " + if (agent.scope == "task") "for the same task." else "across tasks."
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
    "sparkles" to "M10 3L13 10L20 13L13 16L10 23L7 16L1 13L7 10Z M19 2V8 M16 5H22",
).mapValues { PathParser().parsePathString(it.value).toPath() } }

@Composable
internal fun FlowAgentIcon(agent: FlowAgent) {
    val color = agentColors[agent.color] ?: SosColors.onSurfaceVariant
    when (agent.icon) {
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
            Section("Agent icon")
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
