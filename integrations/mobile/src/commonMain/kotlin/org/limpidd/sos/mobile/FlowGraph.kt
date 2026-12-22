package org.limpidd.sos.mobile

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs

private val FlowOutput.color get() = when (event) {
    "success" -> Mint
    "failure" -> Coral
    "condition" -> Lagoon
    else -> SosColors.onSurfaceVariant
}

internal fun diamondPath(size: Size) = Path().apply {
    moveTo(size.width / 2, 0f)
    lineTo(size.width, size.height / 2)
    lineTo(size.width / 2, size.height)
    lineTo(0f, size.height / 2)
    close()
}

private val Diamond = GenericShape { size, _ -> addPath(diamondPath(size)) }

@Composable
internal fun FlowGraph(flow: Flow, runs: List<FlowRun>, selected: String?, onSelect: (String) -> Unit,
                       onConnect: ((FlowOutput, String) -> Unit)? = null, enabled: Boolean = true,
                       pendingCounts: Map<String, Int> = emptyMap(), discussionNodes: Map<String, DiscussionNode> = emptyMap(),
                       scroll: ScrollState = rememberScrollState()) {
    val graph = remember(flow.stages) { FlowGraphLayout(flow.stages.flatten()) }
    if (graph.rows.isEmpty()) return
    val activity = remember(flow.id, runs) { runs.filter { it.flowId == flow.id }.groupBy { it.agentId } }
    var pending by remember(flow) { mutableStateOf<FlowOutput?>(null) }
    val source = pending?.let { output -> flow.stages.single().first { it.id == output.source } }
    val editing = onConnect != null
    val reduced = LocalReducedMotion.current
    @Composable fun motion(value: Dp) = if (reduced) value else animateDpAsState(value, tween(240)).value

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 16.dp
        val rowGap = if (editing) 62.dp else 50.dp
        // Keep the ports aligned and clear of wrapped signals, even with larger text.
        val type = MaterialTheme.typography
        val labelHeight = with(LocalDensity.current) { type.labelMedium.lineHeight.toDp() }
        val controls = if (editing) 24.dp + labelHeight else 16.dp
        val switchControls = 32.dp + labelHeight * 2
        val height = with(LocalDensity.current) {
            val title = maxOf(18.dp, type.titleSmall.lineHeight.toDp())
            val pendingLine = if (pendingCounts.isEmpty()) 0.dp else type.labelSmall.lineHeight.toDp()
            val signals = if (discussionNodes.isEmpty()) 24.dp else maxOf(24.dp, type.labelMedium.lineHeight.toDp())
            16.dp + title + signals + pendingLine + 6.dp + controls
        }
        val top = 40.dp
        val switchHeight = maxOf(112.dp, height - controls + 40.dp) + switchControls
        val lanes = graph.indirect.values.maxOfOrNull { abs(it) } ?: 0
        val gutter = if (lanes == 0) 2.dp else 12.dp + 8.dp * lanes
        val width = motion(((maxWidth - gap - gutter * 2) / 2).coerceIn(132.dp, 206.dp))
        val single = motion((maxWidth - gutter * 2).coerceIn(132.dp, 206.dp))
        // Keep a full touch target and room for two lines per condition on narrow screens.
        val widths = graph.rows.flatten().associate { agent ->
            agent.id to when {
                agent.switchNode -> maxOf(188.dp, 72.dp * agent.conditions.size)
                agent.id in graph.single -> single
                else -> width
            }
        }
        val rowWidths = graph.rows.map { row -> row.fold(gap * row.lastIndex) { sum, agent -> sum + widths.getValue(agent.id) } }
        val heights = graph.rows.map { row -> if (row.any { it.switchNode }) switchHeight else height }
        val canvasWidth = motion(maxOf(maxWidth, rowWidths.max() + gutter * 2))
        val canvasHeight = motion(heights.fold(top + rowGap * graph.rows.lastIndex + 42.dp) { sum, h -> sum + h })
        // Cards and lines share animated centers so a relayout never detaches a port.
        val centers = mutableMapOf<String, DpOffset>()
        var y = top
        for ((i, row) in graph.rows.withIndex()) {
            var x = (canvasWidth - rowWidths[i]) / 2
            for (agent in row) key(agent.id) {
                val w = widths.getValue(agent.id)
                centers[agent.id] = DpOffset(motion(x + w / 2), motion(y))
                x += w + gap
            }
            y += heights[i] + rowGap
        }
        Box(Modifier.horizontalScroll(scroll).size(canvasWidth, canvasHeight)) {
            Canvas(Modifier.matchParentSize()) {
                for (link in graph.links) {
                    val from = centers.getValue(link.output.source)
                    // A Discussion dependency has a single centered success port, not two verdicts.
                    val dx = if (discussionNodes.isEmpty()) widths.getValue(link.output.source) * graph.offsets.getValue(link.output) else 0.dp
                    val start = DpOffset(from.x + dx, from.y + if (link.output.event == "condition") switchHeight else height)
                    val lane = graph.indirect[link]?.let { index ->
                        val inset = 5.dp + 8.dp * (abs(index) - 1)
                        if (index > 0) canvasWidth - inset else inset
                    }
                    connection(start, centers.getValue(link.target), link.output.color, lane)
                }
            }
            for (row in graph.rows) for (agent in row) key(agent.id) {
                val center = centers.getValue(agent.id)
                val cardWidth = widths.getValue(agent.id)
                val cardHeight = if (agent.switchNode) switchHeight else height
                val target = pending
                fun select() {
                    if (target != null) {
                        pending = null
                        onConnect?.invoke(target, agent.id)
                    } else onSelect(agent.id)
                }
                AgentCard(agent, if (agent.input) emptyList() else activity[agent.id].orEmpty(), pendingCounts[agent.id] ?: 0,
                    selected == agent.id, graph.outputs, target, source == null || agent.accepts(source), editing,
                    if (agent.switchNode) switchControls else controls, enabled,
                    ::select, { pending = if (target == it) null else it }, discussionNodes,
                    Modifier.offset(center.x - cardWidth / 2, center.y - 24.dp).size(cardWidth, cardHeight + 48.dp))
            }
        }
    }
}

