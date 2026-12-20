package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val operators = mapOf("or" to "OR", "and" to "AND")
private val verdicts = mapOf("success" to "Success", "failure" to "Failure", "finished" to "Either")
private val FlowTrigger.status get() = if (satisfied) "Satisfied" else "Waiting"
private fun FlowTrigger.edge(first: Boolean): String = when (this) {
    is TriggerCondition -> agentId
    is TriggerGroup -> (if (first) children.first() else children.last()).edge(first)
}

@Composable
internal fun FlowTriggerTree(group: TriggerGroup, sources: Map<String, FlowAgent> = emptyMap(),
                             rules: List<FlowRule> = emptyList(), enabled: Boolean = true, change: ((TriggerGroup) -> Unit)? = null) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Leave room for the controls even when several brackets share a narrow screen.
        val indent = minOf(12.dp, maxWidth / 3 / (group.levels() - 1).coerceAtLeast(1))
        @Composable
        fun level(current: TriggerGroup, depth: Int, update: (TriggerGroup) -> Unit, ungroup: (() -> Unit)? = null) {
            Column(if (ungroup == null) Modifier else Modifier.bracket(indent)) {
                current.children.forEachIndexed { index, child ->
                    if (index > 0) {
                        if (change == null) {
                            Text(current.op.uppercase(), Modifier.padding(vertical = 4.dp).semantics { stateDescription = current.status },
                                color = if (current.satisfied) Mint else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall)
                        } else {
                            val left = sources[current.children[index - 1].edge(false)]?.label
                            val right = sources[child.edge(true)]?.label
                            TriggerMenu("Operator between $left and $right", current.op, operators, enabled,
                                select = { update(current.copy(op = it)) },
                                groupBoth = if (current.canGroup(index - 1, depth)) ({ update(current.group(index - 1)) }) else null,
                                ungroup = ungroup)
                        }
                    }
                    when (child) {
                        is TriggerGroup -> level(child, depth + 1, { update(current.replace(index, it)) }, { update(current.ungroup(index)) })
                        is TriggerCondition -> {
                            val source = if (change == null) null else sources[child.agentId]
                            val rule = if (change == null) null else rules.find { it.agentId == child.agentId }
                            ConditionRow(child, source, rule, enabled,
                                if (change == null) null else ({ update(current.replace(index, it)) }))
                        }
                    }
                }
            }
        }
        level(group, 0, change ?: {})
    }
}

private fun Modifier.bracket(indent: Dp) = drawBehind {
    val left = 1.dp.toPx()
    val top = 8.dp.toPx()
    val bottom = size.height - top
    val radius = indent.toPx() / 2
    val bracket = Path().apply {
        moveTo(left + radius, top)
        cubicTo(left, top, left, top, left, top + radius)
        lineTo(left, bottom - radius)
        cubicTo(left, bottom, left, bottom, left + radius, bottom)
    }
    drawPath(bracket, SosColors.outline, style = Stroke(1.dp.toPx(), cap = StrokeCap.Round))
}.padding(start = indent)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConditionRow(condition: TriggerCondition, source: FlowAgent?, rule: FlowRule?, enabled: Boolean,
                         change: ((TriggerCondition) -> Unit)?) {
    val agent = source ?: FlowAgent(name = condition.name.ifBlank { condition.agentId }, icon = condition.icon, color = condition.color)
    val name = agent.label
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, itemVerticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).widthIn(min = 88.dp).padding(end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowAgentIcon(agent)
            Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        }
        if (change == null) {
            Muted(verdicts[condition.event] ?: condition.event, Modifier.padding(end = 8.dp))
            Text("${condition.received}/${condition.count} · ${condition.status}", style = MaterialTheme.typography.bodySmall,
                color = if (condition.satisfied) Mint else MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val event = when (rule?.event) {
                "success", "failure" -> rule.event
                else -> condition.event
            }
            TriggerMenu("Verdict for $name", event, verdicts, enabled && rule?.event == "finished",
                select = { change(condition.copy(event = it)) })
            val count = condition.count.coerceAtLeast(1)
            Row(Modifier.width(IntrinsicSize.Max), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ change(condition.copy(event = event, count = count - 1)) },
                    Modifier.semantics { contentDescription = "Decrease required results for $name"; stateDescription = count.toString() },
                    enabled = enabled && count > 1) {
                    Text("−", style = MaterialTheme.typography.titleLarge)
                }
                Text(count.toString(), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                IconButton({ change(condition.copy(event = event, count = count + 1)) },
                    Modifier.semantics { contentDescription = "Increase required results for $name"; stateDescription = count.toString() },
                    enabled = enabled && count < Int.MAX_VALUE) {
                    ChatIcon.Plus.Draw(LocalContentColor.current)
                }
            }
        }
    }
}

@Composable
internal fun TriggerMenu(label: String, value: String, options: Map<String, String>, enabled: Boolean, select: (String) -> Unit,
                        groupBoth: (() -> Unit)? = null, ungroup: (() -> Unit)? = null) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    val current = options[value] ?: value
    Box {
        TextButton({ expanded = true }, Modifier.semantics { contentDescription = "$label: $current" }, enabled = enabled,
            colors = ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            shape = CompactShape, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text(current, style = MaterialTheme.typography.labelMedium)
            Chevron(LocalContentColor.current, if (expanded) 180f else 0f)
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
            for ((key, text) in options) {
                DropdownMenuItem({ Text(text) }, { expanded = false; select(key) }, Modifier.choiceBackground(key == value),
                    trailingIcon = { if (key == value) ChatIcon.Check.Draw(LocalContentColor.current) })
            }
            if (groupBoth != null) DropdownMenuItem({ Text("Group both") }, { expanded = false; groupBoth() })
            if (ungroup != null) DropdownMenuItem({ Text("Ungroup") }, { expanded = false; ungroup() })
        }
    }
}
