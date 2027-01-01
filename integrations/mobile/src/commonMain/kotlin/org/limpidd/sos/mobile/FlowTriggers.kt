package org.limpidd.sos.mobile

import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.uuid.Uuid

internal sealed interface FlowTrigger {
    val satisfied: Boolean
    val skipped: Boolean get() = false
    fun payload(): Record
}

private const val MAX_TRIGGER_LEVELS = 32

internal fun FlowTrigger.levels(): Int = if (this is TriggerGroup) 1 + (children.maxOfOrNull { it.levels() } ?: 0) else 0

internal sealed interface TriggerLeaf : FlowTrigger

internal data class TriggerCondition(
    val agentId: String, val event: String, val count: Int = 1,
    val name: String = "", val icon: String = "", val color: String = "", val received: Int = 0,
    override val satisfied: Boolean = false,
    val humanValidation: Boolean = false,
    val conditionId: String = "", val conditionName: String = "", override val skipped: Boolean = false,
    val crewmateCheck: Boolean = false,
) : TriggerLeaf {
    override fun payload() = obj("agentId" to agentId, "event" to event, "count" to count).withCondition(conditionId)
}

internal fun FlowRule.triggerCondition() = TriggerCondition(agentId, event, conditionId = conditionId)

internal data class TriggerTimer(
    val timerId: String, val durationSeconds: Int = 60,
    val deadline: TimeMark? = null, override val satisfied: Boolean = false,
) : TriggerLeaf {
    init { require(timerId.isNotBlank() && durationSeconds > 0) { "Invalid trigger timer." } }
    override fun payload() = obj("timerId" to timerId, "durationSeconds" to durationSeconds)

    val label get() = when {
        durationSeconds == 3600 -> "1 hour"
        durationSeconds % 3600 == 0 -> "${durationSeconds / 3600} hr"
        durationSeconds % 60 == 0 -> "${durationSeconds / 60} min"
        durationSeconds < 60 -> "$durationSeconds sec"
        else -> countdownLabel(durationSeconds * 1000L)
    }

    fun remainingMs(): Long = if (deadline == null || satisfied) 0 else
        (-deadline.elapsedNow()).inWholeMilliseconds.coerceIn(0, durationSeconds * 1000L)
}

internal fun countdownLabel(ms: Long): String {
    val seconds = (ms + 999) / 1000
    fun two(value: Long) = value.toString().padStart(2, '0')
    val hours = if (seconds >= 3600) "${two(seconds / 3600)}:" else ""
    return "$hours${two(seconds / 60 % 60)}:${two(seconds % 60)}"
}

internal data class TriggerGroup(
    val op: String = "or", val children: List<FlowTrigger> = emptyList(), override val satisfied: Boolean = false,
    override val skipped: Boolean = false,
) : FlowTrigger {
    override fun payload() = obj("op" to op, "children" to children.map { it.payload() })

    fun replace(index: Int, child: FlowTrigger) = copy(children = children.toMutableList().apply { set(index, child) })

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    fun addTimer() = copy(children = children + TriggerTimer(Uuid.random().toString()))

    fun addCondition(rule: FlowRule) = copy(children = children + rule.triggerCondition())

    val hasTimers: Boolean get() = children.any { it is TriggerTimer || it is TriggerGroup && it.hasTimers }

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

    // Both positions refer to the unchanged draft. Collapse a stranded sibling only
    // after insertion, so swapping two members never destroys their group.
    fun relocate(leaf: TriggerLeaf, target: TriggerSlot? = null): TriggerGroup {
        val result = buildList {
            for ((index, child) in children.withIndex()) {
                if (target?.group === this@TriggerGroup && index == target.index) add(leaf)
                if (child == leaf) continue
                if (child is TriggerGroup) {
                    val moved = child.relocate(leaf, target)
                    add(moved.children.singleOrNull() ?: moved)
                } else add(child)
            }
            if (target?.group === this@TriggerGroup && target.index == children.size) add(leaf)
        }
        return if (result.isEmpty()) TriggerGroup() else copy(children = result)
    }

    // Only the edited source changes. Removing it also lifts any stranded sibling.
    fun changePort(id: String, event: String?, conditionId: String? = null): TriggerGroup = copy(children = children.mapNotNull { child ->
        when (child) {
            is TriggerTimer -> child
            is TriggerCondition -> if (child.agentId != id || conditionId != null && child.conditionId != conditionId) child
                else event?.let { child.copy(event = it) }
            is TriggerGroup -> child.changePort(id, event, conditionId).let { group ->
                if (group.children.isEmpty()) null else group.children.singleOrNull() ?: group
            }
        }
    })
}

