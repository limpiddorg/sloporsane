package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class FlowResult(val status: String, val output: String)

internal data class FlowRunDiscussion(
    val source: FlowRun,
    val attached: Boolean,
    val request: String?,
    val inputs: List<FlowRun>,
    val workInputs: List<FlowRun>,
    val previousContext: List<FlowContextOutput>,
    val outputs: List<FlowRun>,
    val results: Map<String, FlowResult>,
) {
    val evaluations = if (attached && source.switchNode) source.switchHistory + source.switchEvaluation else emptyList()

    fun workInputLabel(input: FlowRun): String {
        val work = if (source.humanValidation) inputs.singleOrNull() else source
        return input.label + work?.conditionSuffix(input.id).orEmpty()
    }

    fun triggerLabel(link: FlowRun): String {
        val suffix = if (link.id in source.parents) source.conditionSuffix(link.id) else link.conditionSuffix(source.id)
        return link.label + suffix + if (link.switchNode || link.crewmateCheck) " · ${link.statusLabel}" else ""
    }
}

private fun FlowRun.conditionSuffix(parentId: String): String {
    val names = conditionSources.filter { it.runId == parentId }.joinToString { it.name }
    return if (names.isEmpty()) "" else " / $names"
}

internal fun FlowRunDiscussion.visibleRows(rows: List<TimelineRow>, latest: Boolean = true): List<TimelineRow> {
    // A decision belongs to the job, not the chat journal or its forks.
    if (attached && latest && source.humanValidation && !source.awaitingDecision &&
        (source.status == "success" || source.status == "failure") && source.decisionText.isNotBlank()) {
        return rows + MessageRow("decision:${source.id}", source.decisionText, obj("role" to "user"))
    }
    if (!source.switchNode) return rows
    // The full validated timeline comes from flow.state, not the paged provider journal.
    if (attached) {
        val work = rows.firstOrNull { it.key == source.anchor && it is MessageRow && it.record.startsTurn }
        return listOfNotNull(work ?: request?.let { MessageRow(source.anchor, it, obj("role" to "user")) })
    }
    // In a fork, subsequent turns remain ordinary conversation.
    var evaluating = false
    return rows.filter { row ->
        val user = row is MessageRow && row.record.str("role") == "user"
        if (user) evaluating = row.key == source.anchor
        user || !evaluating
    }
}

internal fun MobileState.runDiscussion(rows: List<TimelineRow>): FlowRunDiscussion? {
    val runs = flowState.runs
    if (runs.isEmpty() || sessionId.isBlank()) return null
    val attached = flowRun
    // Forks retain the work message, not the right to navigate or control a run.
    val messages = rows.filterIsInstance<MessageRow>()
    val source = attached ?: run {
        val anchors = messages.filter { it.record.str("role") == "user" }.map { it.key }.toSet()
        runs.find { it.anchor.isNotBlank() && it.anchor in anchors } ?: return null
    }
    val byId = runs.associateBy { it.id }
    val request = flowState.tasks.find { it.id == source.taskId }?.request
    val inputs = source.parents.mapNotNull(byId::get)
    // The daemon supplies completion order and frozen contributions for removed or legacy jobs.
    val previous = source.previousContext.takeUnless { source.humanValidation }?.mapNotNull { id ->
        flowState.contextOutputs[id] ?: byId[id]?.let {
            FlowContextOutput(it.agentName, it.output, it.status, it.humanValidation, it.switchNode)
        }
    }
    val workInputs = when {
        source.validationContext != null || previous != null -> emptyList()
        source.legacyValidation -> inputs.singleOrNull()?.parents.orEmpty().mapNotNull(byId::get)
        else -> inputs
    }
    return FlowRunDiscussion(source, attached != null, request, inputs, workInputs, previous.orEmpty(),
        if (attached != null) runs.filter { source.id in it.parents } else emptyList(),
        if (source.switchNode || source.validationContext != null) emptyMap() else source.results(messages, attached != null))
}

