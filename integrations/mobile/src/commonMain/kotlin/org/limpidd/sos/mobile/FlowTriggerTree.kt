package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private val operators = mapOf("or" to "OR", "and" to "AND")
private val FlowTrigger.status get() = if (skipped) "Skipped" else if (satisfied) "Satisfied" else "Waiting"
private fun TriggerGroup.depthOf(leaf: TriggerLeaf): Int? = children.firstNotNullOfOrNull {
    if (it is TriggerGroup) it.depthOf(leaf)?.plus(1) else if (it == leaf) 0 else null
}

@Composable
internal fun FlowTriggerTree(group: TriggerGroup, sources: Map<String, FlowAgent> = emptyMap(),
                             rules: List<FlowRule> = emptyList(), enabled: Boolean = true, flowTimers: Boolean = false,
                             change: ((TriggerGroup) -> Unit)? = null) {
    fun name(node: FlowTrigger, first: Boolean): String = when (node) {
        is TriggerCondition -> {
            val source = sources[node.agentId]
            val label = source?.label ?: node.name.ifBlank { node.agentId }
            if (node.event != "condition") label else {
                val port = source?.outputLabel(FlowOutput(node.agentId, node.event, node.conditionId)) ?: node.conditionName
                "$label / $port"
            }
        }
        is TriggerTimer -> "Timer"
        is TriggerGroup -> name(if (first) node.children.first() else node.children.last(), first)
    }
    val order = remember(group, change != null) { if (change != null) TriggerOrder(group) else null }
    val drag = remember(order, enabled) { order?.let(::TriggerDrag) }
    val commit by rememberUpdatedState(change)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val indent = minOf(12.dp, maxWidth / 4 / (group.levels() - 1).coerceAtLeast(1))
        val capture = if (drag == null || !enabled) Modifier else drag.capture(indent) { commit?.invoke(it) }
        val preview = drag?.preview ?: group
        val moving = drag?.moving
        @Composable
        fun row(leaf: TriggerLeaf, depth: Int, update: (TriggerLeaf) -> Unit) {
            TriggerRow(leaf, name(leaf, true), (leaf as? TriggerCondition)?.let { sources[it.agentId] },
                rules, enabled, handle = { drag?.Handle(leaf, name(leaf, true), depth, if (enabled) change else null) },
                change = if (change == null) null else update,
                remove = if (change != null && order?.canRemove == true) ({ change(group.relocate(leaf)) }) else null)
        }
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
                            val left = name(current.children[index - 1], false)
                            val right = name(child, true)
                            TriggerMenu("Operator between $left and $right", current.op, operators, enabled,
                                select = { update(current.copy(op = it)) },
                                groupBoth = if (current.canGroup(index - 1, depth)) ({ update(current.group(index - 1)) }) else null,
                                ungroup = ungroup)
                        }
                    }
                    when (child) {
                        is TriggerGroup -> level(child, depth + 1, { update(current.replace(index, it)) }, { update(current.ungroup(index)) })
                        is TriggerLeaf -> if (child != moving) {
                            row(child, depth) { update(current.replace(index, it)) }
                        } else {
                            Spacer(Modifier.fillMaxWidth().height(48.dp).drawBehind {
                                val start = Offset(0f, -2.dp.toPx())
                                drawLine(SosColors.onSurface, start, start.copy(x = size.width), 2.dp.toPx())
                                drawCircle(SosColors.onSurfaceVariant, 3.dp.toPx(), start)
                            })
                        }
                    }
                }
            }
        }
        Box(capture.fillMaxWidth()) {
            level(preview, 0, change ?: {})
            if (moving != null) {
                val depth = preview.depthOf(moving) ?: 0
                Surface(Modifier.padding(start = indent * depth).offset { IntOffset(0, drag.top.roundToInt()) },
                    shape = CompactShape, color = SelectedSurface, shadowElevation = 6.dp,
                    border = androidx.compose.foundation.BorderStroke(1.dp, SosColors.outline)) {
                    row(moving, depth) {}
                }
            }
        }
    }
    if (change != null && order != null && rules.isNotEmpty()) {
        AddConditionMenu(group, sources, order.missingRules(rules), flowTimers, enabled, change)
    }
}

