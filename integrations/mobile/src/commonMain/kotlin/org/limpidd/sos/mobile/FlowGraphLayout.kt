package org.limpidd.sos.mobile

internal data class FlowOutput(val source: String, val event: String, val conditionId: String = "")
internal data class FlowLink(val output: FlowOutput, val target: String)

internal fun FlowAgent.accepts(source: FlowAgent) = !input && (!humanValidation || !source.input && !source.humanValidation && !source.switchNode)

private val agentVerdicts = mapOf("success" to "Success", "failure" to "Failure", "finished" to "Either")
private val humanVerdicts = mapOf("success" to "Approved", "failure" to "Rejected", "finished" to "Either")
internal fun verdictLabels(humanValidation: Boolean) = if (humanValidation) humanVerdicts else agentVerdicts
internal fun FlowAgent.outputLabel(output: FlowOutput): String {
    if (input) return "Output"
    if (!switchNode) return verdictLabels(humanValidation)[output.event] ?: output.event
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
        val ids = agents.filterNot { it.humanValidation }.map { it.id }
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
        // Keep siblings aligned with the previous row's ports, Success left of Failure.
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
