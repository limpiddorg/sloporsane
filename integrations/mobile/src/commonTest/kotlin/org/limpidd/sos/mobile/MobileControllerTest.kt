@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.limpidd.sos.mobile

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class MobileControllerTest {
    @Test
    fun savingModelAndContextKeepsTheConversationAndDraft() = runTest {
        withController { controller, (wire) ->
            val message = connectSession(controller, wire)
            controller.editDraft("Unsent draft")
            val target = controller.state.value
            val model = obj("provider" to "custom-fixture", "model" to "fixture-model", "max_context" to 128_000)
            val update = obj("provider" to "custom-fixture", "model" to "fixture-model", "context_limit" to 75_321, "reasoning" to "high")
            val saving = async { controller.selectModel(target, model, 75_321L) }
            runCurrent()
            val request = wire.take("model.select")
            assertEquals("custom-fixture", request.str("provider"))
            assertEquals("fixture-model", request.str("model"))
            assertEquals(75_321L, request.long("context_limit"))
            assertFalse(saving.isCompleted)
            wire.reply(request, "model.selected", "info" to update)
            assertEquals("model.selected", saving.await().kind)
            with(controller.state.value) {
                assertEquals("s1", sessionId)
                assertEquals(listOf(message), records)
                assertEquals("Unsent draft", draft.text)
                assertEquals(75_321L, info.long("context_limit"))
                assertEquals("high", info.str("reasoning"))
            }

            val clearing = async { controller.selectModel(controller.state.value, model, null) }
            runCurrent()
            val reset = wire.take("model.select")
            assertFalse("context_limit" in reset)
            wire.reply(reset, "model.selected", "info" to obj("context_limit" to null))
            clearing.await()
            assertNull(controller.state.value.info.long("context_limit"))
            wire.assertNoRequest()
        }
    }

    @Test
    fun reattachesToLivePermissionWithoutResubmittingOrLosingDrafts() = runTest {
        withController(connectionCount = 2) { controller, (first, second) ->
            val sent = firstMessage(controller, first)
            val message = textRecord("m1", "user", sent.str("text"))
            first.reply(sent, "session.created", "session" to session("s1"))
            first.emit("harness.message_arrived", "messages" to listOf(message))
            val permission = obj("type" to "permission.requested", "permissionId" to "p1", "toolName" to "write", "sessionId" to "s1")
            first.emit(permission)
            runCurrent()
            assertEquals(permission, controller.state.value.permission)

            controller.editDraft("Queued follow-up")
            controller.submit()
            controller.editDraft("Next draft")
            first.drop()
            runCurrent()
            val attach = second.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            assertFalse(controller.state.value.canCompose)
            assertTrue(controller.state.value.permission.isEmpty())
            controller.replyPermission("p1", "yes")
            runCurrent()
            second.assertNoRequest()

            second.history(attach, session("s1"), listOf(message), live = obj("executing" to true, "permission" to permission))
            runCurrent()
            second.finishBtwList()
            assertEquals(Work.RUNNING, controller.state.value.work)
            assertEquals(permission, controller.state.value.permission)
            assertEquals("Queued follow-up\n\nNext draft", controller.state.value.draft.text)
            assertNull(controller.state.value.queued)
            assertFalse(controller.state.value.uncertainSend)
            controller.replyPermission("p1", "yes")
            controller.replyPermission("p1", "yes")
            runCurrent()
            val reply = second.take("permission.reply")
            assertEquals("p1", reply.str("permissionId"))
            assertEquals("yes", reply.str("decision"))
            second.assertNoRequest()
            second.reply(reply, "permission.reply_accepted", "permissionId" to "p1")
            second.emit("permission.resolved", "permissionId" to "p1")
            second.emit("execution.completed", "messages" to listOf(textRecord("m2", "assistant", "Done")))
            runCurrent()
            assertEquals(Work.IDLE, controller.state.value.work)
            assertFalse(controller.state.value.answering)
            assertEquals(listOf("m1", "m2"), controller.state.value.records.map { it.str("id") })
            assertEquals("Queued follow-up\n\nNext draft", controller.state.value.draft.text)
            second.assertNoRequest()
        }
    }

    @Test
    fun reattachesToKnownFirstSessionEvenIfAcceptanceWasLost() = runTest {
        withController(connectionCount = 2) { controller, (first, second) ->
            val sent = firstMessage(controller, first)
            first.reply(sent, "execution.preparing", "sessionId" to "s1")
            runCurrent()
            assertEquals("", controller.state.value.sessionId)
            assertEquals("First message", controller.state.value.unconfirmed?.text)
            first.drop()
            runCurrent()
            val attach = second.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            second.history(attach, session("s1"), listOf(textRecord("m1", "user", sent.str("text"))))
            runCurrent()
            second.finishBtwList()
            assertEquals("s1", controller.state.value.sessionId)
            assertEquals("First message", controller.state.value.draft.text)
            assertTrue(controller.state.value.uncertainSend)
            assertEquals(1, controller.state.value.records.size)
            second.assertNoRequest()
        }
    }

    @Test
    fun ambiguousWriteRestoresDraftWithoutRepeatingIt() = runTest {
        withController(connectionCount = 2) { controller, (first, second) ->
            first.failNextWrite = true
            firstMessage(controller, first)
            assertTrue(first.closed)
            assertTrue(controller.state.value.connected)
            assertEquals("First message", controller.state.value.draft.text)
            assertTrue(controller.state.value.uncertainSend)
            second.assertNoRequest()
        }
    }

    @Test
    fun acknowledgedRejectionRestoresAttachmentsAndQueueInOrder() = runTest {
        withController { controller, (wire) ->
            val image = ImageAsset("fixture.png", "image/png", "AAAA", 3)
            controller.addImage(image)
            val sent = firstMessage(controller, wire)
            assertEquals(listOf(image.payload()), sent.items("images"))
            controller.editDraft("Queued")
            controller.submit()
            controller.editDraft("Unsent")
            wire.reply(sent, "request.failed", "error" to "The provider is not configured.")
            runCurrent()
            val state = controller.state.value
            assertEquals(Draft("First message\n\nQueued\n\nUnsent", listOf(image)), state.draft)
            assertEquals(Work.IDLE, state.work)
            assertFalse(state.uncertainSend)
            assertNull(state.queued)
            assertNull(state.unconfirmed)
            wire.assertNoRequest()
        }
    }

    @Test
    fun switchingSessionsRestoresQueuedInputAsDraftOnlyInItsOriginalSession() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "message.accepted", "session" to session("s1"))
            val permission = obj("type" to "permission.requested", "sessionId" to "s1", "permissionId" to "p1", "tool" to "write")
            wire.emit(permission)
            runCurrent()
            val image = ImageAsset("queued.png", "image/png", "AAAA", 3)
            controller.editDraft("Queued follow-up")
            controller.addImage(image)
            controller.submit()
            controller.editDraft("New draft", commands = false)
            controller.task { controller.attach("s2") }
            runCurrent()
            val switch = wire.take("session.attach")
            controller.replyPermission("p1", "yes")
            runCurrent()
            wire.assertNoRequest()
            wire.emit("execution.cancelled")
            wire.history(switch, session("s2"), emptyList())
            runCurrent()
            wire.finishBtwList()
            assertTrue(controller.state.value.draft.blank)
            assertTrue(controller.state.value.permission.isEmpty())

            controller.editDraft("Only for session two")
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList())
            runCurrent()
            wire.finishBtwList()
            val state = controller.state.value
            assertEquals(Draft("Queued follow-up\n\nNew draft", listOf(image), commands = false), state.draft)
            assertNull(state.queued)
            wire.assertNoRequest()
        }
    }

    @Test
    fun refusedReattachNeverTransfersDraftToNewOrDifferentConversation() = runTest {
        withController(connectionCount = 2) { controller, (first, second) ->
            connectSession(controller, first)
            controller.editDraft("Only for the original workspace")
            first.drop()
            runCurrent()
            second.reply(second.take("session.attach"), "request.failed", "error" to "Session is attached elsewhere.")
            runCurrent()
            val lost = controller.state.value
            assertEquals("s1", lost.unavailableSession)
            assertEquals("", lost.sessionId)
            assertFalse(lost.canCompose)
            assertTrue(lost.draft.blank)
            controller.submit()
            runCurrent()
            second.assertNoRequest()

            controller.task { controller.attach("s2") }
            runCurrent()
            second.history(second.take("session.attach"), session("s2"), emptyList(), info = obj("workspace" to "/different"))
            runCurrent()
            second.finishBtwList()
            assertTrue(controller.state.value.canCompose)
            assertTrue(controller.state.value.draft.blank)

            controller.task { controller.attach("s1") }
            runCurrent()
            second.history(second.take("session.attach"), session("s1"), emptyList(), info = obj("workspace" to "/original"))
            runCurrent()
            second.finishBtwList()
            assertEquals("Only for the original workspace", controller.state.value.draft.text)
            assertNull(controller.state.value.queued)
            second.assertNoRequest()
        }
    }

    @Test
    fun backgroundRefreshCannotReportAnErrorDuringASessionSwitch() = runTest {
        withController { controller, (wire) ->
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList())
            runCurrent()
            val refresh = wire.take("btw.list")
            controller.task { controller.freshSession() }
            runCurrent()
            val fresh = wire.take("session.new")
            wire.reply(refresh, "request.failed", "error" to "Previous session is no longer attached.")
            wire.reply(fresh, "session.reset")
            runCurrent()
            assertTrue(controller.state.value.canCompose)
            assertEquals("", controller.state.value.sessionId)
            assertEquals("", controller.state.value.failure)
        }
    }

    @Test
    fun liveAttachRestoresBashPromptMetadataNotInput() = runTest {
        withController { controller, (wire) ->
            controller.task { controller.attach("s1") }
            runCurrent()
            val attach = wire.take("session.attach")
            val question = obj("type" to "bash_prompt.requested", "sessionId" to "s1", "questionId" to "q1",
                "command" to "grep -F -e \"\$PATTERN\" -- sample.txt", "fields" to obj("PATTERN" to true))
            wire.history(attach, session("s1"), emptyList(), live = obj("executing" to true, "question" to question))
            runCurrent()
            wire.finishBtwList()
            assertEquals(question, controller.state.value.question)
            wire.assertNoRequest()
            controller.replyQuestion("q1", values = obj("PATTERN" to "test fixture"))
            runCurrent()
            val reply = wire.take("bash_prompt.reply")
            assertEquals("q1", reply.str("questionId"))
            assertEquals(obj("PATTERN" to "test fixture"), reply.obj("values"))
            wire.reply(reply, "bash_prompt.answered")
            runCurrent()
            assertTrue(controller.state.value.question.isEmpty())
            assertFalse(controller.state.value.answering)
        }
    }

    @Test
    fun invalidTerminalNeverInstallsPartiallyTransferredSession() = runTest {
        withController { controller, (wire) ->
            val original = connectSession(controller, wire)
            controller.task { controller.attach("s2") }
            runCurrent()
            val attach = wire.take("session.attach")
            wire.historyStart(attach, session("s2"), 1)
            runCurrent()
            assertTrue(controller.state.value.historyBusy)
            assertEquals("s1", controller.state.value.sessionId)
            assertEquals(listOf(original), controller.state.value.records)
            wire.historyEnd(attach, "s2", 1)
            runCurrent()
            assertTrue(wire.closed)
            assertFalse(controller.state.value.connected)
            assertEquals("s1", controller.state.value.sessionId)
            assertEquals(listOf(original), controller.state.value.records)
        }
    }

    @Test
    fun preservesPagedHistoryUntilCompletionAndKeepsLiveMessagesAtTail() = runTest {
        withController { controller, (wire) ->
            val original = connectSession(controller, wire, page = bounds("m21", older = true))
            controller.task { controller.loadPage("before") }
            runCurrent()
            val earlier = wire.take("session.history")
            assertEquals("m21", earlier.str("anchor"))
            val older = textRecord("m11", "user", "Earlier")
            wire.historyStart(earlier, session("s1"), 1, page = bounds("m11", newer = true))
            wire.historyRecord(earlier, "s1", 0, older)
            runCurrent()
            assertEquals(listOf(original), controller.state.value.records)
            wire.historyEnd(earlier, "s1", 1)
            runCurrent()
            assertEquals(listOf(older), controller.state.value.records)
            assertFalse(controller.state.value.latest)

            controller.task { controller.loadPage("latest") }
            runCurrent()
            val latest = wire.take("session.history")
            wire.historyStart(latest, session("s1"), 1, page = bounds("m21", older = true))
            wire.historyRecord(latest, "s1", 0, original)
            val live = textRecord("m22", "assistant", "Live response")
            wire.emit("provider.message_arrived", "messages" to listOf(original, live))
            wire.historyEnd(latest, "s1", 1)
            runCurrent()
            assertEquals(listOf(original, live), controller.state.value.records)
            assertTrue(controller.state.value.latest)
        }
    }

    @Test
    fun earlierHistoryIsReachableDirectlyAfterLiveEviction() = runTest {
        withController { controller, (wire) ->
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "session.created", "session" to session("s1"))
            val records = (1..22).map { textRecord("m$it", if (it % 2 == 1) "user" else "assistant", "Message $it") }
            records.chunked(2).forEach { wire.emit("provider.message_arrived", "messages" to it) }
            wire.emit("execution.completed")
            runCurrent()
            val live = controller.state.value
            assertTrue(live.page.flag("hasOlder"))
            assertEquals("m3", live.page.str("first"))
            assertEquals("m22", live.page.str("last"))
            assertEquals(records.drop(2), live.records)
            controller.task { controller.loadPage("before") }
            runCurrent()
            val request = wire.take("session.history")
            assertEquals("m3", request.str("anchor"))
            assertEquals("before", request.str("direction"))
            wire.history(request, session("s1"), records.take(20), page = bounds("m1", newer = true))
            runCurrent()
            assertEquals(records.take(20), controller.state.value.records)
        }
    }

    @Test
    fun autoPlanDoesNotTreatPreparingAsAcceptance() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            controller.openImplementation("objective-1", pace = "everything")
            runCurrent()
            val open = wire.take("implementation.open")
            val branch = session("impl", "s1")
            val info = obj("implementation_view" to true, "discussion_id" to "s1")
            wire.history(open, branch, emptyList(), info = info)
            runCurrent()
            // State and BTW fetches can be scheduled alongside plan initiation.
            val requests = wire.drain()
            val auto = requests.single { it.kind == "implementation.auto_plan" }
            assertEquals("everything", auto.str("pace"))
            assertEquals("impl", auto.str("sessionId"))
            requests.filter { it.kind == "btw.list" }.forEach { wire.reply(it, "btw.listed") }
            assertEquals(Work.SENDING, controller.state.value.work)
            val planning = obj("implementation_view" to true, "auto_plan_pending" to true, "auto_plan_running" to true)
            wire.reply(auto, "execution.preparing", "sessionId" to "impl", "info" to planning)
            runCurrent()
            assertEquals(Work.PREPARING, controller.state.value.work)
            wire.reply(auto, "message.accepted", "session" to branch, "info" to planning)
            runCurrent()
            assertEquals(Work.RUNNING, controller.state.value.work)
            assertFalse(controller.state.value.canCompose)
            wire.emit("implementation.updated", "sessionId" to "impl", "implementation" to obj("status" to "running"),
                "info" to obj("implementation_execution" to true, "auto_plan_pending" to false, "auto_plan_running" to false))
            wire.emit("execution.completed")
            runCurrent()
            assertTrue(controller.state.value.constructing)
            assertEquals("running", controller.state.value.implementation.str("status"))
            wire.assertNoRequest()
        }
    }

    @Test
    fun snapshotDirectoryRejectsMismatchedTreeWithoutFallingBack() = runTest {
        withController { controller, (wire) ->
            val lookup = async { runCatching { controller.snapshotEntries("impl", 2, "frozen-tree", "src") } }
            runCurrent()
            val request = wire.take("implementation.directory")
            assertEquals("impl", request.str("sessionId"))
            assertEquals("frozen-tree", request.str("tree"))
            assertEquals(2, request.int("step"))
            assertEquals("src", request.str("path"))
            wire.reply(request, "implementation.directory", "sessionId" to "impl", "tree" to "live-tree", "path" to "src",
                "entries" to listOf(obj("name" to "not-from-the-snapshot")))
            assertIs<IllegalArgumentException>(lookup.await().exceptionOrNull())
            wire.assertNoRequest()
        }
    }
}

