package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val snapshotJson = Json { prettyPrint = true }

// Decode the frozen definition using the normal flow parser, never the live flow with the same ID.
private fun Record.snapshotGraph(): Flow? = runCatching {
    val graph = obj("flows" to listOf(this), "tasks" to emptyList<Unit>(), "runs" to emptyList<Unit>(),
        "queues" to emptyList<Unit>()).flowState().flows.single()
    val agents = graph.stages.flatten()
    val outputs = agents.flatMap { it.outputs }.toSet()
    graph.takeIf { agents.isNotEmpty() && agents.distinctBy { it.id }.size == agents.size &&
        FlowGraphLayout(agents).links.all { it.output in outputs } }
}.getOrNull()

@Composable
private fun RevisionSnapshot(saved: CrewmateRevision, flowId: String) {
    Text(saved.name, style = MaterialTheme.typography.titleMedium)
    Text("Read-only snapshot. Viewing it does not restore permissions or run a flow.", color = Coral)
    if (saved.flows.isEmpty()) Muted("No flows saved with this revision.")
    for (flow in saved.flows) key(flow.id) {
        val definition = flow.definition
        val version = definition?.long("version")?.let { " · Version $it" }.orEmpty()
        Folding(flow.name + version, initial = flow.id == flowId || saved.flows.size == 1) {
            if (definition == null) Muted("Saved definition unavailable.") else {
                val graph = remember(definition) { definition.snapshotGraph() }
                if (graph != null) FlowGraphViewport(graph.id) { vertical ->
                    FlowGraph(graph, emptyList(), null, {}, enabled = false, vertical = vertical)
                }
                Folding("Saved definition") {
                    CodeBlock(remember(definition) { snapshotJson.encodeToString(JsonObject.serializer(), definition) }, "JSON", plain = true)
                }
            }
        }
    }
    Muted("Description")
    Text(saved.prompt)
    Muted("Co-Crewmates")
    Text(saved.cocrewmateIds.joinToString().ifEmpty { "None" })
    Muted("Listeners")
    if (saved.listeners.isEmpty()) Text("None")
    for (listener in saved.listeners) {
        val event = when (listener.kind) {
            "interval" -> "Every ${listener.minutes} minute" + if (listener.minutes == 1) "" else "s"
            "dive" -> "Dive ends"
            "webhook" -> "Webhook"
            else -> listener.kind
        }
        Text("${listener.name} · $event · ${listener.addedBy}")
        Muted("${listener.sourceSessionId.ifEmpty { listener.id }} → ${listener.targetSessionId.ifEmpty { "New dive" }}")
        Text(listener.text)
    }
}

private fun CrewmateRevision.changedFields(previous: CrewmateRevision?) = buildList {
    if (name != previous?.name) add("Name")
    if (prompt != previous?.prompt) add("Description")
    if (cocrewmateIds != previous?.cocrewmateIds) add("Co-Crewmates")
    if (listeners != previous?.listeners) add("Listeners")
    if (flows != previous?.flows) add("Flows")
}

@Composable
private fun RevisionUsage(crewmate: Crewmate, number: Int, enabled: Boolean, open: (String) -> Unit) {
    @Composable fun Usage(title: String, kind: String, id: String, turns: List<CrewmateTurn>) {
        if (id.isEmpty()) return
        val numbers = turns.mapIndexedNotNull { index, turn -> if (turn.revision == number) index + 1 else null }
        if (numbers.isNotEmpty()) CrewmateLink("$title · $kind · Turns ${numbers.joinToString()}", enabled) { open(id) }
    }
    Text("Used by", style = MaterialTheme.typography.titleMedium)
    for (session in crewmate.sessions) Usage(session.displayTitle, "Session", session.sessionId, session.turns)
    for (dive in crewmate.dives) {
        Usage(dive.displayTitle, "Dive", dive.sessionId, dive.turns)
        Usage(dive.displayTitle, "Navigation", dive.navigationSessionId, dive.navigationTurns)
    }
    if ((crewmate.sessions + crewmate.dives).none { item ->
        (item.turns + item.navigationTurns).any { it.revision == number }
    }) Muted("No turns recorded for this revision.")
}

@Composable
internal fun CrewmateHistory(crewmate: Crewmate, enabled: Boolean, open: (String) -> Unit) {
    var selected by remember(crewmate.id) { mutableIntStateOf(crewmate.revision) }
    var snapshot by remember(crewmate.id) { mutableStateOf<CrewmateRevision?>(null) }
    var flowId by remember { mutableStateOf("") }
    fun inspect(item: CrewmateRevision, id: String = "") { snapshot = item; flowId = id }
    val frozen = snapshot
    PlatformBack(frozen != null) { snapshot = null }
    if (frozen != null) {
        ScreenColumn {
            CrewmateLink("Back to history") { snapshot = null }
            Section("Revision ${frozen.revision}")
            RevisionSnapshot(frozen, flowId)
        }
        return
    }
    val revisions = crewmate.revisions
    val index = revisions.indexOfFirst { it.revision == selected }
    val current = revisions.getOrNull(index)
    val previous = revisions.getOrNull(index - 1)
    ScreenColumn {
        if (current == null) {
            Muted("No saved revision available.")
            return@ScreenColumn
        }
        Muted("${crewmate.name} / ${crewmate.id} · Each turn keeps the revision it used.")
        val choices = revisions.asReversed().associate {
            val date = crewmateDate(it.at)
            val label = if (it.revision == crewmate.revision) " · Current" else ""
            it.revision.toString() to "Revision ${it.revision}$label\n${it.summary} · ${date.day} ${date.time}"
        }
        CrewmateSelect("Saved revisions", selected.toString(), choices) { selected = it.toInt() }
        val from = previous?.let { "Revision ${it.revision} → " }.orEmpty()
        Text("${from}Revision ${current.revision}", style = MaterialTheme.typography.titleMedium)
        val changes = current.changedFields(previous)
        if (changes.isNotEmpty()) Muted("Changed: ${changes.joinToString()}")
        if (previous != null) for (flow in previous.flows) {
            if (current.flows.none { it.id == flow.id }) CrewmateLink("Removed · ${flow.name} · View saved flow") { inspect(previous, flow.id) }
        }
        for (flow in current.flows) SecondaryButton(flow.name, true, ChatIcon.Flows) { inspect(current, flow.id) }
        FlowActions {
            if (previous != null) SecondaryButton("View revision ${previous.revision}", true) { inspect(previous) }
            SecondaryButton("View revision ${current.revision}", true) { inspect(current) }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        RevisionUsage(crewmate, selected, enabled, open)
    }
}