internal class TriggerSlot(val group: TriggerGroup, val index: Int, val depth: Int)

/** A gap on a bracket boundary can accept a row on either side of the bracket. */
internal class TriggerOrder(private val tree: TriggerGroup) {
    val rows = mutableListOf<TriggerLeaf>()
    private val gaps = mutableMapOf<Int, MutableList<TriggerSlot>>()

    init {
        fun visit(group: TriggerGroup, depth: Int) {
            for (index in 0..group.children.size) {
                gaps.getOrPut(rows.size) { mutableListOf() }.add(TriggerSlot(group, index, depth))
                when (val child = group.children.getOrNull(index)) {
                    is TriggerLeaf -> rows.add(child)
                    is TriggerGroup -> visit(child, depth + 1)
                    null -> Unit
                }
            }
        }
        visit(tree, 0)
    }

    val canRemove get() = rows.size > 1

    fun missingRules(rules: List<FlowRule>): List<FlowRule> {
        val ports = rows.filterIsInstance<TriggerCondition>().mapTo(mutableSetOf()) { it.agentId to it.conditionId }
        return rules.filter { it.event != "input" && (it.agentId to it.conditionId) !in ports }
    }

    fun move(leaf: TriggerLeaf, toRow: Int, depth: Int): TriggerGroup {
        val from = rows.indexOf(leaf)
        if (from < 0 || toRow !in rows.indices) return tree
        val gap = when {
            toRow < from -> toRow
            toRow > from -> toRow + 1
            else -> null
        }
        return place(leaf, gap, depth, nearerNext = toRow < from)
    }

    fun place(leaf: TriggerLeaf, gap: Int?, depth: Int, nearerNext: Boolean): TriggerGroup {
        val slots = if (gap != null) gaps.getValue(gap) else {
            // Sideways motion can change the depth at either edge of the original row.
            val from = rows.indexOf(leaf)
            val before = gaps.getValue(from)
            if (before.last().depth == depth) return tree
            before + gaps.getValue(from + 1)
        }
        // Adjacent brackets share a gap and indent. Prefer the side closest to the pointer.
        val candidates = if (nearerNext) slots.asReversed() else slots
        return tree.relocate(leaf, candidates.minBy { abs(it.depth - depth) })
    }
}

internal fun Record.triggerGroup(received: TimeMark? = null, timerIds: MutableSet<String> = mutableSetOf()): TriggerGroup {
    val op = str("op")
    require(op == "and" || op == "or") { "Invalid trigger operator." }
    val children = getValue("children").jsonArray.map { element ->
        val node = element.jsonObject
        if ("timerId" in node || "durationSeconds" in node) {
            val id = node.str("timerId")
            val seconds = node.int("durationSeconds")
            require(node["timerId"]?.jsonPrimitive?.isString == true && timerIds.add(id) &&
                seconds != null && !node.getValue("durationSeconds").jsonPrimitive.isString && "count" !in node &&
                "agentId" !in node && "event" !in node && "op" !in node && "children" !in node) { "Invalid trigger timer." }
            val deadline = received?.let {
                // The device clock may be far from the daemon's. Anchor the interval once, not when Jobs opens.
                val remaining = requireNotNull(node.long("deadlineMs")) - requireNotNull(node.long("serverNowMs"))
                it + remaining.milliseconds
            }
            TriggerTimer(id, seconds, deadline, node.flag("satisfied"))
        } else if ("op" in node) node.triggerGroup(received, timerIds).also {
            require(it.children.size >= 2) { "Incomplete trigger group." }
        } else {
            val event = node.str("event")
            val count = node.int("count") ?: 0
            val conditionId = node.str("conditionId")
            require(count > 0 && if (event == "condition") conditionId.isNotBlank() && node.getValue("conditionId").jsonPrimitive.isString
                else conditionId.isEmpty() && event in listOf("success", "failure", "finished")) { "Invalid trigger condition." }
            TriggerCondition(node.str("agentId"), event, count, node.str("name"), node.str("icon"), node.str("color"),
                node.int("received") ?: 0, node.flag("satisfied"), node.flag("humanValidation"), conditionId,
                node.str("conditionName"), node.flag("skipped"), node.flag("crewmateCheck"))
        }
    }
    return TriggerGroup(op, children, flag("satisfied"), flag("skipped"))
}

internal data class FlowBatch(
    val flowId: String, val agentId: String, val agentName: String, val version: Long, val provider: String,
    val taskId: String, val runIds: List<String>, val trigger: TriggerGroup, val hint: String, val canTrigger: Boolean,
)
