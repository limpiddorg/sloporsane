package org.limpidd.sos.mobile

private const val LogbookPageSize = 50

internal data class NavigatorNote(val id: String, val text: String)
internal data class NavigatorTurn(val anchor: String, val revision: Int)
internal data class NavigatorExchangeMessage(val navigatorId: String, val text: String)
internal data class NavigatorExchange(
    val navigatorId: String, val sessionId: String, val messages: List<NavigatorExchangeMessage>,
)

internal data class NavigatorConversation(
    val sessionId: String, val title: String = "", val source: String = "", val updatedAt: Long = 0,
    val launchedAt: Long? = null,
    val running: Boolean = false, val waitingFor: String = "", val sessionIds: List<String> = emptyList(),
    val objective: String = "", val status: String = "",
    val navigationSessionId: String = "", val navigationRunning: Boolean = false, val navigationWaitingFor: String = "",
    val navigationTurns: List<NavigatorTurn> = emptyList(), val turns: List<NavigatorTurn> = emptyList(),
    val memories: List<NavigatorNote> = emptyList(), val exchanges: List<NavigatorExchange> = emptyList(),
    val pauseReason: String = "",
) {
    val displayTitle get() = title.ifBlank { objective.ifBlank { sessionId } }
    val completed get() = status == "completed"
    val awaitingInput get() = pauseReason == "validation" || status == "waiting" ||
        waitingFor.isNotBlank() || navigationWaitingFor.isNotBlank()

    // A worker can still be running while blocked on a human response.
    fun voyageStatus(waiting: Boolean = false) = when {
        completed -> "completed"
        waiting || awaitingInput -> "paused"
        status == "running" || status.isEmpty() && (running || navigationRunning) -> "running"
        else -> "paused"
    }
}

internal data class NavigatorListener(
    val id: String, val kind: String, val name: String, val text: String, val addedBy: String,
    val minutes: Int? = null, val sourceSessionId: String = "", val targetSessionId: String = "",
)

internal data class NavigatorFlow(
    val id: String, val name: String, val navigatorId: String = "", val humanValidationCount: Int = 0,
    val definition: Record? = null,
)

internal data class NavigatorRevision(
    val revision: Int, val at: Long, val summary: String, val name: String, val prompt: String,
    val conavigatorIds: List<String>, val listeners: List<NavigatorListener>, val flows: List<NavigatorFlow>,
)

internal data class NavigatorLogEntry(
    val id: String, val at: Long, val source: String, val action: String, val text: String,
    val sessionId: String = "", val voyageId: String = "", val routingId: String = "",
    val triggerId: String = "", val parentId: String = "",
)

internal data class Navigator(
    val id: String, val name: String, val prompt: String = "", val revision: Int = 0,
    val conavigatorIds: List<String> = emptyList(), val flowIds: List<String> = emptyList(),
    val listeners: List<NavigatorListener> = emptyList(), val memories: List<NavigatorNote> = emptyList(),
    val voyages: List<NavigatorConversation> = emptyList(), val sessions: List<NavigatorConversation> = emptyList(),
    val logbook: List<NavigatorLogEntry> = emptyList(), val logbookEnd: Boolean? = null,
    val revisions: List<NavigatorRevision> = emptyList(),
    val deleted: Boolean = false,
) {
    val hasOlder get() = !(logbookEnd ?: (logbook.size < LogbookPageSize))

    fun hasWorkingVoyage(waiting: Set<String>) = voyages.any {
        it.voyageStatus(it.sessionId in waiting) == "running"
    }

    fun recentSession(now: Long): NavigatorConversation? = sessions.maxByOrNull { it.updatedAt }
        ?.takeIf { it.updatedAt >= now - 10 * 60_000 }
}