private fun FlowRun.results(messages: List<MessageRow>, attached: Boolean) = buildMap {
    // A fork keeps the original work turn, but later turns are ordinary chat.
    var inRun = attached
    var reply: MessageRow? = null
    for (row in messages) {
        if (row.record.str("role") == "user") {
            inRun = attached || row.key == anchor
            if (inRun) reply = null
        }
        if (!inRun || row.record.str("role") != "assistant" || row.checkpoint || row.record.flag("recap")) continue
        reply = row
        // A resumed run can have several verdicts, each with its own status and Markdown.
        when (row.record.obj("metadata")["flow_success"]) {
            JsonPrimitive(true) -> put(row.key, FlowResult("success", row.text))
            JsonPrimitive(false) -> put(row.key, FlowResult("failure", row.text))
            else -> Unit
        }
    }
    // Older daemons only exposed the latest verdict through terminal run state.
    if (!humanValidation && reply != null && "flow_success" !in reply.record.obj("metadata") && matchesResult(reply.text)) {
        put(reply.key, FlowResult(status, output))
    }
}

private fun FlowRun.matchesResult(text: String): Boolean {
    if (status != "success" && status != "failure") return false
    val result = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return false
    return result["success"] == JsonPrimitive(status == "success") && result["output"] == JsonPrimitive(output)
}

private val FlowRun.shortLabel get() = if (runNumber == null && taskId.isEmpty()) agentName
    else "$agentName #${runNumber ?: taskId}"

@Composable
internal fun FlowRunHeader(discussion: FlowRunDiscussion, enabled: Boolean, onFlow: (String) -> Unit,
                           onInboxBack: (() -> Unit)?, onOpen: (FlowRun) -> Unit, onFork: () -> Unit) {
    val run = discussion.source
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onInboxBack ?: { onFlow(run.flowId) }, modifier = Modifier.semantics {
            contentDescription = if (onInboxBack != null) "Back to Inbox" else "Back to flow"
        }) {
            ChatIcon.Back.Draw(LocalContentColor.current, Modifier.size(22.dp))
        }
        JobSignal(run)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            val version = if (run.legacyValidation) "" else run.numberLabel.substringAfter(" · ", "")
            Text(if (run.legacyValidation) "Chat from ${run.sourceName}" else run.shortLabel,
                style = MaterialTheme.typography.titleMedium, maxLines = if (version.isEmpty()) 2 else 1, overflow = TextOverflow.Ellipsis)
            if (version.isNotEmpty()) Text(version, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box {
            var expanded by remember(run.id) { mutableStateOf(false) }
            val hasTriggers = discussion.inputs.isNotEmpty() || discussion.outputs.isNotEmpty()
            if (run.humanValidation) IconButton(onClick = { expanded = true }, enabled = enabled && hasTriggers,
                modifier = Modifier.semantics { contentDescription = "Triggers" }) {
                ChatIcon.Triggers.Draw(LocalContentColor.current)
            } else TextButton(onClick = { expanded = true }, enabled = enabled && hasTriggers) {
                Text("Triggers")
                Chevron(LocalContentColor.current)
            }
            DropdownMenu(expanded, { expanded = false }, containerColor = Slate, shape = CompactShape) {
                for ((label, links) in listOf("Triggered by" to discussion.inputs, "Triggered" to discussion.outputs)) {
                    if (links.isEmpty()) continue
                    if (label == "Triggered" && discussion.inputs.isNotEmpty()) HorizontalDivider(
                        Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.outline.copy(alpha = .25f))
                    Muted(label, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    for (link in links) DropdownMenuItem(
                        leadingIcon = { JobSignal(link) },
                        text = {
                            val tint = if (link.switchNode && enabled && link.sessionId.isNotBlank()) link.verdictColor else null
                            Text(verdictSuffix(discussion.triggerLabel(link), link.statusLabel, tint), style = MaterialTheme.typography.titleMedium)
                        },
                        trailingIcon = { if (link.conversationId.isNotBlank()) ChatIcon.Right.Draw(MaterialTheme.colorScheme.onSurfaceVariant) },
                        enabled = enabled && link.conversationId.isNotBlank(),
                        onClick = { expanded = false; onOpen(link) },
                    )
                }
            }
        }
        IconButton(onClick = onFork, enabled = enabled && run.anchor.isNotBlank(),
            modifier = Modifier.semantics { contentDescription = "Fork to chat" }) {
            ChatIcon.Fork.Draw(LocalContentColor.current, Modifier.size(22.dp))
        }
    }
}

