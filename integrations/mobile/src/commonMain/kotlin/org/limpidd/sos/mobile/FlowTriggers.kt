package org.limpidd.sos.mobile

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal sealed interface FlowTrigger {
    val satisfied: Boolean
    fun payload(): Record
}

private const val MAX_TRIGGER_LEVELS = 32

internal fun FlowTrigger.levels(): Int = if (this is TriggerGroup) 1 + (children.maxOfOrNull { it.levels() } ?: 0) else 0

internal data class TriggerCondition(
    val agentId: String, val event: String, val count: Int = 1,
    val name: String = "", val icon: String = "", val color: String = "", val received: Int = 0,
    override val satisfied: Boolean = false,
) : FlowTrigger {
    override fun payload() = obj("agentId" to agentId, "event" to event, "count" to count)
}

internal data class TriggerGroup(
    val op: String = "or", val children: List<FlowTrigger> = emptyList(), override val satisfied: Boolean = false,
) : FlowTrigger {
    override fun payload() = obj("op" to op, "children" to children.map { it.payload() })

    fun replace(index: Int, child: FlowTrigger) = copy(children = children.toMutableList().apply { set(index, child) })

    fun canGroup(index: Int, depth: Int) = (depth == 0 || children.size > 2) &&
        depth + 2 + maxOf(children[index].levels(), children[index + 1].levels()) <= MAX_TRIGGER_LEVELS

    fun group(index: Int): TriggerGroup {
        val pair = TriggerGroup(op, children.subList(index, index + 2))
        return copy(children = children.take(index) + pair + children.drop(index + 2))
    }

    fun ungroup(index: Int): TriggerGroup {
        val group = children[index] as TriggerGroup
        return copy(children = children.take(index) + group.children + children.drop(index + 1))
    }

    // Only the edited source changes. Removing it also lifts any stranded sibling.
    fun changePort(id: String, event: String?): TriggerGroup = copy(children = children.mapNotNull { child ->
        when (child) {
            is TriggerCondition -> if (child.agentId != id) child else event?.let { child.copy(event = it) }
            is TriggerGroup -> child.changePort(id, event).let { group -> group.children.singleOrNull() ?: group }
        }
    })
}

internal fun Record.triggerGroup(): TriggerGroup {
    val op = str("op")
    require(op == "and" || op == "or") { "Invalid trigger operator." }
    val children = getValue("children").jsonArray.map { element ->
        val node = element.jsonObject
        if ("op" in node) node.triggerGroup().also {
            require(it.children.size >= 2) { "Incomplete trigger group." }
        } else {
            val event = node.str("event")
            val count = node.int("count") ?: 0
            require(count > 0 && event in listOf("success", "failure", "finished")) { "Invalid trigger condition." }
            TriggerCondition(node.str("agentId"), event, count, node.str("name"), node.str("icon"), node.str("color"),
                node.int("received") ?: 0, node.flag("satisfied"))
        }
    }
    return TriggerGroup(op, children, flag("satisfied"))
}

internal data class FlowBatch(
    val flowId: String, val agentId: String, val agentName: String, val version: Long, val provider: String,
    val taskId: String, val runIds: List<String>, val trigger: TriggerGroup, val hint: String, val canTrigger: Boolean,
)