private fun DrawScope.connection(start: DpOffset, end: DpOffset, color: Color, lane: Dp? = null) {
    val x = start.x.toPx()
    val y = start.y.toPx()
    val toX = end.x.toPx()
    val toY = (end.y - 16.dp).toPx()
    val arrow = 4.dp.toPx()
    val path = Path().apply {
        moveTo(x, y)
        if (lane == null) {
            val mid = (y + toY) / 2
            cubicTo(x, mid, toX, mid, toX, toY)
        } else {
            // Return paths and skipped rows travel around the outside of the diagram.
            val rail = lane.toPx()
            val radius = 14.dp.toPx()
            val sign = if (rail < x) 1 else -1
            val out = y + 30.dp.toPx()
            val into = toY - 18.dp.toPx()
            val direction = if (into < out) -1 else 1
            cubicTo(x, out, x, out, x - sign * radius, out)
            lineTo(rail + sign * radius, out)
            cubicTo(rail, out, rail, out, rail, out + direction * radius)
            lineTo(rail, into - direction * radius)
            cubicTo(rail, into, rail, into, rail + sign * radius, into)
            lineTo(toX - sign * radius, into)
            cubicTo(toX, into, toX, into, toX, toY)
        }
        moveTo(toX - arrow, toY - arrow)
        lineTo(toX, toY)
        lineTo(toX + arrow, toY - arrow)
    }
    drawPath(path, color, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentCard(agent: FlowAgent, runs: List<FlowRun>, pendingCount: Int, active: Boolean, outputs: Set<FlowOutput>, pending: FlowOutput?,
                      canSelect: Boolean, editing: Boolean, controls: Dp, enabled: Boolean, select: () -> Unit,
                      choose: (FlowOutput) -> Unit, nodes: Map<String, DiscussionNode>, modifier: Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val line = muted.copy(alpha = .24f)
    val node = nodes[agent.id]
    Box(modifier) {
        val shape = if (agent.switchNode) Diamond else CompactShape
        val body = Modifier.fillMaxSize().padding(vertical = 24.dp)
        Column((if (agent.switchNode) body.padding(bottom = controls) else body).clip(shape)
            .background(if (active) SelectedSurface else Slate).border(1.dp, if (active) muted else line, shape)
            .selectable(active, enabled && canSelect && (node == null || node.job != null), role = Role.Button, onClick = select)
            .then(if (node == null) Modifier else Modifier.semantics {
                contentDescription = node.description(nodes)
                stateDescription = node.statusLabel
            })
            .then(if (agent.switchNode) Modifier else Modifier.padding(top = 16.dp, bottom = controls)),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.weight(1f).fillMaxWidth(if (agent.switchNode) .56f else 1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!agent.switchNode) FlowAgentIcon(agent)
                        Text(agent.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (node == null) FlowSignals(runs)
                }
                if (node != null) Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    JobStatusSignal(node.status, node.statusLabel)
                    Text(node.statusLabel, style = MaterialTheme.typography.labelMedium, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (pendingCount > 0) Text("$pendingCount pending", style = MaterialTheme.typography.labelSmall, color = muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (editing && !agent.switchNode) HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = line)
        }
        val input = pending?.takeIf { canSelect }
        val linked = pending != null && agent.rules.any { it.agentId == pending.source && it.conditionId == pending.conditionId &&
            (it.event == pending.event || it.event == "finished" || it.event == "contains") }
        if (!agent.input && (node == null || node.dependencies.isNotEmpty())) Box(Modifier.align(Alignment.TopCenter).size(48.dp).then(if (input == null) Modifier else Modifier
            .semantics { contentDescription = "Input to ${agent.label}" }
            .clickable(enabled, onClickLabel = if (linked) "Disconnect" else "Connect", role = Role.Button, onClick = select)),
            contentAlignment = Alignment.Center) {
            Port(input?.color ?: muted, input != null, input != null) { if (linked) ChatIcon.Close.Draw(it) else Chevron(it) }
        }
        Row(Modifier.align(Alignment.BottomCenter), verticalAlignment = Alignment.Bottom) {
            for (output in agent.outputs) {
                val label = agent.outputLabel(output)
                val connected = output in outputs
                if (node != null && !connected) continue
                val click = if (!editing) Modifier else Modifier.semantics { contentDescription = "$label from ${agent.label}" }
                    .selectable(output == pending, enabled, role = Role.Button) { choose(output) }
                Column(Modifier.weight(1f).then(click), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (editing || agent.switchNode) Text(label, color = output.color, style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 2.dp), textAlign = TextAlign.Center,
                        maxLines = if (agent.switchNode) 2 else 1, overflow = TextOverflow.Ellipsis)
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Port(output.color, connected || output == pending, output == pending) { tint ->
                            when {
                                editing && !connected && output != pending -> ChatIcon.Plus.Draw(tint, Modifier.size(15.dp))
                                agent.input || agent.switchNode -> Chevron(tint)
                                output.event == "success" -> ChatIcon.Check.Draw(tint, Modifier.size(15.dp))
                                else -> ChatIcon.Close.Draw(tint, Modifier.size(15.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Port(color: Color, filled: Boolean, highlight: Boolean, content: @Composable (Color) -> Unit) {
    val halo = if (highlight) color.copy(alpha = .24f) else MaterialTheme.colorScheme.background
    Box(Modifier.size(if (highlight) 32.dp else 26.dp).background(halo, CircleShape), contentAlignment = Alignment.Center) {
        Box(Modifier.size(21.dp).background(if (filled) color else Slate, CircleShape).border(1.dp, color, CircleShape),
            contentAlignment = Alignment.Center) { content(if (filled) Ink else color) }
    }
}
