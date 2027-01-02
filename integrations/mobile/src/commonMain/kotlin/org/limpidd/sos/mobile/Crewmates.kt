package org.limpidd.sos.mobile

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private const val LogbookPageSize = 50

internal data class CrewmateNote(val id: String, val text: String)
internal data class CrewmateTurn(val anchor: String, val revision: Int)
internal data class CrewmateExchangeMessage(val crewmateId: String, val text: String)
internal data class CrewmateExchange(
    val crewmateId: String, val sessionId: String, val messages: List<CrewmateExchangeMessage>,
    val peerName: String = "",
)

internal data class CrewmateConversation(
    val sessionId: String, val title: String = "", val source: String = "", val updatedAt: Long = 0,
    val launchedAt: Long? = null,
    val running: Boolean = false, val waitingFor: String = "", val sessionIds: List<String> = emptyList(),
    val objective: String = "", val status: String = "",
    val navigationSessionId: String = "", val navigationRunning: Boolean = false, val navigationWaitingFor: String = "",
    val navigationTurns: List<CrewmateTurn> = emptyList(), val turns: List<CrewmateTurn> = emptyList(),
    val memories: List<CrewmateNote> = emptyList(), val exchanges: List<CrewmateExchange> = emptyList(),
    val validationId: String = "",
) {
    val displayTitle get() = title.ifBlank { objective.ifBlank { sessionId } }
    val completed get() = status == "completed"
    val awaitingInput get() = validationId.isNotBlank() || status == "waiting" ||
        waitingFor.isNotBlank() || navigationWaitingFor.isNotBlank()

    // A worker can still be running while blocked on a human response.
    fun diveStatus(waiting: Boolean = false) = when {
        completed -> "completed"
        waiting || awaitingInput -> "paused"
        status == "running" || status.isEmpty() && (running || navigationRunning) -> "running"
        else -> "paused"
    }

    // A follow-up can be active without changing the completed objective.
    fun diveRunning(waiting: Boolean) = if (completed) running && !waiting && !awaitingInput else diveStatus(waiting) == "running"
}

internal data class CrewmateListener(
    val id: String, val kind: String, val name: String, val text: String, val addedBy: String,
    val minutes: Int? = null, val sourceSessionId: String = "", val targetSessionId: String = "",
)

internal data class CrewmateFlow(
    val id: String, val name: String, val crewmateId: String = "", val humanValidationCount: Int = 0,
    val definition: Record? = null,
)

internal data class CrewmateRevision(
    val revision: Int, val at: Long, val summary: String, val name: String, val prompt: String,
    val cocrewmateIds: List<String>, val listeners: List<CrewmateListener>, val flows: List<CrewmateFlow>,
)

internal data class CrewmateLogEntry(
    val id: String, val at: Long, val source: String, val action: String, val text: String,
    val sessionId: String = "", val diveId: String = "", val routingId: String = "",
    val triggerId: String = "", val parentId: String = "",
) {
    val displayAction get() = when (action) {
        "Created voyage" -> "Created dive"
        "Updated voyage" -> "Updated dive"
        else -> action
    }
}

internal data class Crewmate(
    val id: String, val name: String, val prompt: String = "", val revision: Int = 0,
    val cocrewmateIds: List<String> = emptyList(), val flowIds: List<String> = emptyList(),
    val listeners: List<CrewmateListener> = emptyList(), val memories: List<CrewmateNote> = emptyList(),
    val dives: List<CrewmateConversation> = emptyList(), val sessions: List<CrewmateConversation> = emptyList(),
    val logbook: List<CrewmateLogEntry> = emptyList(), val logbookEnd: Boolean? = null,
    val revisions: List<CrewmateRevision> = emptyList(),
    // Missing on older daemons. An empty set inherits all globally available tools.
    val disabledMcps: Set<String>? = null,
) {
    val hasOlder get() = !(logbookEnd ?: (logbook.size < LogbookPageSize))

    fun hasWorkingDive(waiting: Set<String>) = dives.any {
        it.diveRunning(it.sessionId in waiting)
    }

    fun recentSession(now: Long): CrewmateConversation? = sessions.maxByOrNull { it.updatedAt }
        ?.takeIf { it.updatedAt >= now - 10 * 60_000 }
}

