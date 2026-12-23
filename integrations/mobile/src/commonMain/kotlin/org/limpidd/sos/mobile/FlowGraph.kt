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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.DpSize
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
internal fun FlowGraphViewport(flowId: String, vertical: MutableState<Boolean> = rememberSaveable(flowId) { mutableStateOf(false) },
                               content: @Composable (Boolean) -> Unit) {
    Box(Modifier.fillMaxWidth()) {
        content(vertical.value)
        val action = if (vertical.value) "Switch to horizontal layout" else "Switch to vertical layout"
        IconButton(onClick = { vertical.value = !vertical.value }, modifier = Modifier.semantics { contentDescription = action }) {
            ChatIcon.Up.Draw(LocalContentColor.current, Modifier.size(22.dp).rotate(if (vertical.value) 90f else 180f))
        }
    }
}

@Composable
internal fun FlowGraph(flow: Flow, runs: List<FlowRun>, selected: String?, onSelect: (String) -> Unit,
                       onConnect: ((FlowOutput, String) -> Unit)? = null, enabled: Boolean = true,
                       pendingCounts: Map<String, Int> = emptyMap(), discussionNodes: Map<String, DiscussionNode> = emptyMap(),
                       vertical: Boolean = false, scroll: ScrollState = rememberScrollState()) {
    val graph = remember(flow.stages) { FlowGraphLayout(flow.stages.flatten()) }
    if (graph.rows.isEmpty()) return
    val activity = remember(flow.id, runs) { runs.filter { it.flowId == flow.id }.groupBy { it.agentId } }
    var pending by remember(flow) { mutableStateOf<FlowOutput?>(null) }
    val source = pending?.let { output -> flow.stages.single().first { it.id == output.source } }
    val editing = onConnect != null
    val reduced = LocalReducedMotion.current
    @Composable fun motion(value: Dp) = if (reduced) value else animateDpAsState(value, tween(240)).value

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep the ports aligned and clear of wrapped signals, even with larger text.
        val type = MaterialTheme.typography
        val labelHeight = with(LocalDensity.current) { type.labelMedium.lineHeight.toDp() }
        val controls = if (!editing) 16.dp else if (vertical) 24.dp + labelHeight else 96.dp
        val switchControls = if (vertical) 32.dp + labelHeight * 2 else 112.dp
        val contentHeight = with(LocalDensity.current) {
            val title = maxOf(18.dp, type.titleSmall.lineHeight.toDp())
            val pendingLine = if (pendingCounts.isEmpty()) 0.dp else type.labelSmall.lineHeight.toDp()
            val signals = if (discussionNodes.isEmpty()) 24.dp else maxOf(24.dp, type.labelMedium.lineHeight.toDp())
            16.dp + title + signals + pendingLine + 6.dp
        }
        val diagram = graph.place(maxWidth, vertical, editing) { agent, width ->
            val ports = agent.conditions.size
            when {
                vertical && agent.switchNode -> DpSize(maxOf(188.dp, 72.dp * ports), maxOf(112.dp, contentHeight + 40.dp) + switchControls)
                vertical -> DpSize(width, contentHeight + controls)
                // Stack the named outputs next to the diamond, keeping each touch target at least 48 dp high.
                agent.switchNode -> DpSize(188.dp + switchControls, maxOf(132.dp, contentHeight + 40.dp, maxOf(48.dp, labelHeight * 2) * ports))
                else -> DpSize(172.dp + controls, maxOf(96.dp, contentHeight + 16.dp))
            }
        }
        // A direction change moves the ports to different sides. Animate edits only within a layout.
        val canvasWidth = key(vertical) { motion(diagram.size.width) }
        val canvasHeight = key(vertical) { motion(diagram.size.height) }
        val cards = diagram.cards.mapValues { (id, card) -> key(vertical, id) {
            card.copy(position = DpOffset(motion(card.position.x), motion(card.position.y)),
                size = DpSize(motion(card.size.width), motion(card.size.height)))
        } }
        Box(Modifier.horizontalScroll(scroll).size(canvasWidth, canvasHeight)) {
            Canvas(Modifier.matchParentSize()) {
                for (link in graph.links) {
                    val from = cards.getValue(link.output.source)
                    // A Discussion dependency has a single centered success port, not two verdicts.
                    val offset = if (discussionNodes.isEmpty()) graph.offsets.getValue(link.output) else 0f
                    val lane = graph.indirect[link]?.let { index ->
                        val inset = 5.dp + 8.dp * (abs(index) - 1)
                        if (index > 0) (if (vertical) canvasWidth else canvasHeight) - inset else inset
                    }
                    connection(from.output(vertical, offset), cards.getValue(link.target).input(vertical),
                        vertical, link.output.color, lane, from.trailing)
                }
            }
            for (row in graph.rows) for (agent in row) key(agent.id) {
                val card = cards.getValue(agent.id)
                val dx = if (vertical) 0.dp else 24.dp
                val dy = if (vertical) 24.dp else 0.dp
                val target = pending
                fun select() {
                    if (target != null) {
                        pending = null
                        onConnect?.invoke(target, agent.id)
                    } else onSelect(agent.id)
                }
                AgentCard(agent, if (agent.input) emptyList() else activity[agent.id].orEmpty(), pendingCounts[agent.id] ?: 0,
                    selected == agent.id, graph.outputs, target, source == null || agent.accepts(source), editing,
                    vertical, if (agent.switchNode) switchControls else controls, enabled,
                    ::select, { pending = if (target == it) null else it }, discussionNodes,
                    Modifier.offset(card.position.x - dx, card.position.y - dy).size(card.size.width + dx * 2, card.size.height + dy * 2))
            }
        }
    }
}