@Composable
internal fun ValidationSummary(discussion: FlowRunDiscussion) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(discussion.source.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(discussion.request ?: "Task #${discussion.source.taskId}", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

internal fun MobileState.canPreviewOutput(entry: FlowContextOutput): Boolean {
    val target = workspaceTarget ?: return false
    // Omitted sourceWorkspace denotes the flow's launch directory, not necessarily this validation's checkout.
    val source = entry.sourceWorkspace ?: flowWorkspace
    val current = target.workspace.ifEmpty { target.sessionWorkspace }
    return source.isNotBlank() && source == current && (target.sessionWorkspace.isEmpty() || target.sessionWorkspace == current)
}

@Composable
private fun ContextResult(entry: FlowContextOutput, markdown: MarkdownCache?, files: ConversationFiles?) {
    FlowVerdict(entry.statusLabel, entry.agentName, flowVerdictColor(entry.status, entry.switchNode), highlightName = false)
    val links = if (files == null || markdown == null) null else key(files, entry) {
        val open = fileViewer()
        remember(markdown, open) {
            WorkspaceLinks { link -> files.outputSelection(entry.output, link, markdown)?.let(open) }
        }
    }
    CompositionLocalProvider(LocalConversationFiles provides files) {
        Markdown(entry.output, markdown, links)
    }
}

@Composable
internal fun PreviousContext(
    previous: List<FlowContextOutput>, markdown: MarkdownCache?, task: String? = null,
    filesFor: (FlowContextOutput) -> ConversationFiles? = { null },
) {
    Folding("Previous context", color = MaterialTheme.colorScheme.onSurfaceVariant) {
        Column(Modifier.padding(start = 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (task != null) {
                Text("Original task", style = MaterialTheme.typography.titleMedium)
                SelectionContainer { Text(task, style = MaterialTheme.typography.bodyLarge) }
            }
            for (entry in previous) {
                ContextResult(entry, markdown, filesFor(entry))
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .25f))
            }
        }
    }
}

@Composable
internal fun ValidationHistory(context: ValidationContext, markdown: MarkdownCache, filesFor: (FlowContextOutput) -> ConversationFiles?) {
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PreviousContext(context.previous, markdown, context.task, filesFor)
        Text("Model Output", style = MaterialTheme.typography.titleMedium)
        ContextResult(context.latest, markdown, filesFor(context.latest))
    }
}

// Use the daemon's event, not the displayed label (a Switch condition can have any name).
internal fun flowVerdictColor(status: String, switchNode: Boolean = false) = when (status) {
    "success" -> if (switchNode) null else SaneModeColor
    "failure", "error" -> SlopModeColor
    else -> null
}

internal val FlowRun.verdictColor get() = if (taskPaused) Sand else flowVerdictColor(status, switchNode)

internal fun flowStatusColor(status: String, switchNode: Boolean = false) = when (status) {
    "running" -> Lagoon
    "waiting" -> Coral
    else -> flowVerdictColor(status, switchNode) ?: SosColors.onSurfaceVariant
}

