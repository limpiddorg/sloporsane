package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrewmateModelsTest {
    @Test
    fun portalLinkUsesOnlyTheActivePairedProfilesHttpsOrigin() {
        val direct = Endpoint("Direct", "wss://worker.test/sos")
        val paired = direct.copy(portal = PortalAccount("https://portal.test:8443", "alice"))
        val state = MobileState(Endpoints(paired.id, listOf(direct, paired)), endpoint = direct.id)
        assertNull(state.portalWebApp())
        assertEquals("https://portal.test:8443/webapp/", state.copy(endpoint = paired.id).portalWebApp())
        for (invalid in listOf("http://portal.test", "https://portal.test/?id=123", "https://alice@portal.test")) {
            val bad = paired.copy(portal = PortalAccount(invalid, "alice"))
            assertNull(MobileState(Endpoints(bad.id, listOf(bad)), endpoint = bad.id).portalWebApp())
        }
    }

    @Test
    fun flowEventsKeepTurnBoundariesAndOnlyUseExplicitDaemonLabels() {
        val title = "Feature shipping / #4 / Startup review"
        val check = Record(textRecord("check", "user", title) + obj("crewmateFlowEvent" to "check"))
        val update = Record(textRecord("update", "user", title) + obj("crewmateFlowEvent" to "update"))
        val reply = Record(textRecord("reply", "assistant", "Ready?") + obj("crewmateFlowEvent" to "check"))
        val records = listOf(check, reply, textRecord("human", "user", title), update)
        val live = TimelineProjection()
        live.update(records.take(2))
        val messages = live.update(records).filterIsInstance<MessageRow>()
        assertEquals(listOf("Crewmate Check", null, null, "Flow update"), messages.map { it.crewmateFlowLabel })
        assertEquals(listOf(title, "Ready?", title, title), messages.map { it.text })
        assertEquals(listOf(true, false, true, true), messages.map { it.startsTurn })
        assertEquals(messages, project(records).filterIsInstance<MessageRow>())
    }

    @Test
    fun pausedChecksAppearOnceByEventIdEvenAcrossHistoryPagesAndRenames() {
        val check = FlowRun(id = "a", agentName = "Renamed", crewmateCheck = true, status = "waiting", diveId = "work")
        val other = check.copy(id = "b")
        val runs = listOf(check, other, check.copy(id = "c", diveId = "elsewhere"), check.copy(id = "d", status = "success"))
        fun event(id: String, type: String) = Record(textRecord("flow_event_check-$id", "user", "Shipping / #4 / Review") +
            obj("crewmateFlowEvent" to type))
        val rows = project(listOf(event("a", "check"), event("b", "update"), event("c", "check"), event("d", "check")))
        val loaded = DiveChecks(runs, "work", rows)
        assertEquals(mapOf("flow_event_check-a" to check), loaded.byMessage)
        assertEquals(listOf(other), loaded.header)
        val paged = DiveChecks(runs, "work", emptyList())
        assertEquals(listOf(check, other), paged.header)
        assertTrue(paged.byMessage.isEmpty())
    }

    @Test
    fun diveStatusKeepsWaitingWorkersPausedAndNeverInfersCompletionFromIdleness() {
        val dives = listOf(
            obj("sessionId" to "work", "status" to "running", "running" to true),
            obj("sessionId" to "question", "status" to "paused", "running" to true, "waitingFor" to "question"),
            obj("sessionId" to "validation", "status" to "paused", "validationId" to "check-1"),
            obj("sessionId" to "interrupted", "status" to "paused", "pauseReason" to "interrupted"),
            obj("sessionId" to "legacy", "status" to "stopped"),
            obj("sessionId" to "done", "status" to "completed"))
        val catalog = CrewmateCatalog.parse(obj("crewmates" to listOf(obj("id" to "n", "dives" to dives))))
        val crewmate = catalog.crewmates.single()
        val chats = crewmate.dives
        assertTrue(crewmate.hasWorkingDive(emptySet()))
        assertFalse(crewmate.hasWorkingDive(setOf("work")))
        assertEquals(listOf("running", "paused", "paused", "paused", "paused", "completed"), chats.map { it.diveStatus() })
        assertEquals("paused", chats.first().diveStatus(waiting = true))
        assertEquals(listOf("question", "validation"), chats.filter { it.awaitingInput }.map { it.sessionId })
        assertEquals("done", chats.single { it.completed }.sessionId)
        val active = chats.last().copy(running = true)
        assertEquals("completed", active.diveStatus())
        assertEquals("completed", active.diveStatus(waiting = true))
        assertTrue(crewmate.copy(dives = listOf(active)).hasWorkingDive(emptySet()))
        assertFalse(active.diveRunning(waiting = true))
    }

    @Test
    fun diveLogbookHidesLegacyPauseReasonsWithoutChangingMessages() {
        val entries = listOf("Awaiting validation", "Cancelled", "Stopped", "Waiting for input", "Paused", "Received message").map {
            obj("diveId" to "work", "action" to it, "text" to "Interrupted")
        }
        val events = CrewmateCatalog.parse(obj("crewmates" to listOf(obj("id" to "n", "logbook" to entries)))).crewmates.single().logbook
        assertTrue(events.dropLast(1).all { it.displayAction == "Paused" && it.text.isEmpty() })
        assertEquals("Interrupted", events.last().text)
    }

    @Test
    fun catalogKeepsPublicConversationsAndHistoricalRevisionsSeparate() {
        val at = 1_800_000_000_000L
        val definition = obj("name" to "Original", "stages" to emptyList<Record>())
        val revision = obj("revision" to 1, "at" to at, "name" to "Original", "prompt" to "Check",
            "listeners" to listOf(obj("kind" to "interval", "minutes" to 30, "addedBy" to "You")),
            "flows" to listOf(obj("id" to "owned", "crewmateId" to "n", "definition" to definition)))
        val dive = obj("sessionId" to "v", "objective" to "Review", "sessionIds" to listOf("s"),
            "status" to "waiting", "running" to true, "waitingFor" to "question", "navigationSessionId" to "legacy",
            "turns" to listOf(obj("anchor" to "a", "revision" to 2)),
            "navigationTurns" to listOf(obj("anchor" to "a", "revision" to 1)),
            "memories" to listOf(obj("id" to "local", "text" to "Dive only")),
            "exchanges" to listOf(obj("crewmateId" to "peer", "sessionId" to "other", "peerName" to "Atlas",
                "messages" to listOf(obj("crewmateId" to "peer", "text" to "Shared")))))
        val crewmate = obj("id" to "n", "name" to "Reviewer", "prompt" to "Assess", "revision" to 2,
            "cocrewmateIds" to listOf("peer"), "flowIds" to listOf("linked"),
            "memories" to listOf(obj("id" to "global", "text" to "Across dives")),
            "sessions" to listOf(obj("sessionId" to "s", "updatedAt" to at)), "dives" to listOf(dive),
            "routing" to listOf(obj("sessionId" to "private")), "revisions" to listOf(revision),
            "logbook" to listOf(obj("id" to "event", "at" to at, "source" to "You", "action" to "Created dive",
                "text" to "Review", "sessionId" to "s", "diveId" to "v", "routingId" to "group")))
        val catalog = CrewmateCatalog.parse(obj("crewmates" to listOf(crewmate), "flows" to listOf(
            obj("id" to "linked", "name" to "User"),
            obj("id" to "owned", "name" to "Current", "crewmateId" to "n", "humanValidationCount" to 2))))

        val profile = catalog.crewmates.single()
        assertEquals(setOf("s", "v", "legacy"), catalog.conversationIds)
        val unmarked = catalog.conversationIds.map { obj("id" to it, "pinned" to true) }
        val index = ConversationIndex(unmarked + listOf(obj("id" to "ordinary")), catalog.conversationIds)
        assertEquals(listOf("ordinary"), index.sessions.map { it.str("id") })
        assertTrue(index.pins.isEmpty())
        assertEquals(listOf(CrewmateFlow("linked", "User"), CrewmateFlow("owned", "Current", "n", 2)), catalog.flows)
        assertEquals(listOf("linked"), profile.flowIds)
        assertEquals(listOf("peer"), profile.cocrewmateIds)
        assertEquals(CrewmateConversation("s", updatedAt = at), profile.sessions.single())
        assertEquals("Across dives", profile.memories.single().text)
        val work = profile.dives.single()
        assertEquals("Review", work.displayTitle)
        assertEquals(listOf("s"), work.sessionIds)
        assertTrue(work.running)
        assertEquals("question", work.waitingFor)
        assertEquals("legacy", work.navigationSessionId)
        assertEquals(CrewmateTurn("a", 1), work.navigationTurns.single())
        assertEquals(CrewmateTurn("a", 2), work.turns.single())
        assertEquals("Dive only", work.memories.single().text)
        assertEquals(CrewmateExchangeMessage("peer", "Shared"), work.exchanges.single().messages.single())
        assertEquals("Atlas", work.exchanges.single().peerName)
        assertNull(catalog.chat("other"))
        assertEquals(CrewmateLogEntry("event", at, "You", "Created dive", "Review", "s", "v", "group"), profile.logbook.single())
        assertEquals(profile.logbook, profile.filteredLogbook("You", "s"))
        assertEquals(profile.logbook, profile.filteredLogbook("", "v"))
        assertTrue(profile.filteredLogbook("Session", "v").isEmpty())
        assertTrue(profile.filteredLogbook("", "group").isEmpty())
        assertTrue(profile.filteredLogbook("", "private").isEmpty())
        val saved = profile.revisions.single()
        assertEquals(at, saved.at)
        assertEquals(30, saved.listeners.single().minutes)
        assertEquals("n", saved.flows.single().crewmateId)
        assertEquals(definition, saved.flows.single().definition)
    }

    @Test
    fun legacyCatalogKeepsLinksAndOpaqueContentWhileAdaptingStructuredFields() {
        val text = "Navigator: Created voyage"
        val definition = obj("navigatorId" to "untouched", "name" to "Voyage")
        val flow = obj("id" to "f", "navigatorId" to "owner", "definition" to definition)
        val listener = obj("kind" to "voyage", "name" to "Voyage", "text" to text, "sourceSessionId" to "work")
        val revision = obj("revision" to 1, "conavigatorIds" to listOf("peer"), "listeners" to listOf(listener),
            "flows" to listOf(flow))
        val exchange = obj("navigatorId" to "peer", "sessionId" to "other", "messages" to listOf(
            obj("navigatorId" to "owner", "text" to text)))
        val work = obj("sessionId" to "work", "title" to "Voyage", "navigationSessionId" to "journal",
            "exchanges" to listOf(exchange))
        val entry = obj("action" to "Created voyage", "voyageId" to "work", "sessionId" to "direct", "text" to text)
        val owner = obj("id" to "owner", "name" to "Navigator", "conavigatorIds" to listOf("peer"),
            "voyages" to listOf(work), "sessions" to listOf(obj("sessionId" to "direct")),
            "listeners" to listOf(listener), "revisions" to listOf(revision), "logbook" to listOf(entry))
        val catalog = CrewmateCatalog.parse(obj("navigators" to listOf(owner), "flows" to listOf(flow)))
        val profile = catalog.crewmates.single()
        assertEquals("Navigator", profile.name)
        assertEquals(listOf("peer"), profile.cocrewmateIds)
        assertEquals(profile.cocrewmateIds, profile.revisions.single().cocrewmateIds)
        assertEquals(profile.listeners, profile.revisions.single().listeners)
        assertEquals("dive", profile.listeners.single().kind)
        assertEquals(text, profile.listeners.single().text)
        assertEquals("owner", catalog.flows.single().crewmateId)
        assertEquals(definition, catalog.flows.single().definition)
        assertEquals(catalog.flows, profile.revisions.single().flows)
        assertEquals(CrewmateChat("owner", false), catalog.chat("journal"))
        assertEquals("Voyage", profile.dives.single().displayTitle)
        assertEquals(CrewmateExchange("peer", "other", listOf(CrewmateExchangeMessage("owner", text))),
            profile.dives.single().exchanges.single())
        val event = profile.filteredLogbook("", "work").single()
        assertEquals("Created voyage", event.action)
        assertEquals("Created dive", event.displayAction)
        assertEquals("Updated dive", event.copy(action = "Updated voyage").displayAction)
        assertEquals(text, event.copy(action = text).displayAction)
        assertEquals("direct", event.sessionId)
        assertEquals(text, event.text)
    }

    @Test
    fun historicalCreationIdentifiesTheOriginDespiteALaterUpdateAndAnotherLinkedSession() {
        val work = obj("sessionId" to "work", "source" to "Session", "sessionIds" to listOf("linked"))
        val history = listOf(
            obj("action" to "Updated voyage", "sessionId" to "linked", "diveId" to "work"),
            obj("action" to "Created voyage", "sessionId" to "origin", "diveId" to "work"))
        val owner = obj("id" to "owner", "dives" to listOf(work), "logbook" to history,
            "sessions" to listOf(obj("sessionId" to "linked"), obj("sessionId" to "origin")))
        val profile = CrewmateCatalog.parse(obj("crewmates" to listOf(owner))).crewmates.single()
        val dive = profile.dives.single()
        assertEquals(listOf("linked"), dive.sessionIds)
        assertEquals(listOf("Updated voyage", "Created voyage"), profile.logbook.map { it.action })
        assertEquals("origin", profile.origin(dive)?.sessionId)
    }

    @Test
    fun legacyLabelsExcludeMessagesAndListenerNames() {
        fun event(action: String, text: String, vararg fields: Pair<String, String>) =
            obj("source" to "Voyage", "voyageId" to "work", "action" to action, "text" to text, *fields)
        val entries = listOf(event("Added memory", "Voyage memory"), event("Deleted memory", "Navigator memory"),
            event("Received message", "Voyage memory", "routingId" to "r"),
            event("Received message", "Navigator memory", "triggerId" to "t"))
        val revisions = listOf("Created navigator", "Added listener: Created navigator").map { obj("summary" to it) }
        val owner = obj("id" to "owner", "logbook" to entries, "revisions" to revisions)
        val profile = CrewmateCatalog.parse(obj("navigators" to listOf(owner))).crewmates.single()
        assertEquals(listOf("Dive", "Dive", "Voyage", "Voyage"), profile.logbook.map { it.source })
        assertEquals(listOf("Dive memory", "Crewmate memory", "Voyage memory", "Navigator memory"), profile.logbook.map { it.text })
        assertEquals(listOf("Created crewmate", "Added listener: Created navigator"), profile.revisions.map { it.summary })
    }

    @Test
    fun stopLabelIsTranslatedOnlyForTheExactSystemEvent() {
        val text = "Voyage was not running"
        val entries = listOf(obj("action" to "Requested stop", "text" to text),
            obj("action" to "Requested stop", "text" to "$text yesterday"), obj("action" to "Received message", "text" to text))
        val owner = obj("id" to "owner", "logbook" to entries)
        val profile = CrewmateCatalog.parse(obj("navigators" to listOf(owner))).crewmates.single()
        assertEquals(listOf("Dive was not running", "$text yesterday", text), profile.logbook.map { it.text })
    }

    @Test
    fun sharedOriginsNeedAMatchingRoutingReceiptEvenAcrossPages() {
        val source = "Co-navigator: Voyage"
        val projected = "Co-Crewmate: Voyage"
        val work = obj("sessionId" to "work", "source" to source, "title" to source)
        val launch = obj("id" to "launch", "action" to "Created voyage", "voyageId" to "work",
            "routingId" to "r", "parentId" to "receipt", "source" to source, "text" to source)
        val receipt = obj("id" to "receipt", "action" to "Received message", "routingId" to "r", "source" to source, "text" to source)
        fun page(vararg entries: Record): CrewmateCatalog {
            val owner = obj("id" to "owner", "voyages" to listOf(work), "logbook" to entries.toList())
            return CrewmateCatalog.parse(obj("navigators" to listOf(owner)))
        }
        val first = page(launch)
        assertEquals(source, first.crewmates.single().dives.single().source)
        for (profile in listOf(page(launch, receipt), first.merge(page(receipt), "owner", "launch")).map { it.crewmates.single() }) {
            assertEquals(projected, profile.dives.single().source)
            assertEquals(source, profile.dives.single().title)
            assertEquals(listOf(projected, projected), profile.logbook.map { it.source })
            assertEquals(listOf(source, source), profile.logbook.map { it.text })
        }
        val listener = Record(receipt + obj("triggerId" to "t"))
        assertEquals(source, page(listener).crewmates.single().logbook.single().source)
        for (invalid in listOf(listener, Record(receipt - "routingId"), Record(receipt + obj("routingId" to "other")),
            Record(receipt + obj("action" to "Received trigger")), Record(receipt + obj("source" to "Co-navigator: Other")),
            Record(receipt + obj("id" to "unrelated")))) {
            val profile = page(launch, invalid).crewmates.single()
            assertEquals(source, profile.logbook.first().source)
            assertEquals(source, profile.dives.single().source)
        }
        val update = Record(launch + obj("action" to "Updated voyage"))
        val profile = page(update, receipt).crewmates.single()
        assertEquals(projected, profile.logbook.first().source)
        assertEquals(source, profile.dives.single().source)
    }

    @Test
    fun diveLaunchOrderAndUnknownTimesSurviveActivityAndReload() {
        val at = 1_800_000_000_000L
        fun catalog(updated: Long): CrewmateCatalog {
            val dives = listOf(
                obj("sessionId" to "new", "launchedAt" to at, "updatedAt" to at),
                obj("sessionId" to "old", "launchedAt" to at - 1, "updatedAt" to updated),
                obj("sessionId" to "legacy", "updatedAt" to updated))
            return CrewmateCatalog.parse(obj("crewmates" to listOf(obj("id" to "n", "dives" to dives))))
        }
        val initial = catalog(at - 1)
        val refreshed = initial.merge(catalog(at + 1))
        for (snapshot in listOf(initial, refreshed, catalog(at + 1))) {
            val dives = snapshot.crewmates.single().dives
            assertEquals(listOf("new", "old", "legacy"), dives.map { it.sessionId })
            assertEquals(listOf(at, at - 1, null), dives.map { it.launchedAt })
        }
        assertEquals(at + 1, refreshed.crewmates.single().dives[1].updatedAt)
    }

    @Test
    fun shortcutUsesLatestSessionThroughExactlyTenMinutes() {
        val now = 1_800_000_000_000L
        val latest = CrewmateConversation("a", title = "Title", objective = "Objective", updatedAt = now - 600_000)
        val older = CrewmateConversation("b", updatedAt = latest.updatedAt - 1)
        val profile = Crewmate("n", "Crewmate", sessions = listOf(older, latest),
            dives = listOf(CrewmateConversation("v", updatedAt = now)))
        assertEquals("Title", profile.recentSession(now)?.displayTitle)
        assertNull(profile.recentSession(now + 1))
        assertEquals("b", older.displayTitle)
    }

    @Test
    fun olderPagesSurviveContiguousRefreshButNotGapsOrRepeatedCursors() {
        val history = List(60) { obj("id" to "entry-$it", "at" to 10L) }
        fun page(entries: List<Record>) = CrewmateCatalog.parse(obj("crewmates" to listOf(
            obj("id" to "marketing", "logbook" to entries)), "flows" to emptyList<Record>()))
        val cursor = "entry-50"
        val first = page(history.subList(1, 51))
        assertTrue(first.crewmates.single().hasOlder)
        val older = page(history.drop(51))
        val loaded = first.merge(older, "marketing", cursor)
        val refreshed = loaded.merge(page(history.take(50)))
        assertEquals(history.map { it.str("id") }, refreshed.crewmates.single().logbook.map { it.id })
        assertFalse(refreshed.crewmates.single().hasOlder)
        assertEquals(refreshed, refreshed.merge(older, "marketing", cursor))
        val replacement = page(List(50) { obj("id" to "new-$it") })
        assertEquals(replacement, refreshed.merge(replacement))
        val exhausted = first.merge(page(emptyList()), "marketing", cursor)
        assertEquals(first.crewmates.single().logbook, exhausted.crewmates.single().logbook)
        assertFalse(exhausted.crewmates.single().hasOlder)
    }
}