@Composable
private fun AddConditionMenu(group: TriggerGroup, sources: Map<String, FlowAgent>, missing: List<FlowRule>,
                             flowTimers: Boolean, enabled: Boolean, change: (TriggerGroup) -> Unit) {
    if (!flowTimers && missing.isEmpty()) return
    var expanded by remember(enabled) { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, shape = CompactShape,
            modifier = Modifier.semantics { contentDescription = "Add condition" }, contentPadding = PaddingValues(horizontal = 8.dp)) {
            ChatIcon.Plus.Draw(LocalContentColor.current)
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
            if (flowTimers) DropdownMenuItem({ Text("Timer") }, { expanded = false; change(group.addTimer()) },
                trailingIcon = { ChatIcon.Clock.Draw(SosColors.onSurfaceVariant) })
            for (rule in missing) {
                val source = sources.getValue(rule.agentId)
                val output = source.outputLabel(FlowOutput(source.id, rule.event, rule.conditionId))
                DropdownMenuItem({ Text(verdictSuffix("${source.label} / $output", output, flowVerdictColor(rule.event))) },
                    { expanded = false; change(group.addCondition(rule)) },
                    trailingIcon = { FlowAgentIcon(source) })
            }
        }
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
private fun TriggerRow(leaf: TriggerLeaf, name: String, source: FlowAgent?, rules: List<FlowRule>, enabled: Boolean,
                       handle: @Composable () -> Unit, change: ((TriggerLeaf) -> Unit)?, remove: (() -> Unit)?) {
    val verdicts = verdictLabels(source?.humanValidation ?: ((leaf as? TriggerCondition)?.humanValidation == true),
        source?.crewmateCheck ?: ((leaf as? TriggerCondition)?.crewmateCheck == true))
    val condition = leaf is TriggerCondition && leaf.event == "condition"
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, itemVerticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).widthIn(min = if (change == null) 72.dp else 88.dp).padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            handle()
            when (leaf) {
                is TriggerTimer -> ChatIcon.Clock.Draw(SosColors.onSurfaceVariant)
                is TriggerCondition -> FlowAgentIcon(source ?: FlowAgent(name = name, icon = leaf.icon, color = leaf.color))
            }
            Text(name, Modifier.padding(start = 4.dp), maxLines = if (condition) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        }
        if (change == null) {
            val progressColumn = Modifier.width(if (condition) 108.dp else 180.dp)
            when (leaf) {
                is TriggerTimer -> TimerProgress(leaf, progressColumn)
                is TriggerCondition -> Row(progressColumn, verticalAlignment = Alignment.CenterVertically) {
                    if (!condition) {
                        val color = flowVerdictColor(leaf.event) ?: SosColors.onSurfaceVariant
                        Text(verdicts[leaf.event] ?: leaf.event, Modifier.width(72.dp).wrapContentWidth(Alignment.Start).verdictContrast(color),
                            style = MaterialTheme.typography.bodySmall, color = color)
                    }
                    Text("${leaf.received}/${leaf.count} · ${leaf.status}", Modifier.weight(1f), textAlign = TextAlign.End,
                        style = MaterialTheme.typography.bodySmall, color = if (leaf.satisfied) Mint else SosColors.onSurfaceVariant)
                }
            }
        } else Row(Modifier.width((if (condition) 98.dp else 174.dp) + if (remove != null) 48.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically) {
            when (leaf) {
                is TriggerTimer -> {
                    TimerMenu(leaf, enabled, change)
                    Spacer(Modifier.weight(1f))
                }
                is TriggerCondition -> ConditionControls(leaf, name, verdicts,
                    rules.find { it.agentId == leaf.agentId && it.conditionId == leaf.conditionId }, enabled, change)
            }
            if (remove != null) {
                val label = if (leaf is TriggerTimer) "Remove timer: ${leaf.label}" else "Remove condition: $name"
                DeleteButton(label, enabled, remove)
            }
        }
    }
}

@Composable
private fun RowScope.ConditionControls(condition: TriggerCondition, name: String, verdicts: Map<String, String>,
                                       rule: FlowRule?, enabled: Boolean, change: (TriggerCondition) -> Unit) {
    val event = when (rule?.event) {
        "success", "failure" -> rule.event
        else -> condition.event
    }
    if (event != "condition") TriggerMenu("Verdict for $name", event, verdicts, enabled && rule?.event == "finished",
        select = { change(condition.copy(event = it)) }, inColumn = true)
    val count = condition.count.coerceAtLeast(1)
    IconButton({ change(condition.copy(event = event, count = count - 1)) },
        Modifier.width(38.dp).semantics { contentDescription = "Decrease required results for $name"; stateDescription = count.toString() },
        enabled = enabled && count > 1) {
        Text("−", style = MaterialTheme.typography.titleLarge)
    }
    Text(count.toString(), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
    IconButton({ change(condition.copy(event = event, count = count + 1)) },
        Modifier.width(38.dp).semantics { contentDescription = "Increase required results for $name"; stateDescription = count.toString() },
        enabled = enabled && count < Int.MAX_VALUE) {
        ChatIcon.Plus.Draw(LocalContentColor.current)
    }
}

@Composable
internal fun TriggerMenu(label: String, value: String, options: Map<String, String>, enabled: Boolean, select: (String) -> Unit,
                        groupBoth: (() -> Unit)? = null, ungroup: (() -> Unit)? = null, inColumn: Boolean = false) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    val current = options[value] ?: value
    val modifier = if (inColumn) Modifier.width(76.dp) else Modifier
    Box {
        TextButton({ expanded = true }, modifier.semantics { contentDescription = "$label: $current" }, enabled = enabled,
            colors = ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            shape = CompactShape, contentPadding = PaddingValues(horizontal = 4.dp)) {
            val color = flowVerdictColor(value) ?: LocalContentColor.current
            Text(current, Modifier.weight(1f, fill = inColumn).verdictContrast(color), style = MaterialTheme.typography.labelMedium, color = color)
            Chevron(LocalContentColor.current, if (expanded) 180f else 0f)
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
            for ((key, text) in options) {
                DropdownMenuItem({
                    val color = flowVerdictColor(key) ?: LocalContentColor.current
                    Text(text, Modifier.verdictContrast(color), color = color)
                },
                    { expanded = false; select(key) }, Modifier.choiceBackground(key == value),
                    trailingIcon = { if (key == value) ChatIcon.Check.Draw(LocalContentColor.current) })
            }
            if (groupBoth != null) DropdownMenuItem({ Text("Group both") }, { expanded = false; groupBoth() })
            if (ungroup != null) DropdownMenuItem({ Text("Ungroup") }, { expanded = false; ungroup() })
        }
    }
}