@Composable
internal fun FlowStatus(run: FlowRun) {
    val status = if (run.awaitingDecision) "waiting" else run.status
    if (run.taskPaused) Text(run.statusLabel, style = MaterialTheme.typography.labelLarge, color = Sand)
    else FlowStatus(status, run.statusLabel, run.switchNode)
}

@Composable
internal fun FlowStatus(status: String, label: String, switchNode: Boolean = false) {
    val color = flowStatusColor(status, switchNode)
    Text(label.replaceFirstChar { it.uppercase() }, Modifier.verdictContrast(color),
        style = MaterialTheme.typography.labelLarge, color = color)
}

@Composable
internal fun ValidationButtons(enabled: Boolean, withText: Boolean = false, dive: Boolean = false, decide: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val button = Modifier.weight(1f).heightIn(min = 48.dp)
        val padding = PaddingValues(8.dp)
        Button(onClick = { decide(false) }, enabled = enabled, shape = CompactShape, modifier = button, contentPadding = padding,
            colors = decisionButtonColors(approved = false)) {
            ChatIcon.Close.Draw(LocalContentColor.current)
            Spacer(Modifier.width(8.dp))
            Text(when {
                dive -> if (withText) "Send and Refuse" else "Refuse"
                else -> if (withText) "Send and refuse" else "Reject"
            })
        }
        Button(onClick = { decide(true) }, enabled = enabled, shape = CompactShape, modifier = button, contentPadding = padding,
            colors = decisionButtonColors(approved = true)) {
            ChatIcon.Check.Draw(LocalContentColor.current)
            Spacer(Modifier.width(8.dp))
            Text(if (withText) "Send and Accept" else if (dive) "Accept" else "Approve")
        }
    }
}

@Composable
internal fun ValidationPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp), shape = CompactShape, color = Slate) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

@Composable
internal fun ValidationActions(run: FlowRun, enabled: Boolean, withText: Boolean, decide: (Boolean) -> Unit,
                               back: () -> Unit, onInboxBack: (() -> Unit)?) {
    if (!run.waitingForDecision && run.status != "success" && run.status != "failure") return
    ValidationPanel {
        if (run.waitingForDecision) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JobSignal(run)
                Text("Awaiting your decision", style = MaterialTheme.typography.titleMedium)
            }
            ValidationButtons(enabled, withText, decide = decide)
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            val color = flowStatusColor(run.status)
            Text(run.statusLabel, Modifier.weight(1f).wrapContentWidth(Alignment.Start).verdictContrast(color),
                style = MaterialTheme.typography.titleMedium, color = color)
            TextButton(onClick = onInboxBack ?: back) { Text(if (onInboxBack != null) "Back to Inbox" else "Back to jobs") }
        }
    }
}

@Composable
internal fun FlowWorkMessage(discussion: FlowRunDiscussion, request: String) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(remember(request) { userText(request) }, style = MaterialTheme.typography.bodyLarge)
            for (input in discussion.workInputs) Column {
                FlowVerdict(input.statusLabel, discussion.workInputLabel(input), input.verdictColor)
                FlowJobOutput(input)
            }
            val run = discussion.source
            if (run.switchNode && !discussion.attached) {
                // Fork to chat copies only the original work turn.
                SwitchResultBody(run.agentName, run.switchHistory.firstOrNull() ?: run.switchEvaluation)
            }
        }
    }
}

@Composable
internal fun FlowJobOutput(run: FlowRun) {
    if (run.switchNode) SwitchOutput(run.switchEvaluation)
    else Text(run.output, style = MaterialTheme.typography.bodyLarge)
}

@Composable
internal fun SwitchTurn(name: String, evaluation: SwitchEvaluation) {
    SelectionContainer {
        Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (evaluation.message.isNotBlank()) Text(evaluation.message, Modifier.fillMaxWidth().background(Slate, CompactShape).padding(12.dp),
                style = MaterialTheme.typography.bodyLarge)
            Column { SwitchResultBody(name, evaluation) }
        }
    }
}