private fun DrawScope.connection(start: DpOffset, end: DpOffset, vertical: Boolean, color: Color, lane: Dp?, trailing: Dp) {
    // Route in cross-axis / depth coordinates, then transpose only the stroke for left-to-right flows.
    val x = (if (vertical) start.x else start.y).toPx()
    val y = (if (vertical) start.y else start.x).toPx()
    val toX = (if (vertical) end.x else end.y).toPx()
    val toY = (if (vertical) end.y else end.x).toPx() - 16.dp.toPx()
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
            val out = y + (trailing + 30.dp).toPx()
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
    withTransform({
        if (!vertical) {
            rotate(90f, Offset.Zero)
            scale(1f, -1f, Offset.Zero)
        }
    }) {
        drawPath(path, color, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentCard(agent: FlowAgent, runs: List<FlowRun>, pendingCount: Int, active: Boolean, outputs: Set<FlowOutput>, pending: FlowOutput?,
                      canSelect: Boolean, editing: Boolean, vertical: Boolean, controls: Dp, enabled: Boolean, select: () -> Unit,
                      choose: (FlowOutput) -> Unit, nodes: Map<String, DiscussionNode>, modifier: Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val line = muted.copy(alpha = .24f)
    val node = nodes[agent.id]
    Box(modifier) {
        val shape = if (agent.switchNode) Diamond else CompactShape
        val body = Modifier.fillMaxSize().then(if (vertical) Modifier.padding(vertical = 24.dp) else Modifier.padding(horizontal = 24.dp))
        val outputSpace = if (vertical) Modifier.padding(bottom = controls) else Modifier.padding(end = controls)
        Column((if (agent.switchNode) body.then(outputSpace) else body).clip(shape)
            .background(if (active) SelectedSurface else Slate).border(1.dp, if (active) muted else line, shape)
            .selectable(active, enabled && canSelect && (node == null || node.job != null), role = Role.Button, onClick = select)
            .then(if (node == null) Modifier else Modifier.semantics {
                contentDescription = node.description(nodes)
                stateDescription = node.statusLabel
            })
            .then(if (agent.switchNode) Modifier else Modifier.then(outputSpace).padding(start = if (vertical) 0.dp else 16.dp, top = 16.dp)),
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
            if (editing && vertical && !agent.switchNode) HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = line)
        }
        val input = pending?.takeIf { canSelect }
        val linked = pending != null && agent.rules.any { it.agentId == pending.source && it.conditionId == pending.conditionId &&
            (it.event == pending.event || it.event == "finished" || it.event == "contains") }
        val direction = if (vertical) 0f else -90f
        val inputSide = if (vertical) Alignment.TopCenter else Alignment.CenterStart
        if (!agent.input && (node == null || node.dependencies.isNotEmpty())) Box(Modifier.align(inputSide).size(48.dp).then(if (input == null) Modifier else Modifier
            .semantics { contentDescription = "Input to ${agent.label}" }
            .clickable(enabled, onClickLabel = if (linked) "Disconnect" else "Connect", role = Role.Button, onClick = select)),
            contentAlignment = Alignment.Center) {
            Port(input?.color ?: muted, input != null, input != null) { if (linked) ChatIcon.Close.Draw(it) else Chevron(it, direction) }
        }
        val ports = if (node == null) agent.outputs else agent.outputs.filter { it in outputs }
        @Composable fun Output(output: FlowOutput, modifier: Modifier) {
            val label = agent.outputLabel(output)
            val connected = output in outputs
            val click = if (!editing) modifier else modifier.semantics { contentDescription = "$label from ${agent.label}" }
                .selectable(output == pending, enabled, role = Role.Button) { choose(output) }
            @Composable fun Label(modifier: Modifier) {
                if (editing || agent.switchNode) Text(label, color = output.color, style = MaterialTheme.typography.labelMedium,
                    modifier = modifier.padding(horizontal = 2.dp), textAlign = TextAlign.Center,
                    maxLines = if (agent.switchNode) 2 else 1, overflow = TextOverflow.Ellipsis)
            }
            @Composable fun Socket() {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Port(output.color, connected || output == pending, output == pending) { tint ->
                        when {
                            editing && !connected && output != pending -> ChatIcon.Plus.Draw(tint, Modifier.size(15.dp))
                            agent.input || agent.switchNode -> Chevron(tint, direction)
                            output.event == "success" -> ChatIcon.Check.Draw(tint, Modifier.size(15.dp))
                            else -> ChatIcon.Close.Draw(tint, Modifier.size(15.dp))
                        }
                    }
                }
            }
            if (vertical) Column(click, horizontalAlignment = Alignment.CenterHorizontally) {
                Label(Modifier)
                Socket()
            } else Row(click, verticalAlignment = Alignment.CenterVertically) {
                Label(Modifier.weight(1f))
                Socket()
            }
        }
        if (vertical) Row(Modifier.align(Alignment.BottomCenter), verticalAlignment = Alignment.Bottom) {
            for (output in ports) Output(output, Modifier.weight(1f))
        } else Column(Modifier.align(Alignment.CenterEnd).fillMaxHeight()) {
            for (output in ports) Output(output, Modifier.weight(1f).width(if (editing || agent.switchNode) controls + 24.dp else 48.dp))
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