private suspend fun TestScope.withController(connectionCount: Int = 1, test: suspend (MobileController, List<TestWire>) -> Unit) {
    val wires = List(connectionCount) { TestWire().apply { emit("daemon.ready", "protocolVersion" to 7, "info" to obj("workspace" to "/fixture")) } }
    val storage = MemoryStorage()
    var connection = 0
    val controller = MobileController(storage, dispatcher = StandardTestDispatcher(testScheduler), dial = { url, token ->
        assertEquals("wss://daemon.test/sos", url)
        assertEquals("0".repeat(64), token)
        wires.getOrNull(connection++) ?: throw ConnectionFailure("Test daemon unavailable", retryable = false)
    })
    try {
        controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
        runCurrent()
        assertTrue(controller.state.value.connected)
        assertFalse(storage.preferences().orEmpty().contains("0".repeat(64)))
        test(controller, wires)
    } finally {
        controller.disconnect().join()
        controller.close()
    }
}

private fun TestScope.firstMessage(controller: MobileController, wire: TestWire): Record {
    controller.editDraft("First message")
    controller.submit()
    runCurrent()
    return wire.take("message.send").also { assertEquals("First message", it.str("text")) }
}

private fun TestScope.connectSession(controller: MobileController, wire: TestWire, page: Record = emptyRecord): Record {
    val message = textRecord("m21", "user", "Existing message")
    controller.task { controller.attach("s1") }
    runCurrent()
    wire.history(wire.take("session.attach"), session("s1"), listOf(message), page = page)
    runCurrent()
    wire.finishBtwList()
    return message
}