@Composable
private fun SwitchResultBody(name: String, evaluation: SwitchEvaluation) {
    FlowVerdict(evaluation.statusLabel, name, flowVerdictColor(evaluation.status, switchNode = true))
    SwitchOutput(evaluation)
}

@Composable
private fun SwitchOutput(evaluation: SwitchEvaluation) {
    when (evaluation.status) {
        "cancelled" -> Text(evaluation.output, style = MaterialTheme.typography.bodyLarge)
        "error" -> Failure(evaluation.output)
        "success" -> for (result in evaluation.results) Column(Modifier.padding(vertical = 4.dp)) {
            Text("${result.name} · ${if (result.satisfied) "Satisfied" else "Not satisfied"}", style = MaterialTheme.typography.titleSmall)
            Text(result.reason, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
internal fun FlowVerdict(status: String, name: String, verdict: Color? = flowVerdictColor(status),
                         highlightName: Boolean = true) {
    val color = verdict ?: LocalContentColor.current
    val title = if (highlightName) color else LocalContentColor.current
    Row(Modifier.verdictContrast(title), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, color = title)
        Text("·", color = title)
        Text(status.replaceFirstChar { it.uppercase() }, Modifier.verdictContrast(color), style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold, color = color)
    }
}

@Composable
internal fun FlowComposerHeading(run: FlowRun, action: String) {
    val recipient = when {
        run.validationContext != null -> "Validator"
        run.humanValidation -> run.sourceName
        else -> run.shortLabel
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(start = 9.dp, end = 12.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowAgentIcon(FlowAgent(icon = when {
            run.switchNode -> "diamond"
            run.humanValidation -> "user-round"
            else -> "bot"
        }))
        Text(recipient, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
            color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(action, style = MaterialTheme.typography.bodySmall, color = muted)
    }
}

@Composable
internal fun FlowComposerStatus(run: FlowRun, state: MobileState, resume: Boolean, workLabel: String?, modifier: Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            resume -> ChatIcon.Back.Draw(muted, Modifier.size(18.dp).rotate(180f))
            run.humanValidation -> FlowAgentIcon(FlowAgent(icon = "message-square"))
            else -> LoadingBuoy(muted, Modifier.size(18.dp))
        }
        val status = when {
            resume -> "Same job"
            run.humanValidation && !state.busy -> "Message only"
            else -> workLabel
        }
        if (status == null) Spacer(Modifier.weight(1f))
        else Text(status, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = muted,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (state.info.str("model").isNotBlank()) Box(Modifier.weight(1.3f), contentAlignment = Alignment.CenterEnd) {
            AgentContext(state.info, showUsage = false, showReasoning = state.info.str("reasoning").isNotBlank())
        }
    }
}

@Composable
internal fun FlowRunStatus(run: FlowRun, state: MobileState, composer: Boolean, workLabel: String?, onCancel: () -> Unit) {
    if (run.status == "error" && !run.switchNode) {
        Box(Modifier.padding(horizontal = 12.dp, vertical = 3.dp).heightIn(max = 144.dp).verticalScrollCompat()) { Failure(run.output) }
    } else if (state.busy && state.permission.isEmpty() && state.question.isEmpty()) {
        if (composer) {
            if (state.retry.isNotEmpty()) Box(Modifier.padding(horizontal = 16.dp)) { RetryNotice(state.retry) }
            return
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (run.switchNode) LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(18.dp))
            Box(Modifier.weight(1f).padding(start = if (run.switchNode) 8.dp else 0.dp)) {
                if (state.retry.isNotEmpty()) RetryNotice(state.retry)
                else if (run.switchNode && state.work == Work.RUNNING) Muted("Evaluating conditions…")
                else if (workLabel != null) Muted(workLabel)
            }
            TextButton(onClick = onCancel, enabled = state.sessionReady && state.work != Work.CANCELLING) {
                Text("Cancel execution")
            }
        }
    }
}
