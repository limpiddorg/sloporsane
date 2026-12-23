package org.limpidd.sos.mobile

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.delay
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class DiscussionNode(record: Record) {
    val id = record.str("id")
    val name = record.str("name")
    val dependencies = record.words("dependsOn")
    val status = record.str("status")
    val statusLabel = status.replaceFirstChar { it.uppercase() }
    val preview = record.str("preview")
    val job = record.obj("job").takeIf { it.str("id").isNotBlank() }

    fun description(nodes: Map<String, DiscussionNode>) = buildList {
        add(if (job == null) name else "Read $name")
        if (dependencies.isNotEmpty()) add("Depends on " + dependencies.joinToString { nodes[it]?.name ?: it })
        if (preview.isNotBlank()) add(preview)
    }.joinToString(" · ")
}

internal data class DiscussionFlow(val turn: String, val summary: Record) {
    val id = summary.str("id")
    val nodes = summary.items("nodes").map(::DiscussionNode).associateBy { it.id }
    val running = summary.flag("running")
    val status = summary.str("status")
    private val blocked = nodes.values.filter { it.status == "blocked" }.joinToString { it.name }

    fun metrics(elapsed: Long): String {
        val jobs = "${summary.int("completed") ?: 0}/${nodes.size} " + if (nodes.size == 1) "job" else "jobs"
        val time = duration((summary.long("duration_ms") ?: 0L) + if (running) elapsed else 0L)
        val state = when (status) {
            "paused" -> if (blocked.isEmpty()) " • Paused" else " • Paused at $blocked"
            "error" -> " • Error"
            "cancelled" -> " • Cancelled"
            else -> ""
        }
        return "• ${summary.str("name")} • $jobs • $time$state"
    }

    // Only the graph's topology is shared with permanent flows. Jobs remain turn-scoped subsessions.
    fun graph(): Flow {
        val agents = nodes.values.map { node ->
            FlowAgent(node.id, node.name, rules = node.dependencies.filter { it in nodes }.map { FlowRule(it) })
        }
        return Flow(id, summary.str("name"), listOf(agents), graph = true)
    }
}

internal fun discussionFlows(rows: List<TimelineRow>, latest: Boolean = true): Map<String, List<DiscussionFlow>> {
    val flows = mutableMapOf<String, MutableList<DiscussionFlow>>()
    forEachSubsessionTurn(rows) { turn, summary ->
        for (record in summary.items("flows")) {
            val target = turn.drawerTarget(record.str("after"), latest && record.flag("running")) ?: continue
            flows.getOrPut(target) { mutableListOf() }.add(DiscussionFlow(summary.str("turn"), record))
        }
    }
    return flows
}

internal class DiscussionFlowDrawer(val flow: DiscussionFlow, val received: TimeMark, val expanded: MutableState<Boolean>,
                                    val selected: MutableState<String?>, val scroll: ScrollState, val vertical: MutableState<Boolean>)

internal class TurnDrawers(private val groups: Map<String, SubsessionGroup>,
                           private val flows: Map<String, List<DiscussionFlowDrawer>>) {
    fun runningAfter(key: String?) = groups[key]?.summary?.flag("running") == true || flows[key].orEmpty().any { it.flow.running }

    fun reader(turn: String, id: String): Pair<Record, TimeMark>? {
        for (group in groups.values) if (group.summary.str("turn") == turn) {
            group.summary.items("items").firstOrNull { it.str("id") == id }?.let { return it to group.received }
        }
        for (drawers in flows.values) for (drawer in drawers) if (drawer.flow.turn == turn) {
            for (node in drawer.flow.nodes.values) {
                val job = node.job ?: continue
                if (job.str("id") == id) return job to drawer.received
            }
        }
        return null
    }

    @Composable
    fun After(row: TimelineRow, read: (Pair<String, String>) -> Unit) {
        groups[row.key]?.let { SubsessionDrawer(row.mode, it, read) }
        for (drawer in flows[row.key].orEmpty()) key(drawer.flow.id) { FlowDrawer(row.mode, drawer, read) }
    }
}

@Composable
internal fun rememberTurnDrawers(rows: List<TimelineRow>, latest: Boolean = true): TurnDrawers {
    val groups = rememberSubsessions(rows, latest)
    val flows = remember(rows, latest) { discussionFlows(rows, latest) }
    // Key by identity rather than anchor: a live graph changes lazy rows as the parent works.
    val drawers = flows.mapValues { (_, entries) ->
        entries.map { flow -> key(flow.turn, flow.id) {
            DiscussionFlowDrawer(flow, remember(flow) { TimeSource.Monotonic.markNow() },
                rememberSaveable { mutableStateOf(false) }, rememberSaveable { mutableStateOf<String?>(null) },
                rememberScrollState(), rememberSaveable { mutableStateOf(false) })
        } }
    }
    return TurnDrawers(groups, drawers)
}

@Composable
private fun FlowDrawer(mode: String, drawer: DiscussionFlowDrawer, read: (Pair<String, String>) -> Unit) {
    val flow = drawer.flow
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    var expanded by drawer.expanded
    TimelineHeader(mode, flow.running, expanded, color, { expanded = !expanded }) {
        Muted("Flow")
        if (flow.running) LoadingBuoy(color)
        val elapsed by produceState(drawer.received.elapsedNow().inWholeMilliseconds, drawer.received) {
            while (flow.running) {
                value = drawer.received.elapsedNow().inWholeMilliseconds
                delay(1000)
            }
        }
        Muted(flow.metrics(elapsed))
    }
    if (!expanded) return
    val graph = remember(flow) { flow.graph() }
    FlowGraphViewport(flow.id, drawer.vertical) { vertical ->
        FlowGraph(graph, emptyList(), drawer.selected.value, onSelect = { id ->
            val job = flow.nodes.getValue(id).job
            if (job != null) {
                drawer.selected.value = id
                read(flow.turn to job.str("id"))
            }
        }, discussionNodes = flow.nodes, vertical = vertical, scroll = drawer.scroll)
    }
}