private fun bounds(anchor: String, older: Boolean = false, newer: Boolean = false) =
    obj("first" to anchor, "last" to anchor, "hasOlder" to older, "hasNewer" to newer)

private fun session(id: String, discussion: String = "") = obj("id" to id, "mode" to "sane", "discussion_id" to discussion)

private class MemoryStorage : MobileStorage {
    private var preferences: String? = null
    private val tokens = mutableMapOf<String, String>()
    override fun preferences() = preferences
    override fun savePreferences(value: String) { preferences = value }
    override fun token(endpoint: String) = tokens[endpoint]
    override fun saveToken(endpoint: String, token: String?) { if (token == null) tokens.remove(endpoint) else tokens[endpoint] = token }
}

private class TestWire : WireConnection {
    private val incoming = Channel<Record>(Channel.UNLIMITED)
    private val outgoing = Channel<Record>(Channel.UNLIMITED)
    var closed = false
        private set
    var failNextWrite = false

    override suspend fun receive() = incoming.receiveCatching().getOrNull() ?: throw ConnectionFailure("Test network disconnected")
    override suspend fun send(payload: Record) {
        outgoing.send(payload)
        if (failNextWrite) { failNextWrite = false; error("Test socket failed during write") }
    }
    override suspend fun close(notify: Boolean) { closed = true; incoming.close() }
    fun drop() { incoming.close() }
    fun emit(payload: Record) { incoming.trySend(payload).getOrThrow() }
    fun emit(kind: String, vararg fields: Pair<String, Any?>) = emit(obj("type" to kind, *fields))
    fun reply(to: Record, kind: String, vararg fields: Pair<String, Any?>) = emit(kind, "requestId" to to.str("requestId"), *fields)
    fun take(kind: String) = assertNotNull(outgoing.tryReceive().getOrNull(), "Expected $kind").also { assertEquals(kind, it.kind) }
    fun drain() = generateSequence { outgoing.tryReceive().getOrNull() }.toList()
    fun assertNoRequest() { assertEquals(emptyList(), drain()) }
    fun finishBtwList() = reply(take("btw.list"), "btw.listed")

    fun historyStart(to: Record, session: Record, count: Int, page: Record = emptyRecord) = reply(to, "session.attach_started",
        "sessionId" to session.str("id"), "session" to session, "messageCount" to count, "purpose" to "page", "page" to page)

    fun historyRecord(to: Record, id: String, index: Int, record: Record) = reply(to, "session.history_chunk", "sessionId" to id,
        "messageIndex" to index, "partIndex" to 0, "last" to true, "data" to record.toString())

    fun historyEnd(to: Record, session: String, count: Int, live: Record? = null, info: Record = emptyRecord) = reply(to, "session.attached",
        "sessionId" to session, "messageCount" to count, "live" to live, "info" to info)

    fun history(to: Record, session: Record, records: List<Record>, live: Record? = null, info: Record = emptyRecord, page: Record = emptyRecord) {
        historyStart(to, session, records.size, page)
        records.forEachIndexed { index, record -> historyRecord(to, session.str("id"), index, record) }
        historyEnd(to, session.str("id"), records.size, live, info)
    }
}
