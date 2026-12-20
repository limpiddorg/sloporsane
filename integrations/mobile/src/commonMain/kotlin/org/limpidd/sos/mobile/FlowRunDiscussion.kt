package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    val outputs: List<FlowRun>,
    val results: Map<String, FlowResult>,
)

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
    return FlowRunDiscussion(source, attached != null, request, source.parents.mapNotNull(byId::get),
        if (attached != null) runs.filter { source.id in it.parents } else emptyList(),
        source.results(messages, attached != null))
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
    if (reply != null && "flow_success" !in reply.record.obj("metadata") && matchesResult(reply.text)) {
        put(reply.key, FlowResult(status, output))
    }
}

private fun FlowRun.matchesResult(text: String): Boolean {
    if (status != "success" && status != "failure") return false
    val result = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return false
    return result["success"] == JsonPrimitive(status == "success") && result["output"] == JsonPrimitive(output)
}

@Composable
internal fun FlowRunHeader(discussion: FlowRunDiscussion, enabled: Boolean, onFlow: (String) -> Unit,
                           onOpen: (FlowRun) -> Unit, onFork: () -> Unit) {
    val run = discussion.source
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onFlow(run.flowId) }, modifier = Modifier.semantics { contentDescription = "Back to flow" }) {
            ChatIcon.Back.Draw(LocalContentColor.current, Modifier.size(22.dp))
        }
        Text("${run.agentName} #${run.taskId}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (run.status == "running") LoadingBuoy(Lagoon, Modifier.size(24.dp))
        Box {
            var expanded by remember(run.id) { mutableStateOf(false) }
            TextButton(onClick = { expanded = true }, enabled = enabled && (discussion.inputs.isNotEmpty() || discussion.outputs.isNotEmpty())) {
                Text("Triggers")
                Chevron(LocalContentColor.current)
            }
            DropdownMenu(expanded, { expanded = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
                for ((label, links) in listOf("Triggered by" to discussion.inputs, "Triggered" to discussion.outputs)) {
                    if (links.isEmpty()) continue
                    Muted(label, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    for (link in links) DropdownMenuItem(
                        text = { Text("${link.agentName} #${link.taskId} · ${link.status}") },
                        enabled = enabled && link.sessionId.isNotBlank(),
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
internal fun FlowWorkMessage(discussion: FlowRunDiscussion, request: String) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(request, style = MaterialTheme.typography.bodyLarge)
            for (input in discussion.inputs) Column {
                FlowVerdict(input.status, "${input.agentName} #${input.taskId}")
                Text(input.output, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
internal fun FlowVerdict(status: String, name: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium)
        Muted("·")
        Text(status.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold, color = if (status == "failure") SlopModeColor else LocalContentColor.current)
    }
}

@Composable
internal fun FlowRunStatus(run: FlowRun, state: MobileState, onCancel: () -> Unit) {
    if (run.status == "error") {
        Box(Modifier.padding(12.dp)) { Failure(run.output) }
    } else if (state.busy && state.permission.isEmpty() && state.question.isEmpty()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (state.retry.isNotEmpty()) RetryNotice(state.retry) else Muted(state.work.label)
            }
            TextButton(onClick = onCancel, enabled = state.sessionReady && state.work != Work.CANCELLING) {
                Text("Cancel execution")
            }
        }
    }
}
