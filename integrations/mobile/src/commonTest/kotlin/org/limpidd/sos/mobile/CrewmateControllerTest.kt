@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.limpidd.sos.mobile

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CrewmateControllerTest {
    private val info = obj("crewmates" to true, "crewmate_permanent_delete" to true, "workspace" to "/fixture", "session_watch" to true)
    private val reviewer = obj("id" to "nav_07", "name" to "Reviewer", "prompt" to "Review migrations", "revision" to 1,
        "sessions" to emptyList<Record>(), "dives" to emptyList<Record>())
    private val other = obj("id" to "nav_08", "name" to "Planner", "revision" to 1,
        "sessions" to listOf(obj("sessionId" to "planning")), "dives" to emptyList<Record>())

    private fun catalog(vararg crewmates: Record) = obj("crewmates" to crewmates.toList(), "flows" to emptyList<Record>())

    private fun TestWire.initialList(sessions: List<Record> = emptyList()): Record {
        val watch = take("session.list")
        assertTrue(watch.flag("watch"))
        reply(watch, "session.listed", "sessions" to sessions)
        return take("crewmate.list")
    }

    private fun TestScope.finishAttachment(wire: TestWire, snapshot: Record) {
        runCurrent()
        wire.finishBtwList()
        wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to snapshot)
        runCurrent()
    }

    @Test
    fun unsupportedDaemonsNeverReceiveCrewmateRequestsOrBindings() = runTest {
        withController { controller, (wire) ->
            assertFalse(controller.state.value.crewmates)
            controller.listCrewmates()
            controller.crewmateRequest("crewmate.save", "name" to "Reviewer")
            controller.task { controller.openCrewmate("nav_07", direct = true) }
            wire.emit("sessions.changed", "catalogChanged" to true)
            runCurrent()
            wire.assertNoRequest()
            controller.editDraft("Ordinary message")
            controller.submit()
            runCurrent()
            val sent = wire.take("message.send")
            assertFalse("crewmateId" in sent || "crewmateSession" in sent || "expectedSessionId" in sent)
        }
    }

    @Test
    fun mcpChangesWaitForTheCrewmateCatalogAndNeverChangeGlobalSettings() = runTest {
        withController(info = info) { controller, (wire) ->
            fun snapshot(vararg disabled: String) = catalog(Record(reviewer + obj("disabledMcps" to disabled.toList())),
                Record(other + obj("disabledMcps" to emptyList<String>())))
            wire.reply(wire.initialList(), "crewmate.state", "state" to snapshot())
            runCurrent()
            fun toggle(enabled: Boolean) = controller.crewmateRequest("crewmate.mcps", "crewmateId" to "nav_07",
                "server" to "Docs", "enabled" to enabled)
            toggle(false)
            runCurrent()
            val request = wire.take("crewmate.mcps")
            assertEquals(obj("crewmateId" to "nav_07", "server" to "Docs", "enabled" to false), Record(request - "type" - "requestId"))
            assertEquals(emptySet(), controller.state.value.crewmateCatalog.crewmates.first().disabledMcps)
            wire.reply(request, "crewmate.state", "state" to snapshot("Docs"))
            runCurrent()
            val saved = controller.state.value.crewmateCatalog
            assertEquals(setOf("Docs"), saved.crewmates.first().disabledMcps)
            assertEquals(emptySet(), saved.crewmates.last().disabledMcps)
            toggle(true)
            runCurrent()
            wire.reply(wire.take("crewmate.mcps"), "request.failed", "error" to "Server unavailable")
            runCurrent()
            assertEquals("Server unavailable", controller.state.value.crewmateError)
            assertEquals(saved, controller.state.value.crewmateCatalog)
            wire.assertNoRequest()
        }
    }

    @Test
    fun missingOrMalformedDisabledMcpsNeverEnablesProfileControls() = runTest {
        for (owner in listOf(reviewer, Record(reviewer + obj("disabledMcps" to false)),
            Record(reviewer + obj("disabledMcps" to listOf(1))))) {
            withController(info = info) { controller, (wire) ->
                wire.reply(wire.initialList(), "crewmate.state", "state" to catalog(owner))
                runCurrent()
                assertNull(controller.state.value.crewmateCatalog.crewmates.single().disabledMcps)
                controller.crewmateRequest("crewmate.mcps", "crewmateId" to "nav_07", "server" to "Docs", "enabled" to false)
                runCurrent()
                wire.assertNoRequest()
            }
        }
    }

    @Test
    fun legacyDeletionIsNeitherShownInTheCatalogNorSentToTheDaemon() = runTest {
        val flag = "crewmate_permanent_delete"
        for (legacy in listOf(Record(info - flag), Record(info + obj(flag to false)), Record(info + obj(flag to "true")))) {
            withController(info = legacy) { controller, (wire) ->
                wire.reply(wire.initialList(), "crewmate.state", "state" to catalog(reviewer, Record(other + obj("deleted" to true))))
                runCurrent()
                with(controller.state.value) {
                    assertFalse(crewmatePermanentDelete)
                    assertEquals("nav_07", crewmateCatalog.crewmates.single().id)
                    assertTrue(crewmateCatalog.conversationIds.isEmpty())
                    controller.deleteCrewmate(crewmateCatalog.crewmates.single())
                }
                runCurrent()
                wire.assertNoRequest()
            }
        }
    }

    @Test
    fun inboxBackAvoidsDeletedCrewmateTargetsAndHandlesRemovalDuringAttach() = runTest {
        for (refreshed in listOf(false, true)) withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "crewmate.state", "state" to catalog(other))
            runCurrent()
            val origin = controller.state.value.crewmateCatalog.chat("planning")!!
            controller.task { controller.attach("job") }
            runCurrent()
            wire.history(wire.take("session.attach"), obj("id" to "job"), emptyList(), info = info)
            finishAttachment(wire, if (refreshed) catalog() else catalog(other))
            controller.task { controller.restoreInboxOrigin("planning", origin, temporary = false) }
            runCurrent()
            if (!refreshed) {
                val attach = wire.take("session.attach")
                assertEquals("planning", attach.str("sessionId"))
                wire.reply(attach, "request.failed", "error" to "Session not found")
                runCurrent()
            }
            wire.reply(wire.take("session.new"), "session.reset", "info" to info)
            runCurrent()
            with(controller.state.value) {
                assertTrue(sessionId.isEmpty())
                assertNull(crewmateChat)
                assertTrue(canCompose)
                assertTrue(failure.isEmpty())
            }
            wire.assertNoRequest()
        }
    }

    @Test
    fun explicitFalseForCrewmatesStillHonoursAnEnabledLegacyCatalog() = runTest {
        val legacy = obj("crewmates" to false, "navigators" to true, "workspace" to "/fixture", "crewmate_permanent_delete" to true)
        withController(info = legacy) { controller, (wire) ->
            wire.reply(wire.take("session.list"), "session.listed", "sessions" to emptyList<Record>())
            val snapshot = obj("navigators" to listOf(obj("id" to "legacy")), "flows" to emptyList<Record>())
            wire.reply(wire.take("navigator.list"), "navigator.state", "state" to snapshot)
            runCurrent()
            assertTrue(controller.state.value.crewmates)
            assertEquals("legacy", controller.state.value.crewmateCatalog.crewmates.single().id)
            assertFalse(controller.state.value.crewmatePermanentDelete)
            controller.deleteCrewmate(controller.state.value.crewmateCatalog.crewmates.single())
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun legacyConnectionUsesOldKeysOnlyOnTheWireAndRenegotiatesOnReconnect() = runTest {
        val legacy = obj("navigators" to true, "workspace" to "/fixture", "session_watch" to true)
        withController(connectionCount = 2, info = legacy) { controller, (first, second) ->
            val owner = obj("id" to "nav_07", "name" to "Navigator", "revision" to 1)
            val snapshot = obj("navigators" to listOf(owner), "flows" to emptyList<Record>())
            first.reply(first.take("session.list"), "session.listed", "sessions" to emptyList<Record>())
            first.reply(first.take("navigator.list"), "navigator.state", "state" to snapshot)
            runCurrent()
            assertTrue(controller.state.value.crewmates)
            val text = "Navigator: Created voyage, crewmateId and dive"
            var saved = ""
            controller.crewmateRequest("crewmate.save", "crewmateId" to "nav_07", "revision" to 1,
                "name" to "Navigator", "prompt" to text, "flowIds" to emptyList<String>(),
                "cocrewmateIds" to listOf("peer")) { saved = it }
            runCurrent()
            val save = first.take("navigator.save")
            assertEquals("nav_07", save.str("navigatorId"))
            assertEquals(listOf("peer"), save.words("conavigatorIds"))
            assertEquals(text, save.str("prompt"))
            assertFalse("crewmateId" in save || "cocrewmateIds" in save)
            first.reply(save, "navigator.state", "navigatorId" to "nav_07", "state" to snapshot)
            runCurrent()
            assertEquals("nav_07", saved)

            val listener = obj("kind" to "dive", "name" to "dive", "text" to text, "sourceSessionId" to "dive")
            controller.crewmateRequest("crewmate.listen", "crewmateId" to saved, "revision" to 1, "listener" to listener)
            runCurrent()
            val listen = first.take("navigator.listen")
            assertEquals(Record(listener + obj("kind" to "voyage")), listen.obj("listener"))
            first.reply(listen, "navigator.state", "state" to snapshot)
            runCurrent()
            controller.task { controller.openCrewmate(saved, direct = true) }
            runCurrent()
            first.reply(first.take("session.new"), "session.reset", "info" to legacy)
            runCurrent()
            controller.editDraft(text)
            controller.submit()
            runCurrent()
            val sent = first.take("message.send")
            assertEquals(text, sent.str("text"))
            assertEquals(saved, sent.str("navigatorId"))
            assertTrue(sent.flag("navigatorSession"))
            assertFalse("crewmateId" in sent || "crewmateSession" in sent)
            first.reply(sent, "request.failed", "error" to "No provider")
            runCurrent()

            assertEquals("daemon.ready", second.receive().kind)
            second.emit("daemon.ready", "protocolVersion" to 7, "info" to Record(info + legacy))
            first.drop()
            advanceTimeBy(1_000)
            second.reply(second.initialList(), "crewmate.state", "state" to catalog(reviewer))
            runCurrent()
            assertEquals(text, controller.state.value.draft.text)
            controller.submit()
            runCurrent()
            val retry = second.take("message.send")
            assertEquals(saved, retry.str("crewmateId"))
            assertTrue(retry.flag("crewmateSession"))
            assertFalse("navigatorId" in retry || "navigatorSession" in retry)
        }
    }

    @Test
    fun creatingFromAnEmptyCatalogUsesOnlyTheConfirmedIdAndNeverRetriesARejectedSave() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "crewmate.state", "state" to catalog())
            runCurrent()
            assertTrue(controller.state.value.crewmates)
            assertTrue(controller.state.value.crewmateCatalog.crewmates.isEmpty())
            val saved = mutableListOf<String>()
            fun create(): Record {
                controller.crewmateRequest("crewmate.save", "name" to "Reviewer", "prompt" to "Review migrations",
                    "flowIds" to emptyList<String>(), "cocrewmateIds" to emptyList<String>()) { saved += it }
                runCurrent()
                return wire.take("crewmate.save")
            }
            val rejected = create()
            assertFalse("crewmateId" in rejected || "revision" in rejected || "workspace" in rejected)
            assertEquals("Review migrations", rejected.str("prompt"))
            wire.reply(rejected, "request.failed", "error" to "Name conflict")
            runCurrent()
            assertEquals("Name conflict", controller.state.value.crewmateError)
            assertFalse(controller.state.value.crewmateBusy)
            assertEquals("", controller.state.value.failure)
            wire.assertNoRequest()

            val retry = create()
            wire.reply(rejected, "crewmate.state", "crewmateId" to "nav_08", "state" to catalog(other))
            runCurrent()
            assertTrue(controller.state.value.crewmateBusy)
            assertTrue(controller.state.value.crewmateCatalog.crewmates.isEmpty())
            assertTrue(saved.isEmpty())
            wire.reply(retry, "crewmate.state", "crewmateId" to "nav_07", "state" to catalog(other, reviewer))
            runCurrent()
            assertEquals(listOf("nav_07"), saved)
            assertNull(controller.state.value.crewmateError)
            assertEquals(setOf("nav_07", "nav_08"), controller.state.value.crewmateCatalog.crewmates.map { it.id }.toSet())
            wire.assertNoRequest()
        }
    }

    private fun TestScope.newConversation(controller: MobileController, wire: TestWire, owner: String, direct: Boolean) {
        controller.task { controller.openCrewmate(owner, direct) }
        runCurrent()
        val reset = wire.take("session.new")
        assertFalse("crewmateId" in reset || "crewmateSession" in reset || "ephemeral" in reset)
        wire.reply(reset, "session.reset", "info" to info)
        runCurrent()
        assertEquals(owner, controller.state.value.crewmateId)
        assertEquals(direct, controller.state.value.crewmateSession)
        wire.assertNoRequest()
    }

    @Test
    fun rejectedFirstMessageStaysWithItsCrewmateAndConversationKind() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "crewmate.state", "state" to catalog(reviewer, other))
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
            controller.editDraft("Dive draft")
            newConversation(controller, wire, "nav_07", direct = true)
            assertEquals("Review policy?", controller.state.value.draft.text)
            controller.submit()
            runCurrent()
            val retry = wire.take("message.send")
            assertEquals("nav_07", retry.str("crewmateId"))
            assertTrue(retry.flag("crewmateSession"))
        }
    }

    @Test
    fun directSessionBindsOnlyTheFirstMessageAndReattachesBySessionId() = runTest {
        verifyNewConversation(direct = true, id = "direct")
    }

    @Test
    fun diveBindsOnlyTheFirstMessageAndReattachesBySessionId() = runTest {
        verifyNewConversation(direct = false, id = "dive")
    }

    private suspend fun TestScope.verifyNewConversation(direct: Boolean, id: String) {
        withController(connectionCount = 2, info = info) { controller, (first, second) ->
            first.reply(first.initialList(), "crewmate.state", "state" to catalog(other, reviewer))
            runCurrent()
            newConversation(controller, first, "nav_07", direct)

            val prompt = if (direct) "What is the migration policy?" else "Review this migration."
            controller.editDraft(prompt)
            controller.submit()
            runCurrent()
            assertFalse(controller.state.value.pendingTitle)
            val sent = first.take("message.send")
            assertEquals(prompt, sent.str("text"))
            assertEquals("nav_07", sent.str("crewmateId"))
            assertFalse("expectedSessionId" in sent)
            if (direct) assertTrue(sent.flag("crewmateSession")) else assertFalse("crewmateSession" in sent)
            val session = obj("id" to id, "mode" to "sane")
            val message = textRecord("m1", "user", prompt)
            first.reply(sent, "session.created", "session" to session, "info" to info)
            first.emit("harness.message_arrived", "sessionId" to id, "messages" to listOf(message))
            first.emit("execution.completed", "sessionId" to id)
            runCurrent()
            val key = if (direct) "sessions" else "dives"
            val updated = Record(reviewer + obj(key to listOf(obj("sessionId" to id, "title" to "Migration"))))
            val snapshot = catalog(updated, other)
            first.reply(first.take("crewmate.list"), "crewmate.state", "state" to snapshot)
            runCurrent()
            assertEquals("nav_07", controller.state.value.crewmateId)
            assertEquals(direct, controller.state.value.crewmateSession)
            assertEquals(id, controller.state.value.sessionId)
            assertEquals(listOf(message), controller.state.value.records)
            controller.editDraft("Continue.")
            first.drop()
            advanceTimeBy(1_000)

            val list = second.initialList()
            val attach = second.take("session.attach")
            assertEquals(id, attach.str("sessionId"))
            assertFalse("crewmateId" in attach || "crewmateSession" in attach)
            second.reply(list, "crewmate.state", "state" to snapshot)
            second.history(attach, session, listOf(message), info = info)
            finishAttachment(second, snapshot)
            with(controller.state.value) {
                assertEquals("nav_07", crewmateId)
                assertEquals(direct, crewmateSession)
                assertEquals(listOf(message), records)
                assertEquals("Continue.", draft.text)
            }
            second.assertNoRequest()
            controller.submit()
            runCurrent()
            val followUp = second.take("message.send")
            assertEquals("Continue.", followUp.str("text"))
            assertEquals(id, followUp.str("expectedSessionId"))
            assertFalse("crewmateId" in followUp || "crewmateSession" in followUp)
        }
    }

    @Test
    fun logbookAndSubscriptionLinksReopenIndependentHistoriesAndDrafts() = runTest {
        withController(info = info) { controller, (wire) ->
            val linked = Record(reviewer + obj(
                "sessions" to listOf(obj("sessionId" to "direct")),
                "dives" to listOf(obj("sessionId" to "work", "sessionIds" to listOf("direct"))),
                "logbook" to listOf(obj("id" to "event", "diveId" to "work", "routingId" to "hidden"))))
            val snapshot = catalog(linked, other)
            wire.reply(wire.initialList(), "crewmate.state", "state" to snapshot)
            runCurrent()
            val owner = controller.state.value.crewmateCatalog.crewmates.single { it.id == "nav_07" }
            val work = owner.logbook.single().diveId
            val direct = owner.dives.single().sessionIds.single()
            fun open(id: String, asSession: Boolean, expectedDraft: String) {
                controller.task { controller.openCrewmate(owner.id, asSession, id) }
                runCurrent()
                val attach = wire.take("session.attach")
                assertEquals(id, attach.str("sessionId"))
                val message = textRecord("m1", "user", "History for $id")
                wire.history(attach, obj("id" to id), listOf(message), info = info)
                finishAttachment(wire, snapshot)
                with(controller.state.value) {
                    assertEquals(asSession, crewmateSession)
                    assertEquals(owner.id, crewmateId)
                    assertEquals(listOf(message), records)
                    assertEquals(expectedDraft, draft.text)
                }
            }
            open(work, false, "")
            controller.editDraft("Dive draft")
            open(direct, true, "")
            controller.editDraft("Session draft")
            open(work, false, "Dive draft")
            open(direct, true, "Session draft")
            wire.assertNoRequest()
        }
    }

    @Test
    fun diveDecisionUsesTheDisplayedValidationOnceAndKeepsTheCommentOnFailure() = runTest {
        withController(info = info) { controller, (wire) ->
            val paused = catalog(Record(reviewer + obj("dives" to listOf(
                obj("sessionId" to "work", "status" to "paused", "validationId" to "check-2")))))
            wire.reply(wire.initialList(), "crewmate.state", "state" to paused)
            runCurrent()
            controller.task { controller.openCrewmate("nav_07", direct = false, sessionId = "work") }
            runCurrent()
            val session = obj("id" to "work", "mode" to "slop")
            val previous = Record(textRecord("m1", "user", "") + obj("diveDecision" to "refused"))
            wire.history(wire.take("session.attach"), session, listOf(previous), info = info)
            finishAttachment(wire, paused)
            val pending = assertNotNull(controller.state.value.pendingDiveValidation)
            controller.editDraft("  ")
            controller.decideDive(pending.copy(validationId = "check-1"), accepted = false)
            controller.decideDive(pending.copy(sessionId = "other"), accepted = true)
            runCurrent()
            wire.assertNoRequest()
            controller.decideDive(pending, accepted = false)
            controller.decideDive(pending, accepted = true)
            runCurrent()
            val refused = wire.take("dive.decide")
            assertEquals("refused", refused.str("verdict"))
            assertFalse("text" in refused)
            wire.assertNoRequest()
            wire.reply(refused, "request.failed", "error" to "Try again")
            runCurrent()
            val comment = "/review is a literal comment."
            controller.editDraft(comment)
            controller.addAttachment(DocumentAsset("a.txt", "note", 4))
            controller.decideDive(pending, accepted = true)
            runCurrent()
            wire.assertNoRequest()
            controller.removeAttachment(0)
            controller.decideDive(pending, accepted = true)
            runCurrent()
            val request = wire.take("dive.decide")
            assertEquals(obj("sessionId" to "work", "validationId" to "check-2", "verdict" to "accepted",
                "text" to comment, "mode" to "slop"), Record(request - "type" - "requestId"))
            wire.reply(request, "request.failed", "error" to "Try again")
            runCurrent()
            assertEquals(comment, controller.state.value.draft.text)
            assertEquals(pending, controller.state.value.pendingDiveValidation)
            controller.decideDive(pending, accepted = true)
            runCurrent()
            val decision = Record(textRecord("m2", "user", comment) + obj("diveDecision" to "accepted"))
            wire.reply(wire.take("dive.decide"), "message.accepted", "session" to session)
            wire.emit("harness.message_arrived", "sessionId" to "work", "messages" to listOf(decision))
            runCurrent()
            with(controller.state.value) {
                assertTrue(busy)
                assertTrue(draft.blank)
                val events = project(records).filterIsInstance<MessageRow>()
                assertEquals(listOf("refused", "accepted"), events.map { it.record.str("diveDecision") })
                assertEquals(listOf("", comment), events.map { it.text })
            }
            // A fast turn can finish before the Crewmate snapshot catches up.
            wire.emit("execution.completed", "sessionId" to "work")
            runCurrent()
            assertNull(controller.state.value.pendingDiveValidation)
            controller.decideDive(pending, accepted = true)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun chatAndStopKeepTheValidationPendingAndCompletionAllowsFollowUps() = runTest {
        withController(info = info) { controller, (wire) ->
            fun snapshot(status: String, validationId: String = "") = catalog(Record(reviewer + obj("dives" to listOf(
                obj("sessionId" to "work", "status" to status, "validationId" to validationId)))))
            val paused = snapshot("paused", "check-1")
            wire.reply(wire.initialList(), "crewmate.state", "state" to paused)
            runCurrent()
            controller.task { controller.openCrewmate("nav_07", direct = false, sessionId = "work") }
            runCurrent()
            val message = textRecord("m1", "assistant", "Should I deliver?")
            wire.history(wire.take("session.attach"), obj("id" to "work"), listOf(message), info = info)
            finishAttachment(wire, paused)
            assertEquals(setOf("work"), controller.state.value.waitingDives)
            controller.editDraft("Yes.")
            controller.submit()
            runCurrent()
            val reply = wire.take("message.send")
            assertEquals("Yes.", reply.str("text"))
            assertFalse("crewmateId" in reply || "crewmateSession" in reply || "validationId" in reply || "verdict" in reply)
            wire.reply(reply, "message.accepted", "session" to obj("id" to "work"))
            runCurrent()
            assertNull(controller.state.value.pendingDiveValidation)
            controller.cancel()
            runCurrent()
            wire.reply(wire.take("execution.cancel"), "execution.cancelled", "sessionId" to "work")
            wire.emit("sessions.changed", "catalogChanged" to false, "activity" to emptyRecord)
            runCurrent()
            wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to paused)
            runCurrent()
            val pending = assertNotNull(controller.state.value.pendingDiveValidation)
            assertEquals("check-1", pending.validationId)
            assertEquals("paused", pending.diveStatus())
            assertTrue(controller.state.value.notice.isEmpty())
            controller.decideDive(pending, accepted = true)
            runCurrent()
            val accepted = wire.take("dive.decide")
            assertEquals("accepted", accepted.str("verdict"))
            assertFalse("text" in accepted)
            wire.reply(accepted, "message.accepted", "session" to obj("id" to "work"))
            wire.emit("execution.completed", "sessionId" to "work")
            wire.emit("sessions.changed", "catalogChanged" to false, "activity" to emptyRecord)
            runCurrent()
            wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to snapshot("completed"))
            runCurrent()
            with(controller.state.value) {
                assertTrue(waitingDives.isEmpty())
                assertTrue(message in records)
                assertTrue(canCompose)
                assertFalse(canNavigateTurn)
                assertFalse(discussionCommands.any { it in setOf("/undo", "/redo", "/btw", "/compact", "/recap", "/model", "/worktree") })
                assertNull(pendingDiveValidation)
                assertTrue(canStartNew)
            }
            controller.summarize(recap = true)
            controller.summarize(recap = false)
            assertFailsWith<IllegalArgumentException> { controller.ask("memory.set", "memoryMode" to "off") }
            assertFailsWith<IllegalArgumentException> { controller.switchImplementation("implementation.open") }
            runCurrent()
            wire.assertNoRequest()
            controller.editDraft("How did you verify delivery?")
            controller.decideDive(pending, accepted = false)
            controller.submit()
            runCurrent()
            val followUp = wire.take("message.send")
            assertEquals("How did you verify delivery?", followUp.str("text"))
            assertTrue(followUp.flag("retractable"))
            assertEquals("work", followUp.str("expectedSessionId"))
            assertFalse("crewmateId" in followUp || "validationId" in followUp || "verdict" in followUp)
            wire.reply(followUp, "message.accepted", "session" to obj("id" to "work"))
            runCurrent()
            assertTrue(controller.state.value.busy)
            assertEquals("completed", controller.state.value.currentDive?.diveStatus())
            val answer = textRecord("m2", "assistant", "I checked the release archive.")
            wire.emit("execution.completed", "sessionId" to "work", "messages" to listOf(answer))
            runCurrent()
            assertEquals("completed", controller.state.value.currentDive?.diveStatus())
            assertTrue(answer in controller.state.value.records)
            wire.assertNoRequest()
            newConversation(controller, wire, "nav_07", direct = false)
            assertTrue(controller.state.value.draft.blank)
            assertTrue(controller.state.value.canCompose)
            controller.task { controller.openCrewmate("nav_07", direct = false, sessionId = "work") }
            runCurrent()
            wire.history(wire.take("session.attach"), obj("id" to "work"), listOf(message, answer), info = info)
            finishAttachment(wire, snapshot("completed"))
            assertEquals("completed", controller.state.value.currentDive?.diveStatus())
            assertTrue(controller.state.value.canCompose)
            assertFalse(controller.state.value.canNavigateTurn)
            controller.editDraft("One more question")
            controller.submit()
            runCurrent()
            val sent = wire.take("message.send")
            wire.reply(sent, "message.accepted", "session" to obj("id" to "work"), "retractMs" to 3500)
            wire.emit("harness.message_arrived", "sessionId" to "work", "messages" to listOf(textRecord("m3", "user", "One more question")))
            runCurrent()
            controller.retract("m3")
            runCurrent()
            val undo = wire.take("message.retract")
            assertEquals(sent.str("requestId"), undo.str("afterRequestId"))
            wire.reply(undo, "message.retracted", "sessionId" to "work", "messageId" to "m3")
            runCurrent()
            assertEquals("One more question", controller.state.value.draft.text)
            assertTrue(controller.state.value.completedDive)
            wire.assertNoRequest()
        }
    }

    @Test
    fun permanentDeletionUsesTheDisplayedRevisionAndDoesNotRetryAnActivityRefusal() = runTest {
        withController(info = info) { controller, (wire) ->
            val snapshot = catalog(reviewer, other)
            wire.reply(wire.initialList(), "crewmate.state", "state" to snapshot)
            runCurrent()
            controller.editDraft("Ordinary draft")
            val owner = controller.state.value.crewmateCatalog.crewmates.first()
            controller.deleteCrewmate(owner)
            runCurrent()
            val request = wire.take("crewmate.delete")
            assertEquals(obj("type" to "crewmate.delete", "requestId" to request.str("requestId"),
                "crewmateId" to "nav_07", "revision" to 1, "permanent" to true), request)
            val reason = "Finish this Crewmate's active flow jobs before deleting it."
            wire.emit("sessions.changed")
            wire.reply(request, "request.failed", "error" to reason)
            runCurrent()
            wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to snapshot)
            runCurrent()
            assertEquals(reason, controller.state.value.crewmateError)
            assertEquals(owner, controller.state.value.crewmateCatalog.crewmates.first())
            wire.assertNoRequest()

            controller.deleteCrewmate(owner)
            runCurrent()
            wire.reply(wire.take("crewmate.delete"), "crewmate.state", "state" to catalog(other))
            runCurrent()
            with(controller.state.value) {
                assertNull(crewmateError)
                assertEquals("nav_08", crewmateCatalog.crewmates.single().id)
                assertEquals("Ordinary draft", draft.text)
            }
            wire.assertNoRequest()
        }
    }

    @Test
    fun pendingCleanupRefreshesTheCatalogWithoutRepeatingDeletion() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "crewmate.state", "state" to catalog(reviewer))
            runCurrent()
            controller.deleteCrewmate(controller.state.value.crewmateCatalog.crewmates.single())
            runCurrent()
            val warning = "Crewmate deleted. Cleanup is pending and will resume when the daemon restarts."
            wire.reply(wire.take("crewmate.delete"), "request.failed", "code" to "crewmate_cleanup_pending", "error" to warning)
            runCurrent()
            wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to catalog())
            runCurrent()
            assertTrue(controller.state.value.crewmateCatalog.crewmates.isEmpty())
            assertEquals(warning, controller.state.value.crewmateError)
            wire.assertNoRequest()
        }
    }

    @Test
    fun missingOwnerClosesAnUnsentCrewmateChatWithoutConvertingItsDraft() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "crewmate.state", "state" to catalog(reviewer))
            runCurrent()
            newConversation(controller, wire, "nav_07", direct = true)
            controller.editDraft("Only for this Crewmate")
            wire.emit("sessions.changed")
            runCurrent()
            wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to catalog())
            runCurrent()
            assertNull(controller.state.value.crewmateChat)
            assertTrue(controller.state.value.draft.blank)
            wire.assertNoRequest()
        }
    }

    @Test
    fun deletionClosesIdleAttachmentsWhetherTheResetOrCatalogArrivesFirst() = runTest {
        for (remote in listOf(false, true)) withController(info = info) { controller, (wire) ->
            val snapshot = catalog(Record(reviewer + obj("dives" to listOf(obj("sessionId" to "work")))), other)
            wire.reply(wire.initialList(), "crewmate.state", "state" to snapshot)
            runCurrent()
            controller.task { controller.openCrewmate("nav_07", direct = false, sessionId = "work") }
            runCurrent()
            val message = textRecord("m1", "user", "Review this migration.")
            wire.history(wire.take("session.attach"), obj("id" to "work"), listOf(message), info = info)
            finishAttachment(wire, snapshot)
            assertEquals(listOf(message), controller.state.value.records)
            controller.editDraft("Continue.")
            if (remote) {
                wire.emit("session.reset", "info" to info)
                wire.emit("sessions.changed")
            } else controller.deleteCrewmate(controller.state.value.crewmateOwner!!)
            runCurrent()
            val request = wire.take(if (remote) "crewmate.list" else "crewmate.delete")
            wire.reply(request, "crewmate.state", "state" to catalog(other))
            runCurrent()
            with(controller.state.value) {
                assertNull(crewmateChat)
                assertTrue(records.isEmpty())
                assertTrue(draft.blank)
                assertEquals("", sessionId)
                assertEquals("", endpoints.saved.single().lastSession)
                assertEquals(setOf("planning"), crewmateCatalog.conversationIds)
            }
            if (!remote) wire.emit("session.reset", "info" to info)
            runCurrent()
            assertTrue(controller.state.value.canCompose)
            wire.assertNoRequest()
        }
    }

    @Test
    fun closedDrawerTracksWorkingDivesPerCrewmateUntilTheLastOneStops() = runTest {
        withController(info = info) { controller, (wire) ->
            val planner = Record(other + obj("sessions" to listOf(obj("sessionId" to "planning", "running" to true)),
                "dives" to listOf(obj("sessionId" to "blocked", "running" to true, "waitingFor" to "permission"))))
            fun snapshot(active: Int) = catalog(Record(reviewer + obj("dives" to listOf(
                obj("sessionId" to "first", "running" to (active == 2)),
                obj("sessionId" to "second", "navigationRunning" to (active > 0))))), planner)
            val first = wire.initialList(listOf(obj("id" to "first", "unseenCompletion" to true)))
            controller.stopWatchingSessions()
            for (active in 2 downTo 0) {
                if (active < 2) {
                    wire.emit("sessions.changed", "catalogChanged" to false)
                    runCurrent()
                }
                wire.reply(if (active == 2) first else wire.take("crewmate.list"), "crewmate.state", "state" to snapshot(active))
                runCurrent()
                val state = controller.state.value
                val (review, plan) = state.crewmateCatalog.crewmates
                assertEquals(active > 0, review.hasWorkingDive(state.waitingDives))
                assertFalse(plan.hasWorkingDive(state.waitingDives))
                assertEquals(setOf("blocked"), state.waitingDives)
                assertEquals(setOf("first"), state.unreadDives)
                wire.assertNoRequest()
            }
        }
    }

    @Test
    fun watchedChangesRefreshWaitingDivesWithoutReadingEitherCompletion() = runTest {
        withController(info = info) { controller, (wire) ->
            fun entry(id: String) = obj("id" to id, "dive" to true, "unseenCompletion" to true)
            val first = entry("first")
            val second = entry("second")
            val owner = Record(reviewer + obj("dives" to listOf(obj("sessionId" to "first"), obj("sessionId" to "second"))))
            val snapshot = catalog(owner, other)
            wire.reply(wire.initialList(listOf(first, second, entry("outside"))), "crewmate.state", "state" to snapshot)
            runCurrent()
            assertEquals(setOf("first", "second"), controller.state.value.unreadDives)
            controller.stopWatchingSessions()
            wire.emit("sessions.changed", "catalogChanged" to false,
                "activity" to obj("second" to obj("working" to true, "waitingFor" to "permission")))
            runCurrent()
            wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to snapshot)
            runCurrent()
            assertEquals(setOf("second"), controller.state.value.waitingDives)
            assertEquals(setOf("first", "second"), controller.state.value.unreadDives)
            wire.assertNoRequest()

            controller.task { controller.openCrewmate("nav_07", direct = false, sessionId = "first") }
            runCurrent()
            val attach = wire.take("session.attach")
            assertEquals("first", attach.str("sessionId"))
            assertEquals(setOf("first", "second"), controller.state.value.unreadDives)
            wire.history(attach, first, emptyList(), info = info)
            finishAttachment(wire, snapshot)
            assertEquals(setOf("second"), controller.state.value.unreadDives)
            wire.emit("sessions.changed", "catalogChanged" to true, "sessions" to listOf(obj("id" to "first", "dive" to true), second),
                "activity" to emptyRecord)
            runCurrent()
            wire.reply(wire.take("crewmate.list"), "crewmate.state", "state" to snapshot)
            runCurrent()
            assertEquals(setOf("second"), controller.state.value.unreadDives)
            assertTrue(controller.state.value.waitingDives.isEmpty())
            wire.assertNoRequest()
        }
    }

    @Test
    fun profileEditSupersedesWatchReadAndRetainsOnlyExplicitLinks() = runTest {
        withController(info = info) { controller, (wire) ->
            val initial = catalog(reviewer, other)
            wire.reply(wire.initialList(), "crewmate.state", "state" to initial)
            runCurrent()
            wire.emit("sessions.changed")
            runCurrent()
            val read = wire.take("crewmate.list")
            assertFalse(controller.state.value.crewmateBusy)
            controller.crewmateRequest("crewmate.save", "crewmateId" to "nav_07", "revision" to 1,
                "name" to "Review", "prompt" to "Check", "cocrewmateIds" to listOf("nav_08"), "flowIds" to listOf("user"))
            runCurrent()
            val save = wire.take("crewmate.save")
            assertEquals(1, save.int("revision"))
            assertEquals(listOf("user"), save.words("flowIds"))
            val changed = Record(reviewer + save + obj("revision" to 2))
            wire.reply(save, "crewmate.state", "crewmateId" to "nav_07", "state" to catalog(changed, other))
            wire.reply(read, "crewmate.state", "state" to initial)
            runCurrent()
            val crewmate = controller.state.value.crewmateCatalog.crewmates.first()
            assertEquals(2, crewmate.revision)
            assertEquals("Review", crewmate.name)
            assertEquals(listOf("nav_08"), crewmate.cocrewmateIds)
            wire.assertNoRequest()
        }
    }

    @Test
    fun reconnectToAnotherLaunchWorkspaceDoesNotExposeThePreviousCatalogOrDraft() = runTest {
        withController(connectionCount = 3, info = info) { controller, (first, second, third) ->
            // Same endpoint and effective working directory, different launch workspace.
            assertEquals("daemon.ready", second.receive().kind)
            second.emit("daemon.ready", "protocolVersion" to 7, "info" to Record(info + obj("configuration_workspace" to "/other")))
            first.reply(first.initialList(), "crewmate.state", "state" to catalog(reviewer))
            runCurrent()
            newConversation(controller, first, "nav_07", direct = true)
            controller.editDraft("Unsent in fixture")
            controller.listCrewmates()
            runCurrent()
            val obsolete = first.take("crewmate.list")
            first.drop()
            advanceTimeBy(1_000)
            val list = second.initialList()
            second.reply(obsolete, "crewmate.state", "state" to catalog(reviewer))
            runCurrent()
            with(controller.state.value) {
                assertEquals("/other", crewmateWorkspace)
                assertTrue(crewmateCatalog.crewmates.isEmpty())
                assertTrue(draft.blank)
                assertNull(newCrewmateChat)
            }
            second.reply(list, "crewmate.state", "state" to catalog(other))
            runCurrent()
            assertEquals("nav_08", controller.state.value.crewmateCatalog.crewmates.single().id)
            second.drop()
            advanceTimeBy(2_000)
            third.reply(third.initialList(), "crewmate.state", "state" to catalog(reviewer))
            runCurrent()
            newConversation(controller, third, "nav_07", direct = true)
            assertEquals("Unsent in fixture", controller.state.value.draft.text)
        }
    }

    @Test
    fun leavingNewDiveRestoresTheOrdinaryDraftWithoutSendingOrCancelling() = runTest {
        withController(info = info) { controller, (wire) ->
            wire.reply(wire.initialList(), "crewmate.state", "state" to catalog(reviewer))
            runCurrent()
            controller.editDraft("Ordinary draft")
            newConversation(controller, wire, "nav_07", direct = false)
            controller.editDraft("Dive draft")
            assertFailsWith<IllegalArgumentException> { controller.ask("workspace.switch", "path" to "/other") }
            controller.task { controller.leaveCrewmate() }
            runCurrent()
            wire.reply(wire.take("session.new"), "session.reset", "info" to info)
            runCurrent()
            assertNull(controller.state.value.crewmateChat)
            assertEquals("Ordinary draft", controller.state.value.draft.text)
            newConversation(controller, wire, "nav_07", direct = false)
            assertEquals("Dive draft", controller.state.value.draft.text)
        }
    }
}
