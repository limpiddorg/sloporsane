package org.limpidd.sos.mobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Composable
internal fun FlowInbox(state: MobileState, controller: MobileController, open: (String) -> Unit) {
    val groups = state.flowState.inbox
    val tasks = remember(state.flowState.tasks) { state.flowState.tasks.associate { (it.flowId to it.id) to it.request } }
    Column(Modifier.fillMaxSize()) {
        FlowError(state, controller)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (groups.isEmpty()) item { Muted("No notifications.") }
            for ((flow, jobs) in groups) {
                item(key = "flow:${flow.id}") {
                    Text(flow.name, Modifier.padding(top = if (flow == groups.first().first) 4.dp else 8.dp),
                        style = MaterialTheme.typography.titleMedium)
                }
                items(jobs, key = { it.id }) { run ->
                    InboxJob(run, tasks[flow.id to run.taskId].orEmpty(), state, controller, open)
                }
            }
        }
    }
}

@Composable
internal fun ClearButton(label: String, enabled: Boolean, modifier: Modifier = Modifier, clear: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurface
    TextButton(onClick = clear, enabled = enabled, shape = CompactShape, modifier = modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = color.copy(alpha = .08f), contentColor = color)) {
        Text(label)
    }
}

@Composable
private fun InboxJob(run: FlowRun, request: String, state: MobileState, controller: MobileController, open: (String) -> Unit) {
    val canClear = run.clearable && !state.flowUnavailable
    fun clear() = controller.clearFlowNotifications(listOf(run))
    val hasSession = run.sessionId.isNotBlank()
    val summary = run.output.takeIf { !hasSession && it.isNotBlank() } ?: request.ifBlank { "Task #${run.taskId}" }
    val detail = listOf(run.sourceName, summary).filter { it.isNotBlank() }.joinToString(" · ")
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(Modifier.fillMaxWidth().inboxSwipe(run, canClear, ::clear), shape = CompactShape, color = Slate,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .35f))) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.weight(1f).clickable(enabled = hasSession && !state.flowUnavailable && !state.historyBusy,
                    onClickLabel = "Open conversation") { open(run.sessionId) }.padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (run.awaitingDecision) ValidationHand(Modifier.size(24.dp)) else JobSignal(run)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(run.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        FlowStatus(if (run.awaitingDecision) "waiting" else run.status, run.statusLabel)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(detail, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (!hasSession) Text(" · No session", style = MaterialTheme.typography.bodySmall, color = muted)
                        }
                    }
                    if (hasSession) ChatIcon.Right.Draw(muted, Modifier.size(20.dp))
                }
                if (run.clearable) ClearButton("Clear", canClear, clear = ::clear)
            }
            if (run.awaitingDecision) ValidationButtons(!state.flowUnavailable && state.canDecideFromInbox(run)) {
                controller.decideFlow(run, it, fromInbox = true)
            }
        }
    }
}

@Composable
private fun Modifier.inboxSwipe(run: FlowRun, enabled: Boolean, clear: () -> Unit): Modifier {
    var offset by remember(run, enabled) { mutableFloatStateOf(0f) }
    return pointerInput(run, enabled) {
        val threshold = 64.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var dragging = false
            var vertical = false
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (!dragging && abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) >= abs(delta.x)) vertical = true
                    if (vertical) {
                        // Leave scrolling to the list. On a short list still suppress the tap on release.
                        if (!change.pressed) { change.consume(); break }
                        if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
                        continue
                    }
                    if (abs(delta.x) > viewConfiguration.touchSlop) dragging = true
                    if (dragging) {
                        // Cancel the child tap even on a short swipe or a non-dismissible validation.
                        change.consume()
                        if (enabled) offset = delta.x
                    }
                    if (!change.pressed) {
                        if (enabled && dragging && abs(delta.x) >= threshold && abs(delta.x) > 1.5f * abs(delta.y)) clear()
                        break
                    }
                }
            } finally { offset = 0f }
        }
    }.graphicsLayer { translationX = offset }
}