internal data class CrewmateCatalog(
    val crewmates: List<Crewmate> = emptyList(), val flows: List<CrewmateFlow> = emptyList(),
) {
    // Older session listings can omit the dive flag, particularly for Navigation journals.
    val conversationIds: Set<String> = buildSet {
        for (crewmate in crewmates) {
            for (session in crewmate.sessions) add(session.sessionId)
            for (dive in crewmate.dives) {
                add(dive.sessionId)
                if (dive.navigationSessionId.isNotBlank()) add(dive.navigationSessionId)
            }
        }
    }

    companion object {
        fun parse(state: Record) = CrewmateCatalog(state.items(state.crewmatesKey)
            .filterNot { it.flag("deleted") }.map { it.crewmate().projectShares() },
            state.crewmateFlows())
    }

    fun merge(incoming: CrewmateCatalog, crewmateId: String = "", before: String = ""): CrewmateCatalog {
        val cached = crewmates.associateBy { it.id }
        return incoming.copy(crewmates = incoming.crewmates.map { crewmate ->
            val old = cached[crewmate.id]
            val end = crewmate.logbook.size < LogbookPageSize
            if (before.isNotEmpty() && crewmate.id == crewmateId) {
                // A late or repeated page must not append to a different cursor.
                if (old == null || old.logbook.lastOrNull()?.id != before)
                    return@map crewmate.withLogbook(old?.logbook.orEmpty(), old?.logbookEnd)
                return@map crewmate.withLogbook(old.logbook + crewmate.logbook, end)
            }
            // Preserve paged history only when the live snapshot overlaps it in insertion order.
            if (end || old?.logbookEnd == null) return@map crewmate
            val overlap = old.logbook.indexOfFirst { it.id == crewmate.logbook.last().id }
            if (overlap < 0) crewmate else crewmate.withLogbook(crewmate.logbook + old.logbook.drop(overlap + 1), old.logbookEnd)
        })
    }
}

private fun Crewmate.withLogbook(entries: List<CrewmateLogEntry>, end: Boolean?) =
    copy(logbook = entries, logbookEnd = end).projectShares()

private fun String.shareLabel(): String {
    val prefix = "Co-navigator: "
    if (!startsWith(prefix) || length == prefix.length) return this
    return "Co-Crewmate: " + removePrefix(prefix)
}

// A listener can have the same name as a share. The share receipt and launch can be on different pages.
private fun Crewmate.projectShares(): Crewmate {
    val receipts = logbook.filter {
        it.action == "Received message" && it.routingId.isNotBlank() && it.triggerId.isBlank() &&
            it.sessionId.isBlank() && it.diveId.isBlank() && it.source.shareLabel().startsWith("Co-Crewmate: ")
    }.associateBy { it.routingId }
    if (receipts.isEmpty()) return this
    val origins = mutableMapOf<String, String>()
    val entries = logbook.map { entry ->
        val receipt = receipts[entry.routingId] ?: return@map entry
        val source = entry.source.shareLabel()
        if (entry.triggerId.isNotBlank() || entry.sessionId.isNotBlank() || source != receipt.source.shareLabel()) return@map entry
        if (entry.action != "Received message") {
            if (entry.diveId.isBlank() || entry.parentId.isNotBlank() && entry.parentId != receipt.id) return@map entry
            if (entry.displayAction == "Created dive") origins[entry.diveId] = source
            else if (entry.displayAction != "Updated dive") return@map entry
        } else if (entry.diveId.isNotBlank()) return@map entry
        if (source == entry.source) entry else entry.copy(source = source)
    }
    return copy(logbook = entries, dives = dives.map { dive ->
        val source = origins[dive.sessionId]
        if (source != null && source != dive.source && source == dive.source.shareLabel()) dive.copy(source = source) else dive
    })
}

// Only translate protocol fields. Prompts, IDs, listener names and saved flow definitions are opaque.
internal fun Record.legacyCrewmateRequest(): Record {
    val command = kind.startsWith("crewmate.")
    if (!command && !(kind == "message.send" && "crewmateId" in this)) return this
    val request = toMutableMap()
    if (command) request["type"] = JsonPrimitive("navigator." + kind.removePrefix("crewmate."))
    request.remove("crewmateId")?.let { request["navigatorId"] = it }
    request.remove("crewmateSession")?.let { request["navigatorSession"] = it }
    request.remove("cocrewmateIds")?.let { request["conavigatorIds"] = it }
    if (kind == "crewmate.listen" && obj("listener").str("kind") == "dive") {
        request["listener"] = Record(obj("listener") + obj("kind" to "voyage"))
    }
    return Record(request)
}

internal val Record.crewmatesKey get() = if ("crewmates" in this) "crewmates" else "navigators"
internal fun Record.crewmateId() = str(if ("crewmateId" in this) "crewmateId" else "navigatorId")
private fun Record.cocrewmateIds() = words(if ("cocrewmateIds" in this) "cocrewmateIds" else "conavigatorIds")