internal data class NavigatorCatalog(
    val navigators: List<Navigator> = emptyList(), val flows: List<NavigatorFlow> = emptyList(),
) {
    // Older session listings can omit the voyage flag, particularly for Navigation journals.
    val conversationIds: Set<String> = buildSet {
        for (nav in navigators) {
            for (session in nav.sessions) add(session.sessionId)
            for (voyage in nav.voyages) {
                add(voyage.sessionId)
                if (voyage.navigationSessionId.isNotBlank()) add(voyage.navigationSessionId)
            }
        }
    }

    companion object {
        fun parse(state: Record) = NavigatorCatalog(state.items("navigators").map { it.navigator() }, state.navigatorFlows())
    }

    fun merge(incoming: NavigatorCatalog, navigatorId: String = "", before: String = ""): NavigatorCatalog {
        val cached = navigators.associateBy { it.id }
        return incoming.copy(navigators = incoming.navigators.map { nav ->
            val old = cached[nav.id]
            val end = nav.logbook.size < LogbookPageSize
            if (before.isNotEmpty() && nav.id == navigatorId) {
                // A late or repeated page must not append to a different cursor.
                if (old == null || old.logbook.lastOrNull()?.id != before)
                    return@map nav.copy(logbook = old?.logbook.orEmpty(), logbookEnd = old?.logbookEnd)
                return@map nav.copy(logbook = old.logbook + nav.logbook, logbookEnd = end)
            }
            // Preserve paged history only when the live snapshot overlaps it in insertion order.
            if (end || old?.logbookEnd == null) return@map nav
            val overlap = old.logbook.indexOfFirst { it.id == nav.logbook.last().id }
            if (overlap < 0) nav else nav.copy(logbook = nav.logbook + old.logbook.drop(overlap + 1), logbookEnd = old.logbookEnd)
        })
    }
}

private fun Record.navigatorNotes() = items("memories").map { NavigatorNote(it.str("id"), it.str("text")) }
private fun Record.navigatorTurns(key: String) = items(key).map { NavigatorTurn(it.str("anchor"), it.int("revision") ?: 0) }
private fun Record.navigatorFlows() = items("flows").map {
    NavigatorFlow(it.str("id"), it.str("name"), it.str("navigatorId"), it.int("humanValidationCount") ?: 0,
        it["definition"] as? Record)
}
private fun Record.navigatorListeners() = items("listeners").map {
    NavigatorListener(it.str("id"), it.str("kind"), it.str("name"), it.str("text"), it.str("addedBy"),
        it.int("minutes"), it.str("sourceSessionId"), it.str("targetSessionId"))
}

private fun Record.navigatorConversation() = NavigatorConversation(
    str("sessionId"), str("title"), str("source"), long("updatedAt") ?: 0, long("launchedAt"),
    flag("running"), str("waitingFor"), words("sessionIds"), str("objective"), str("status"),
    str("navigationSessionId"), flag("navigationRunning"), str("navigationWaitingFor"),
    navigatorTurns("navigationTurns"), navigatorTurns("turns"), navigatorNotes(),
    exchanges = items("exchanges").map { exchange ->
        NavigatorExchange(exchange.str("navigatorId"), exchange.str("sessionId"), exchange.items("messages").map {
            NavigatorExchangeMessage(it.str("navigatorId"), it.str("text"))
        })
    },
    pauseReason = str("pauseReason"),
)

private fun Record.navigator() = Navigator(
    str("id"), str("name"), str("prompt"), int("revision") ?: 0, words("conavigatorIds"), words("flowIds"),
    navigatorListeners(), navigatorNotes(),
    voyages = items("voyages").map { it.navigatorConversation() },
    sessions = items("sessions").map { it.navigatorConversation() },
    logbook = items("logbook").map {
        NavigatorLogEntry(it.str("id"), it.long("at") ?: 0, it.str("source"), it.str("action"), it.str("text"),
            it.str("sessionId"), it.str("voyageId"), it.str("routingId"), it.str("triggerId"), it.str("parentId"))
    },
    revisions = items("revisions").map {
        NavigatorRevision(it.int("revision") ?: 0, it.long("at") ?: 0, it.str("summary"), it.str("name"), it.str("prompt"),
            it.words("conavigatorIds"), it.navigatorListeners(), it.navigatorFlows())
    },
    deleted = flag("deleted"),
)
