package org.limpidd.sos.mobile

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs

internal data class FlowOutput(val source: String, val event: String, val conditionId: String = "")
internal data class FlowLink(val output: FlowOutput, val target: String)

internal fun FlowAgent.accepts(source: FlowAgent) = !input && (!gate || source.ordinaryAgent)

private val agentVerdicts = mapOf("success" to "Success", "failure" to "Failure", "finished" to "Either")
private val humanVerdicts = mapOf("success" to "Approved", "failure" to "Rejected", "finished" to "Either")
private val checkVerdicts = mapOf("success" to "Continue")
internal fun verdictLabels(humanValidation: Boolean, crewmateCheck: Boolean = false) = when {
    crewmateCheck -> checkVerdicts
    humanValidation -> humanVerdicts
    else -> agentVerdicts
}
internal fun FlowAgent.outputLabel(output: FlowOutput): String {
    if (input) return "Output"
    if (!switchNode) return verdictLabels(humanValidation, crewmateCheck)[output.event] ?: output.event
    val index = conditions.indexOfFirst { it.id == output.conditionId }
    return conditions.getOrNull(index)?.name?.trim()?.ifBlank { "Condition ${index + 1}" } ?: "Condition"
}

internal class FlowGraphLayout(agents: List<FlowAgent>) {
    val links = agents.flatMap { target ->
        target.rules.flatMap { rule ->
            // Both verdicts can contribute to a text filter as well as a finished rule.
            val events = when (rule.event) {
                "finished", "contains" -> listOf("success", "failure")
                else -> listOf(rule.event)
            }
            events.map { FlowLink(FlowOutput(rule.agentId, it, rule.conditionId), target.id) }
        }
    }
    val outputs = links.map { it.output }.toSet()
    val offsets = agents.flatMap { agent ->
        val ports = agent.outputs
        ports.mapIndexed { index, port -> port to ((index + .5f) / ports.size - .5f) }
    }.toMap()
    val rows: List<List<FlowAgent>>
    val single: Set<String>
    val indirect: Map<FlowLink, Int>

    init {
        // A cycle must start with an agent, never with a validation waiting for its result.
        val ids = agents.filterNot { it.gate }.map { it.id }
        val next = links.groupBy({ it.output.source }, { it.target })
        val seen = mutableSetOf<String>()
        val order = mutableListOf<String>()
        fun visit(id: String): Boolean {
            if (!seen.add(id)) return false
            for (child in next[id].orEmpty()) visit(child)
            order.add(id)
            return true
        }
        // As in the daemon, reverse the candidates to discard nodes that only
        // appeared to be roots because their source cycle was stored later.
        val roots = agents.filter { it.rules.isEmpty() }.map { it.id }
        val candidates = (roots + ids).filter(::visit)
        seen.clear()
        val entries = candidates.asReversed().filter(::visit).asReversed()
        // Only omit DFS back edges for ranking. Every original link is still drawn.
        seen.clear()
        order.clear()
        for (entry in entries) visit(entry)
        val depth = mutableMapOf<String, Int>()
        seen.clear()
        for (id in order.asReversed()) {
            seen.add(id)
            for (target in next[id].orEmpty()) {
                if (target !in seen) depth[target] = maxOf(depth[target] ?: 0, (depth[id] ?: 0) + 1)
            }
        }
        // Keep siblings in port order: Success before Failure on the cross axis.
        val ordered = mutableListOf<List<FlowAgent>>()
        for ((i, row) in agents.groupBy { depth[it.id] ?: 0 }.entries.sortedBy { it.key }) {
            val previous = ordered.lastOrNull().orEmpty().mapIndexed { j, node -> node.id to j }.toMap()
            ordered.add(if (i == 0) row else row.sortedBy { node ->
                node.rules.mapNotNull { rule ->
                    val position = previous[rule.agentId] ?: return@mapNotNull null
                    position + when (rule.event) {
                        "success" -> -.25
                        "failure" -> .25
                        "condition" -> offsets[FlowOutput(rule.agentId, rule.event, rule.conditionId)]?.toDouble() ?: 0.0
                        else -> 0.0
                    }
                }.average()
            })
        }
        rows = ordered
        single = rows.mapNotNull { it.singleOrNull()?.id }.toSet()
        var left = 0
        var right = 0
        indirect = links.filter { (depth[it.target] ?: 0) != (depth[it.output.source] ?: 0) + 1 }.associateWith { link ->
            val row = rows[depth[link.output.source] ?: 0]
            val position = row.indexOfFirst { it.id == link.output.source } - row.lastIndex / 2f
            if (position > 0 || (position == 0f && link.output.event == "failure")) ++right else --left
        }
    }
}

internal fun switchCardSize(ports: Int, vertical: Boolean, labelHeight: Dp, minHeight: Dp): DpSize {
    // Reserve room for two lines per condition without shrinking the 48 dp touch targets.
    val slot = if (vertical) 72.dp else maxOf(48.dp, labelHeight * 2)
    val side = maxOf(192.dp, slot * ports, minHeight)
    return DpSize(side, side)
}

internal data class FlowCard(val position: DpOffset, val size: DpSize, val trailing: Dp) {
    fun input(vertical: Boolean) = position + if (vertical) DpOffset(size.width / 2, 0.dp) else DpOffset(0.dp, size.height / 2)

    fun output(vertical: Boolean, offset: Float) = position + if (vertical) {
        DpOffset(size.width * (.5f + offset), size.height)
    } else DpOffset(size.width, size.height * (.5f + offset))
}

internal data class FlowDiagram(val size: DpSize, val cards: Map<String, FlowCard>)

// Measure upright cards along the flow and center each rank on the perpendicular axis.
internal fun FlowGraphLayout.place(viewport: Dp, vertical: Boolean, editing: Boolean, size: (FlowAgent, Dp) -> DpSize): FlowDiagram {
    val gap = if (editing) 62.dp else 50.dp
    val spacing = 16.dp
    val lanes = indirect.values.maxOfOrNull { abs(it) } ?: 0
    val gutter = if (lanes == 0) 2.dp else 12.dp + 8.dp * lanes
    val available = viewport - gutter * 2
    val sizes = rows.flatten().associate { agent ->
        val width = if (agent.id in single) available else (available - spacing) / 2
        agent.id to size(agent, width.coerceIn(132.dp, 206.dp))
    }
    fun DpSize.across() = if (vertical) width else height
    fun DpSize.along() = if (vertical) height else width
    val spans = rows.map { row -> row.fold(spacing * row.lastIndex) { sum, agent -> sum + sizes.getValue(agent.id).across() } }
    val span = if (vertical) maxOf(viewport, spans.max() + gutter * 2) else spans.max() + maxOf(gutter, 40.dp) * 2
    val cards = mutableMapOf<String, FlowCard>()
    var depth = 40.dp
    for ((i, row) in rows.withIndex()) {
        var cross = (span - spans[i]) / 2
        val length = row.maxOf { sizes.getValue(it.id).along() }
        for (agent in row) {
            val card = sizes.getValue(agent.id)
            val position = if (vertical) DpOffset(cross, depth) else DpOffset(depth, cross)
            cards[agent.id] = FlowCard(position, card, length - card.along())
            cross += card.across() + spacing
        }
        depth += length + gap
    }
    val extent = depth - gap + 42.dp
    return FlowDiagram(if (vertical) DpSize(span, extent) else DpSize(maxOf(viewport, extent), span), cards)
}
