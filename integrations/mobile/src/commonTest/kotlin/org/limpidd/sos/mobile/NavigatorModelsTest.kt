package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavigatorModelsTest {
    @Test
    fun voyageStatusKeepsWaitingWorkersPausedAndNeverInfersCompletionFromIdleness() {
        val voyages = listOf(
            obj("sessionId" to "work", "status" to "running", "running" to true),
            obj("sessionId" to "question", "status" to "paused", "running" to true, "waitingFor" to "question"),
            obj("sessionId" to "validation", "status" to "paused", "pauseReason" to "validation"),
            obj("sessionId" to "interrupted", "status" to "paused", "pauseReason" to "interrupted"),
            obj("sessionId" to "legacy", "status" to "stopped"),
            obj("sessionId" to "done", "status" to "completed"))
        val catalog = NavigatorCatalog.parse(obj("navigators" to listOf(obj("id" to "n", "voyages" to voyages))))
        val navigator = catalog.navigators.single()
        val chats = navigator.voyages
        assertTrue(navigator.hasWorkingVoyage(emptySet()))
        assertFalse(navigator.hasWorkingVoyage(setOf("work")))
        assertEquals(listOf("running", "paused", "paused", "paused", "paused", "completed"), chats.map { it.voyageStatus() })
        assertEquals("paused", chats.first().voyageStatus(waiting = true))
        assertEquals(listOf("question", "validation"), chats.filter { it.awaitingInput }.map { it.sessionId })
        assertEquals("done", chats.single { it.completed }.sessionId)
    }

    @Test
    fun catalogKeepsPublicConversationsAndHistoricalRevisionsSeparate() {
        val at = 1_800_000_000_000L
        val definition = obj("name" to "Original", "stages" to emptyList<Record>())
        val revision = obj("revision" to 1, "at" to at, "name" to "Original", "prompt" to "Check",
            "listeners" to listOf(obj("kind" to "interval", "minutes" to 30, "addedBy" to "You")),
            "flows" to listOf(obj("id" to "owned", "navigatorId" to "n", "definition" to definition)))
        val voyage = obj("sessionId" to "v", "objective" to "Review", "sessionIds" to listOf("s"),
            "status" to "waiting", "running" to true, "waitingFor" to "question", "navigationSessionId" to "legacy",
            "turns" to listOf(obj("anchor" to "a", "revision" to 2)),
            "navigationTurns" to listOf(obj("anchor" to "a", "revision" to 1)),
            "memories" to listOf(obj("id" to "local", "text" to "Voyage only")),
            "exchanges" to listOf(obj("navigatorId" to "peer", "sessionId" to "other",
                "messages" to listOf(obj("navigatorId" to "peer", "text" to "Shared")))))
        val navigator = obj("id" to "n", "name" to "Reviewer", "prompt" to "Assess", "revision" to 2,
            "conavigatorIds" to listOf("peer"), "flowIds" to listOf("linked"),
            "memories" to listOf(obj("id" to "global", "text" to "Across voyages")),
            "sessions" to listOf(obj("sessionId" to "s", "updatedAt" to at)), "voyages" to listOf(voyage),
            "routing" to listOf(obj("sessionId" to "private")), "revisions" to listOf(revision),
            "logbook" to listOf(obj("id" to "event", "at" to at, "source" to "You", "action" to "Created voyage",
                "text" to "Review", "sessionId" to "s", "voyageId" to "v", "routingId" to "group")))
        val catalog = NavigatorCatalog.parse(obj("navigators" to listOf(navigator), "flows" to listOf(
            obj("id" to "linked", "name" to "User"),
            obj("id" to "owned", "name" to "Current", "navigatorId" to "n", "humanValidationCount" to 2))))

        val nav = catalog.navigators.single()
        assertEquals(setOf("s", "v", "legacy"), catalog.conversationIds)
        val unmarked = catalog.conversationIds.map { obj("id" to it, "pinned" to true) }
        val index = ConversationIndex(unmarked + listOf(obj("id" to "ordinary")), catalog.conversationIds)
        assertEquals(listOf("ordinary"), index.sessions.map { it.str("id") })
        assertTrue(index.pins.isEmpty())
        assertEquals(listOf(NavigatorFlow("linked", "User"), NavigatorFlow("owned", "Current", "n", 2)), catalog.flows)
        assertEquals(listOf("linked"), nav.flowIds)
        assertEquals(listOf("peer"), nav.conavigatorIds)
        assertEquals(NavigatorConversation("s", updatedAt = at), nav.sessions.single())
        assertEquals("Across voyages", nav.memories.single().text)
        val work = nav.voyages.single()
        assertEquals("Review", work.displayTitle)
        assertEquals(listOf("s"), work.sessionIds)
        assertTrue(work.running)
        assertEquals("question", work.waitingFor)
        assertEquals("legacy", work.navigationSessionId)
        assertEquals(NavigatorTurn("a", 1), work.navigationTurns.single())
        assertEquals(NavigatorTurn("a", 2), work.turns.single())
        assertEquals("Voyage only", work.memories.single().text)
        assertEquals(NavigatorExchangeMessage("peer", "Shared"), work.exchanges.single().messages.single())
        assertEquals(NavigatorLogEntry("event", at, "You", "Created voyage", "Review", "s", "v", "group"), nav.logbook.single())
        assertEquals(nav.logbook, nav.filteredLogbook("You", "s"))
        assertEquals(nav.logbook, nav.filteredLogbook("", "v"))
        assertTrue(nav.filteredLogbook("Session", "v").isEmpty())
        assertTrue(nav.filteredLogbook("", "group").isEmpty())
        assertTrue(nav.filteredLogbook("", "private").isEmpty())
        val saved = nav.revisions.single()
        assertEquals(at, saved.at)
        assertEquals(30, saved.listeners.single().minutes)
        assertEquals("n", saved.flows.single().navigatorId)
        assertEquals(definition, saved.flows.single().definition)
    }

    @Test
    fun voyageLaunchOrderAndUnknownTimesSurviveActivityAndReload() {
        val at = 1_800_000_000_000L
        fun catalog(updated: Long): NavigatorCatalog {
            val voyages = listOf(
                obj("sessionId" to "new", "launchedAt" to at, "updatedAt" to at),
                obj("sessionId" to "old", "launchedAt" to at - 1, "updatedAt" to updated),
                obj("sessionId" to "legacy", "updatedAt" to updated))
            return NavigatorCatalog.parse(obj("navigators" to listOf(obj("id" to "n", "voyages" to voyages))))
        }
        val initial = catalog(at - 1)
        val refreshed = initial.merge(catalog(at + 1))
        for (snapshot in listOf(initial, refreshed, catalog(at + 1))) {
            val voyages = snapshot.navigators.single().voyages
            assertEquals(listOf("new", "old", "legacy"), voyages.map { it.sessionId })
            assertEquals(listOf(at, at - 1, null), voyages.map { it.launchedAt })
        }
        assertEquals(at + 1, refreshed.navigators.single().voyages[1].updatedAt)
    }

    @Test
    fun shortcutUsesLatestSessionThroughExactlyTenMinutes() {
        val now = 1_800_000_000_000L
        val latest = NavigatorConversation("a", title = "Title", objective = "Objective", updatedAt = now - 600_000)
        val older = NavigatorConversation("b", updatedAt = latest.updatedAt - 1)
        val nav = Navigator("n", "Navigator", sessions = listOf(older, latest),
            voyages = listOf(NavigatorConversation("v", updatedAt = now)))
        assertEquals("Title", nav.recentSession(now)?.displayTitle)
        assertNull(nav.recentSession(now + 1))
        assertEquals("b", older.displayTitle)
    }

    @Test
    fun olderPagesSurviveContiguousRefreshButNotGapsOrRepeatedCursors() {
        val history = List(60) { obj("id" to "entry-$it", "at" to 10L) }
        fun page(entries: List<Record>) = NavigatorCatalog.parse(obj("navigators" to listOf(
            obj("id" to "marketing", "logbook" to entries)), "flows" to emptyList<Record>()))
        val cursor = "entry-50"
        val first = page(history.subList(1, 51))
        assertTrue(first.navigators.single().hasOlder)
        val older = page(history.drop(51))
        val loaded = first.merge(older, "marketing", cursor)
        val refreshed = loaded.merge(page(history.take(50)))
        assertEquals(history.map { it.str("id") }, refreshed.navigators.single().logbook.map { it.id })
        assertFalse(refreshed.navigators.single().hasOlder)
        assertEquals(refreshed, refreshed.merge(older, "marketing", cursor))
        val replacement = page(List(50) { obj("id" to "new-$it") })
        assertEquals(replacement, refreshed.merge(replacement))
        val exhausted = first.merge(page(emptyList()), "marketing", cursor)
        assertEquals(first.navigators.single().logbook, exhausted.navigators.single().logbook)
        assertFalse(exhausted.navigators.single().hasOlder)
    }
}
