@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.limpidd.sos.mobile

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class NavigatorControllerTest {
    private val info = obj("navigators" to true, "workspace" to "/fixture", "session_watch" to true)
    private val reviewer = obj("id" to "nav_07", "name" to "Reviewer", "prompt" to "Review migrations", "revision" to 1,
        "sessions" to emptyList<Record>(), "voyages" to emptyList<Record>())
    private val other = obj("id" to "nav_08", "name" to "Planner", "revision" to 1,
        "sessions" to listOf(obj("sessionId" to "planning")), "voyages" to emptyList<Record>())

    private fun catalog(vararg navigators: Record) = obj("navigators" to navigators.toList(), "flows" to emptyList<Record>())

    private fun TestWire.initialList(sessions: List<Record> = emptyList()): Record {
        val watch = take("session.list")
        assertTrue(watch.flag("watch"))
        reply(watch, "session.listed", "sessions" to sessions)
        return take("navigator.list")
    }

    private fun TestScope.finishAttachment(wire: TestWire, snapshot: Record) {
        runCurrent()
        wire.finishBtwList()
        wire.reply(wire.take("navigator.list"), "navigator.state", "state" to snapshot)
        runCurrent()
    }

    @Test
    fun unsupportedDaemonsNeverReceiveNavigatorRequestsOrBindings() = runTest {
        withController { controller, (wire) ->
            assertFalse(controller.state.value.navigators)
            controller.listNavigators()
            controller.navigatorRequest("navigator.save", "name" to "Reviewer")
            controller.task { controller.openNavigator("nav_07", direct = true) }
            wire.emit("sessions.changed", "catalogChanged" to true)
            runCurrent()
            wire.assertNoRequest()
            controller.editDraft("Ordinary message")
            controller.submit()
            runCurrent()
            val sent = wire.take("message.send")
            assertFalse("navigatorId" in sent || "navigatorSession" in sent)
        }
    }

    @Test
    fun creatingFromAnEmptyCatalogUsesOnlyTheConfirmedIdAndNeverRetriesARejectedSave() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "navigator.state", "state" to catalog())
            runCurrent()
            assertTrue(controller.state.value.navigators)
            assertTrue(controller.state.value.navigatorCatalog.navigators.isEmpty())
            val saved = mutableListOf<String>()
            fun create(): Record {
                controller.navigatorRequest("navigator.save", "name" to "Reviewer", "prompt" to "Review migrations",
                    "flowIds" to emptyList<String>(), "conavigatorIds" to emptyList<String>()) { saved += it }
                runCurrent()
                return wire.take("navigator.save")
            }
            val rejected = create()
            assertFalse("navigatorId" in rejected || "revision" in rejected || "workspace" in rejected)
            assertEquals("Review migrations", rejected.str("prompt"))
            wire.reply(rejected, "request.failed", "error" to "Name conflict")
            runCurrent()
            assertEquals("Name conflict", controller.state.value.navigatorError)
            assertFalse(controller.state.value.navigatorBusy)
            assertEquals("", controller.state.value.failure)
            wire.assertNoRequest()

            val retry = create()
            wire.reply(rejected, "navigator.state", "navigatorId" to "nav_08", "state" to catalog(other))
            runCurrent()
            assertTrue(controller.state.value.navigatorBusy)
            assertTrue(controller.state.value.navigatorCatalog.navigators.isEmpty())
            assertTrue(saved.isEmpty())
            wire.reply(retry, "navigator.state", "navigatorId" to "nav_07", "state" to catalog(other, reviewer))
            runCurrent()
            assertEquals(listOf("nav_07"), saved)
            assertNull(controller.state.value.navigatorError)
            assertEquals(setOf("nav_07", "nav_08"), controller.state.value.navigatorCatalog.navigators.map { it.id }.toSet())
            wire.assertNoRequest()
        }
    }

    private fun TestScope.newConversation(controller: MobileController, wire: TestWire, owner: String, direct: Boolean) {
        controller.task { controller.openNavigator(owner, direct) }
        runCurrent()
        val reset = wire.take("session.new")
        assertFalse("navigatorId" in reset || "navigatorSession" in reset || "ephemeral" in reset)
        wire.reply(reset, "session.reset", "info" to info)
        runCurrent()
        assertEquals(owner, controller.state.value.navigatorId)
        assertEquals(direct, controller.state.value.navigatorSession)
        wire.assertNoRequest()
    }

    @Test
    fun rejectedFirstMessageStaysWithItsNavigatorAndConversationKind() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "navigator.state", "state" to catalog(reviewer, other))
            runCurrent()
            newConversation(controller, wire, "nav_07", direct = true)
            controller.editDraft("Review policy?")
            controller.submit()
            runCurrent()
            wire.reply(wire.take("message.send"), "request.failed", "error" to "No provider")
            runCurrent()
            assertEquals("Review policy?", controller.state.value.draft.text)
            newConversation(controller, wire, "nav_08", direct = true)
            assertTrue(controller.state.value.draft.blank)
            controller.editDraft("Planner draft")
            newConversation(controller, wire, "nav_07", direct = false)
            assertTrue(controller.state.value.draft.blank)
            controller.editDraft("Voyage draft")
            newConversation(controller, wire, "nav_07", direct = true)
            assertEquals("Review policy?", controller.state.value.draft.text)
            controller.submit()
            runCurrent()
            val retry = wire.take("message.send")
            assertEquals("nav_07", retry.str("navigatorId"))
            assertTrue(retry.flag("navigatorSession"))
        }
    }

    @Test
    fun directSessionBindsOnlyTheFirstMessageAndReattachesBySessionId() = runTest {
        verifyNewConversation(direct = true, id = "direct")
    }

    @Test
    fun voyageBindsOnlyTheFirstMessageAndReattachesBySessionId() = runTest {
        verifyNewConversation(direct = false, id = "voyage")
    }

    private suspend fun TestScope.verifyNewConversation(direct: Boolean, id: String) {
        withController(connectionCount = 2, info = info) { controller, (first, second) ->
            first.reply(first.initialList(), "navigator.state", "state" to catalog(other, reviewer))
            runCurrent()
            newConversation(controller, first, "nav_07", direct)

            val prompt = if (direct) "What is the migration policy?" else "Review this migration."
            controller.editDraft(prompt)
            controller.submit()
            runCurrent()
            assertFalse(controller.state.value.pendingTitle)
            val sent = first.take("message.send")
            assertEquals(prompt, sent.str("text"))
            assertEquals("nav_07", sent.str("navigatorId"))
            if (direct) assertTrue(sent.flag("navigatorSession")) else assertFalse("navigatorSession" in sent)
            val session = obj("id" to id, "mode" to "sane")
            val message = textRecord("m1", "user", prompt)
            first.reply(sent, "session.created", "session" to session, "info" to info)
            first.emit("harness.message_arrived", "sessionId" to id, "messages" to listOf(message))
            first.emit("execution.completed", "sessionId" to id)
            runCurrent()
            val key = if (direct) "sessions" else "voyages"
            val updated = Record(reviewer + obj(key to listOf(obj("sessionId" to id, "title" to "Migration"))))
            val snapshot = catalog(updated, other)
            first.reply(first.take("navigator.list"), "navigator.state", "state" to snapshot)
            runCurrent()
            assertEquals("nav_07", controller.state.value.navigatorId)
            assertEquals(direct, controller.state.value.navigatorSession)
            assertEquals(id, controller.state.value.sessionId)
            assertEquals(listOf(message), controller.state.value.records)
            controller.editDraft("Continue.")
            first.drop()
            advanceTimeBy(1_000)

            val list = second.initialList()
            val attach = second.take("session.attach")
            assertEquals(id, attach.str("sessionId"))
            assertFalse("navigatorId" in attach || "navigatorSession" in attach)
            second.reply(list, "navigator.state", "state" to snapshot)
            second.history(attach, session, listOf(message), info = info)
            finishAttachment(second, snapshot)
            with(controller.state.value) {
                assertEquals("nav_07", navigatorId)
                assertEquals(direct, navigatorSession)
                assertEquals(listOf(message), records)
                assertEquals("Continue.", draft.text)
            }
            second.assertNoRequest()
            controller.submit()
            runCurrent()
            val followUp = second.take("message.send")
            assertEquals("Continue.", followUp.str("text"))
            assertFalse("navigatorId" in followUp || "navigatorSession" in followUp)
        }
    }

    @Test
    fun logbookAndSubscriptionLinksReopenIndependentHistoriesAndDrafts() = runTest {
        withController(info = info) { controller, (wire) ->
            val linked = Record(reviewer + obj(
                "sessions" to listOf(obj("sessionId" to "direct")),
                "voyages" to listOf(obj("sessionId" to "work", "sessionIds" to listOf("direct"))),
                "logbook" to listOf(obj("id" to "event", "voyageId" to "work", "routingId" to "hidden"))))
            val snapshot = catalog(linked, other)
            wire.reply(wire.initialList(), "navigator.state", "state" to snapshot)
            runCurrent()
            val owner = controller.state.value.navigatorCatalog.navigators.single { it.id == "nav_07" }
            val work = owner.logbook.single().voyageId
            val direct = owner.voyages.single().sessionIds.single()
            fun open(id: String, asSession: Boolean, expectedDraft: String) {
                controller.task { controller.openNavigator(owner.id, asSession, id) }
                runCurrent()
                val attach = wire.take("session.attach")
                assertEquals(id, attach.str("sessionId"))
                val message = textRecord("m1", "user", "History for $id")
                wire.history(attach, obj("id" to id), listOf(message), info = info)
                finishAttachment(wire, snapshot)
                with(controller.state.value) {
                    assertEquals(asSession, navigatorSession)
                    assertEquals(owner.id, navigatorId)
                    assertEquals(listOf(message), records)
                    assertEquals(expectedDraft, draft.text)
                }
            }
            open(work, false, "")
            controller.editDraft("Voyage draft")
            open(direct, true, "")
            controller.editDraft("Session draft")
            open(work, false, "Voyage draft")
            open(direct, true, "Session draft")
            wire.assertNoRequest()
        }
    }

    @Test
    fun validationReplyResumesTheSameVoyageButCompletionRequiresANewOne() = runTest {
        withController(info = info) { controller, (wire) ->
            fun snapshot(status: String, reason: String = "") = catalog(Record(reviewer + obj("voyages" to listOf(
                obj("sessionId" to "work", "status" to status, "pauseReason" to reason)))))
            val paused = snapshot("paused", "validation")
            wire.reply(wire.initialList(), "navigator.state", "state" to paused)
            runCurrent()
            controller.task { controller.openNavigator("nav_07", direct = false, sessionId = "work") }
            runCurrent()
            val message = textRecord("m1", "assistant", "Should I deliver?")
            wire.history(wire.take("session.attach"), obj("id" to "work"), listOf(message), info = info)
            finishAttachment(wire, paused)
            assertEquals(setOf("work"), controller.state.value.waitingVoyages)
            controller.editDraft("Yes.")
            controller.submit()
            runCurrent()
            val reply = wire.take("message.send")
            assertEquals("Yes.", reply.str("text"))
            assertFalse("navigatorId" in reply || "navigatorSession" in reply)
            wire.reply(reply, "message.accepted", "session" to obj("id" to "work"))
            wire.emit("execution.completed", "sessionId" to "work")
            wire.emit("sessions.changed", "catalogChanged" to false, "activity" to emptyRecord)
            runCurrent()
            wire.reply(wire.take("navigator.list"), "navigator.state", "state" to snapshot("completed"))
            runCurrent()
            with(controller.state.value) {
                assertTrue(waitingVoyages.isEmpty())
                assertTrue(message in records)
                assertFalse(canCompose)
                assertFalse(canNavigateTurn)
                assertTrue(canStartNew)
            }
            controller.editDraft("Another goal")
            controller.submit()
            runCurrent()
            wire.assertNoRequest()
            newConversation(controller, wire, "nav_07", direct = false)
            assertTrue(controller.state.value.draft.blank)
            assertTrue(controller.state.value.canCompose)
        }
    }

    @Test
    fun deletedNavigatorRejectsNewChatsButItsVoyageCanBeReadAndLeft() = runTest {
        withController(info = info) { controller, (wire) ->
            val snapshot = catalog(Record(reviewer + obj("deleted" to true, "voyages" to listOf(obj("sessionId" to "work")))))
            wire.reply(wire.initialList(), "navigator.state", "state" to snapshot)
            runCurrent()
            assertTrue(controller.state.value.navigatorCatalog.navigators.single().deleted)
            for (direct in listOf(true, false)) {
                controller.task { controller.openNavigator("nav_07", direct) }
                runCurrent()
                wire.assertNoRequest()
            }

            controller.task { controller.openNavigator("nav_07", direct = false, sessionId = "work") }
            runCurrent()
            val message = textRecord("m1", "user", "Review this migration.")
            wire.history(wire.take("session.attach"), obj("id" to "work"), listOf(message), info = info)
            finishAttachment(wire, snapshot)
            assertEquals(listOf(message), controller.state.value.records)
            assertTrue(controller.state.value.deletedNavigator)
            assertFalse(controller.state.value.canCompose)
            controller.editDraft("Continue.")
            controller.submit()
            runCurrent()
            wire.assertNoRequest()

            controller.task { controller.leaveNavigator() }
            runCurrent()
            wire.reply(wire.take("session.new"), "session.reset", "info" to info)
            runCurrent()
            assertNull(controller.state.value.navigatorChat)
            assertTrue(controller.state.value.canCompose)
        }
    }

    @Test
    fun closedDrawerTracksWorkingVoyagesPerNavigatorUntilTheLastOneStops() = runTest {
        withController(info = info) { controller, (wire) ->
            val planner = Record(other + obj("sessions" to listOf(obj("sessionId" to "planning", "running" to true)),
                "voyages" to listOf(obj("sessionId" to "blocked", "running" to true, "waitingFor" to "permission"))))
            fun snapshot(active: Int) = catalog(Record(reviewer + obj("voyages" to listOf(
                obj("sessionId" to "first", "running" to (active == 2)),
                obj("sessionId" to "second", "navigationRunning" to (active > 0))))), planner)
            val first = wire.initialList(listOf(obj("id" to "first", "unseenCompletion" to true)))
            controller.stopWatchingSessions()
            for (active in 2 downTo 0) {
                if (active < 2) {
                    wire.emit("sessions.changed", "catalogChanged" to false)
                    runCurrent()
                }
                wire.reply(if (active == 2) first else wire.take("navigator.list"), "navigator.state", "state" to snapshot(active))
                runCurrent()
                val state = controller.state.value
                val (review, plan) = state.navigatorCatalog.navigators
                assertEquals(active > 0, review.hasWorkingVoyage(state.waitingVoyages))
                assertFalse(plan.hasWorkingVoyage(state.waitingVoyages))
                assertEquals(setOf("blocked"), state.waitingVoyages)
                assertEquals(setOf("first"), state.unreadVoyages)
                wire.assertNoRequest()
            }
        }
    }

    @Test
    fun watchedChangesRefreshWaitingVoyagesWithoutReadingEitherCompletion() = runTest {
        withController(info = info) { controller, (wire) ->
            fun entry(id: String) = obj("id" to id, "voyage" to true, "unseenCompletion" to true)
            val first = entry("first")
            val second = entry("second")
            val owner = Record(reviewer + obj("voyages" to listOf(obj("sessionId" to "first"), obj("sessionId" to "second"))))
            val snapshot = catalog(owner, other)
            wire.reply(wire.initialList(listOf(first, second, entry("outside"))), "navigator.state", "state" to snapshot)
            runCurrent()
            assertEquals(setOf("first", "second"), controller.state.value.unreadVoyages)
            controller.stopWatchingSessions()
            wire.emit("sessions.changed", "catalogChanged" to false,
                "activity" to obj("second" to obj("working" to true, "waitingFor" to "permission")))
            runCurrent()
            wire.reply(wire.take("navigator.list"), "navigator.state", "state" to snapshot)
            runCurrent()
            assertEquals(setOf("second"), controller.state.value.waitingVoyages)
            assertEquals(setOf("first", "second"), controller.state.value.unreadVoyages)
            wire.assertNoRequest()

            controller.task { controller.openNavigator("nav_07", direct = false, sessionId = "first") }
            runCurrent()
            val attach = wire.take("session.attach")
            assertEquals("first", attach.str("sessionId"))
            assertEquals(setOf("first", "second"), controller.state.value.unreadVoyages)
            wire.history(attach, first, emptyList(), info = info)
            finishAttachment(wire, snapshot)
            assertEquals(setOf("second"), controller.state.value.unreadVoyages)
            wire.emit("sessions.changed", "catalogChanged" to true, "sessions" to listOf(obj("id" to "first", "voyage" to true), second),
                "activity" to emptyRecord)
            runCurrent()
            wire.reply(wire.take("navigator.list"), "navigator.state", "state" to snapshot)
            runCurrent()
            assertEquals(setOf("second"), controller.state.value.unreadVoyages)
            assertTrue(controller.state.value.waitingVoyages.isEmpty())
            wire.assertNoRequest()
        }
    }

    @Test
    fun profileEditSupersedesWatchReadAndRetainsOnlyExplicitLinks() = runTest {
        withController(info = info) { controller, (wire) ->
            val initial = catalog(reviewer, other)
            wire.reply(wire.initialList(), "navigator.state", "state" to initial)
            runCurrent()
            wire.emit("sessions.changed")
            runCurrent()
            val read = wire.take("navigator.list")
            assertFalse(controller.state.value.navigatorBusy)
            controller.navigatorRequest("navigator.save", "navigatorId" to "nav_07", "revision" to 1,
                "name" to "Review", "prompt" to "Check", "conavigatorIds" to listOf("nav_08"), "flowIds" to listOf("user"))
            runCurrent()
            val save = wire.take("navigator.save")
            assertEquals(1, save.int("revision"))
            assertEquals(listOf("user"), save.words("flowIds"))
            val changed = Record(reviewer + save + obj("revision" to 2))
            wire.reply(save, "navigator.state", "navigatorId" to "nav_07", "state" to catalog(changed, other))
            wire.reply(read, "navigator.state", "state" to initial)
            runCurrent()
            val nav = controller.state.value.navigatorCatalog.navigators.first()
            assertEquals(2, nav.revision)
            assertEquals("Review", nav.name)
            assertEquals(listOf("nav_08"), nav.conavigatorIds)
            wire.assertNoRequest()
        }
    }

    @Test
    fun reconnectToAnotherLaunchWorkspaceDoesNotExposeThePreviousCatalogOrDraft() = runTest {
        withController(connectionCount = 3, info = info) { controller, (first, second, third) ->
            // Same endpoint and effective working directory, different launch workspace.
            assertEquals("daemon.ready", second.receive().kind)
            second.emit("daemon.ready", "protocolVersion" to 7, "info" to Record(info + obj("configuration_workspace" to "/other")))
            first.reply(first.initialList(), "navigator.state", "state" to catalog(reviewer))
            runCurrent()
            newConversation(controller, first, "nav_07", direct = true)
            controller.editDraft("Unsent in fixture")
            controller.listNavigators()
            runCurrent()
            val obsolete = first.take("navigator.list")
            first.drop()
            advanceTimeBy(1_000)
            val list = second.initialList()
            second.reply(obsolete, "navigator.state", "state" to catalog(reviewer))
            runCurrent()
            with(controller.state.value) {
                assertEquals("/other", navigatorWorkspace)
                assertTrue(navigatorCatalog.navigators.isEmpty())
                assertTrue(draft.blank)
                assertNull(newNavigatorChat)
            }
            second.reply(list, "navigator.state", "state" to catalog(other))
            runCurrent()
            assertEquals("nav_08", controller.state.value.navigatorCatalog.navigators.single().id)
            second.drop()
            advanceTimeBy(2_000)
            third.reply(third.initialList(), "navigator.state", "state" to catalog(reviewer))
            runCurrent()
            newConversation(controller, third, "nav_07", direct = true)
            assertEquals("Unsent in fixture", controller.state.value.draft.text)
        }
    }

    @Test
    fun leavingNewVoyageRestoresTheOrdinaryDraftWithoutSendingOrCancelling() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "navigator.state", "state" to catalog(reviewer))
            runCurrent()
            controller.editDraft("Ordinary draft")
            newConversation(controller, wire, "nav_07", direct = false)
            controller.editDraft("Voyage draft")
            assertFailsWith<IllegalArgumentException> { controller.ask("workspace.switch", "path" to "/other") }
            controller.task { controller.leaveNavigator() }
            runCurrent()
            wire.reply(wire.take("session.new"), "session.reset", "info" to info)
            runCurrent()
            assertNull(controller.state.value.navigatorChat)
            assertEquals("Ordinary draft", controller.state.value.draft.text)
            newConversation(controller, wire, "nav_07", direct = false)
            assertEquals("Voyage draft", controller.state.value.draft.text)
        }
    }
}