private fun Record.crewmateNotes() = items("memories").map { CrewmateNote(it.str("id"), it.str("text")) }
private fun Record.crewmateTurns(key: String) = items(key).map { CrewmateTurn(it.str("anchor"), it.int("revision") ?: 0) }
private fun Record.crewmateFlows() = items("flows").map {
    CrewmateFlow(it.str("id"), it.str("name"), it.crewmateId(), it.int("humanValidationCount") ?: 0,
        it["definition"] as? Record)
}
private fun Record.crewmateListeners() = items("listeners").map {
    val kind = it.str("kind")
    CrewmateListener(it.str("id"), if (kind == "voyage") "dive" else kind, it.str("name"), it.str("text"), it.str("addedBy"),
        it.int("minutes"), it.str("sourceSessionId"), it.str("targetSessionId"))
}

private fun Record.crewmateConversation() = CrewmateConversation(
    str("sessionId"), str("title"), str("source"), long("updatedAt") ?: 0, long("launchedAt"),
    flag("running"), str("waitingFor"), words("sessionIds"), str("objective"), str("status"),
    str("navigationSessionId"), flag("navigationRunning"), str("navigationWaitingFor"),
    crewmateTurns("navigationTurns"), crewmateTurns("turns"), crewmateNotes(),
    exchanges = items("exchanges").map { exchange ->
        CrewmateExchange(exchange.crewmateId(), exchange.str("sessionId"), exchange.items("messages").map {
            CrewmateExchangeMessage(it.crewmateId(), it.str("text"))
        }, peerName = exchange.str("peerName"))
    },
    validationId = (get("validationId") as? JsonPrimitive)?.takeIf { it.isString && str("status") == "paused" }?.content.orEmpty(),
)

// Older daemons emit fixed labels alongside user-supplied listener names and messages.
private fun Record.crewmateSummary() = when (val summary = str("summary")) {
    "Created navigator" -> "Created crewmate"
    "Updated navigator" -> "Updated crewmate"
    "Deleted navigator" -> "Deleted crewmate"
    "Unlinked deleted conavigator" -> "Unlinked deleted Co-Crewmate"
    "Removed listeners for deleted voyage" -> "Removed listeners for deleted dive"
    else -> summary
}

private fun Record.crewmateLogEntry(): CrewmateLogEntry {
    val diveId = str(if ("diveId" in this) "diveId" else "voyageId")
    val source = str("source")
    val lifecycle = diveId.isNotBlank() && str("sessionId").isBlank() && str("routingId").isBlank() && str("triggerId").isBlank()
    val action = when (val action = str("action")) {
        "Awaiting validation", "Waiting for input", "Cancelled", "Failed", "Interrupted", "Stopped" -> if (lifecycle) "Paused" else action
        else -> action
    }
    val text = str("text")
    val label = when (action) {
        "Paused", "Running", "Completed" -> if (lifecycle) "" else text
        "Requested stop" -> if (text == "Voyage was not running") "Dive was not running" else text
        "Added memory", "Updated memory", "Deleted memory" -> when (text) {
            "Navigator memory" -> "Crewmate memory"
            "Voyage memory" -> "Dive memory"
            else -> text
        }
        else -> text
    }
    return CrewmateLogEntry(str("id"), long("at") ?: 0, if (lifecycle && source == "Voyage") "Dive" else source,
        action, label, str("sessionId"), diveId, str("routingId"), str("triggerId"), str("parentId"))
}

private fun Record.crewmate() = Crewmate(
    str("id"), str("name"), str("prompt"), int("revision") ?: 0, cocrewmateIds(), words("flowIds"),
    crewmateListeners(), crewmateNotes(),
    dives = items(if ("dives" in this) "dives" else "voyages").map { it.crewmateConversation() },
    sessions = items("sessions").map { it.crewmateConversation() },
    logbook = items("logbook").map { it.crewmateLogEntry() },
    disabledMcps = (this["disabledMcps"] as? JsonArray)?.takeIf { names ->
        names.all { it is JsonPrimitive && it.isString }
    }?.let { words("disabledMcps").toSet() },
    revisions = items("revisions").map {
        CrewmateRevision(it.int("revision") ?: 0, it.long("at") ?: 0, it.crewmateSummary(), it.str("name"), it.str("prompt"),
            it.cocrewmateIds(), it.crewmateListeners(), it.crewmateFlows())
    },
)
