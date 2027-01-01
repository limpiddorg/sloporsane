@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.limpidd.sos.mobile

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class MobileControllerTest {
    @Test
    fun discussionFlowFollowsTheTurnAndKeepsItsOwnJobHistoryOutsideTheCatalog() = runTest {
        fun summary(status: String, mobile: String, revision: Int, after: String = "m21/activity/0"): Record {
            val finished = status == "success"
            fun node(name: String, state: String, vararg sources: String): Record {
                val fields = obj("id" to name, "name" to name, "status" to state, "dependsOn" to sources.toList())
                if (state == "waiting") return fields
                return Record(fields + obj("job" to obj("id" to "job_$name", "name" to name, "running" to (state == "running"),
                    "revision" to if (name == "Mobile") revision else 1)))
            }
            val downstream = if (finished) "success" else "waiting"
            val nodes = listOf(node("Contract", "success"), node("Web", "success", "Contract"), node("Mobile", mobile, "Contract"),
                node("Integration", downstream, "Web", "Mobile"), node("Review", downstream, "Integration"))
            val flow = obj("id" to "f", "name" to "CSV export", "after" to after, "running" to !finished, "status" to status,
                "duration_ms" to 84000, "completed" to if (finished) 5 else 2, "nodes" to nodes)
            return obj("turn" to "m21", "items" to emptyList<Record>(), "drawers" to emptyList<Record>(), "flows" to listOf(flow))
        }
        withController { controller, (wire) ->
            connectSession(controller, wire)
            fun update(summary: Record) {
                wire.emit("subsessions.updated", "sessionId" to "s1", "subsessions" to summary)
                runCurrent()
            }
            fun current(anchor: String): DiscussionFlow {
                val rows = project(controller.state.value.records)
                assertTrue(subsessionGroups(rows).isEmpty())
                val flows = discussionFlows(rows)
                assertEquals(setOf(anchor), flows.keys)
                return flows.getValue(anchor).single()
            }
            update(summary("running", "running", 1))
            val flow = current("m21/activity/0")
            assertEquals("• CSV export • 2/5 jobs • 1m 24s", flow.metrics(0))
            val graph = FlowGraphLayout(flow.graph().stages.flatten())
            assertEquals(listOf(listOf("Contract"), listOf("Web", "Mobile"), listOf("Integration"), listOf("Review")),
                graph.rows.map { row -> row.map { it.id } })
            assertEquals(listOf("Web", "Mobile"), graph.links.filter { it.target == "Integration" }.map { it.output.source })
            assertNull(flow.nodes.getValue("Review").job)
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("progress", "assistant", "The contract is ready.")))
            update(summary("paused", "blocked", 2))
            val paused = current("progress:0")
            assertTrue(paused.metrics(0).endsWith("Paused at Mobile"))
            wire.assertNoRequest()

            suspend fun read(flow: DiscussionFlow, offset: Int, records: List<Record>): List<Record> {
                val id = assertNotNull(flow.nodes.getValue("Mobile").job).str("id")
                val transfer = async { controller.subsession("s1", flow.turn, id, offset) }
                runCurrent()
                val request = wire.take("session.subsession")
                assertEquals("m21", request.str("anchor"))
                assertEquals("job_Mobile", request.str("groupId"))
                assertEquals(offset, request.int("offset"))
                wire.reply(request, "session.attach_started", "sessionId" to "s1", "session" to session("s1"),
                    "purpose" to "subsession", "groupId" to id, "messageCount" to records.size)
                records.forEachIndexed { index, record -> wire.historyRecord(request, "s1", index, record) }
                wire.historyEnd(request, "s1", records.size)
                return transfer.await()
            }
            val transcript = read(paused, 0, listOf(textRecord("u", "user", "Implement mobile export"),
                obj("role" to "assistant", "content" to listOf(obj("type" to "tool_call", "toolName" to "read", "callId" to "r"))),
                textRecord("a", "assistant", "Which separator?")))
            assertEquals("read", project(transcript).filterIsInstance<ActivityRow>().single().items.single().str("toolName"))
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("steer_1", "user", "Use commas."),
                textRecord("finish", "assistant", "Checking the output.")))
            update(summary("running", "running", 3))
            val resumed = current("finish:0")
            assertEquals(3, resumed.nodes.getValue("Mobile").job?.int("revision"))
            assertEquals("Use commas.", read(resumed, transcript.size, listOf(textRecord("u2", "user", "Use commas."))).single().text())
            update(summary("success", "success", 4, "finish"))
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("done", "assistant", "Export ready.")))
            runCurrent()
            val frozen = current("finish:0")
            assertEquals("• CSV export • 5/5 jobs • 1m 24s", frozen.metrics(5000))
            val history = controller.state.value.records
            controller.task { controller.loadPage("latest") }
            runCurrent()
            wire.history(wire.take("session.history"), session("s1"), history)
            runCurrent()
            assertEquals(frozen, current("finish:0"))
            assertTrue(controller.state.value.flowState.flows.isEmpty())
            wire.assertNoRequest()
        }
    }

    @Test
    fun nestedFlowUpdatesAndReopensWithoutChangingItsCallersRevision() = runTest {
        val child = obj("id" to "sub_4", "name" to "Nested flow test", "revision" to 3)
        val main = obj("id" to "once_5", "name" to "Main flow test", "after" to "m21/activity/0", "running" to true)
        val records = listOf(textRecord("request", "user", "Review"), textRecord("progress", "assistant", "Working"),
            textRecord("reply", "assistant", "Verified"))
        val timeline = TimelineProjection(splitAfter = setOf(2))
        withController { controller, (wire) ->
            connectSession(controller, wire)
            fun current(): DiscussionFlow {
                val rows = project(controller.state.value.records)
                assertEquals("once_5", discussionFlows(rows).values.single().single().id)
                val group = subsessionGroups(rows).values.single()
                assertEquals(child, group.items("items").single())
                return childFlows(records, "m21", "sub_4", group.flowsFor("sub_4")).single()
            }
            fun update(status: String, revision: Int): DiscussionFlow {
                val job = obj("id" to "job_11", "parentId" to "sub_4", "revision" to revision)
                val node = obj("id" to "review", "name" to "Review", "job" to job,
                    "status" to if (status == "paused") "blocked" else status)
                val flow = obj("id" to "once_9", "parentId" to "sub_4", "nodes" to listOf(node), "after" to "m21",
                    "status" to status, "afterOffset" to 2, "running" to (status != "success"))
                val summary = obj("turn" to "m21", "items" to listOf(child), "flows" to listOf(main, flow),
                    "drawers" to listOf(obj("after" to "m21", "ids" to listOf("sub_4"))))
                wire.emit("subsessions.updated", "sessionId" to "s1", "subsessions" to summary)
                runCurrent()
                return current()
            }
            timeline.update(records.take(2))
            assertEquals("progress:0", timeline.flowTarget(update("running", 1)))
            timeline.update(records)
            val paused = update("paused", 2)
            assertTrue(paused.metrics(0).endsWith("Paused at Review"))
            assertEquals("reply:0", timeline.flowTarget(paused))
            assertEquals(3, update("running", 3).nodes.getValue("review").job?.int("revision"))
            val frozen = update("success", 4)
            assertEquals("progress:0", timeline.flowTarget(frozen))
            val history = controller.state.value.records
            controller.task { controller.loadPage("latest") }
            runCurrent()
            wire.history(wire.take("session.history"), session("s1"), history)
            runCurrent()
            assertEquals(frozen, current())
            wire.assertNoRequest()
        }
    }

    @Test
    fun unreadRunningAndFinishedJobsSignalAResultButQueuedJobsDoNot() {
        for (status in listOf("running", "queued", "success", "failure", "error")) {
            val run = FlowRun(status = status)
            assertFalse(run.unreadResult)
            assertEquals(status != "queued", run.copy(unread = true).unreadResult)
        }
    }

    private class FlowPush : ReplyPush {
        val cleared = mutableListOf<String>()
        override fun clearFlowNotification(endpoint: String) { cleared += endpoint }
        override fun prepare(target: ReplyTarget): Record? = null
        override fun bind(reference: String, target: ReplyTarget) = Unit
        override fun disable(endpoint: String) = Unit
    }

    @Test
    fun openingTheJobWithoutTappingItsPushClearsOnlyAfterTheReadIsConfirmed() = runTest {
        val push = FlowPush()
        fun snapshot(unread: Boolean) = Record(flowSnapshot + obj("flows" to listOf(Flow("f").payload()), "runs" to listOf(
            obj("id" to "job", "flowId" to "f", "sessionId" to "s1", "status" to "success", "unread" to unread))))
        withController(storage = MemoryStorage().apply { this.push = push }, info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 0)
            runCurrent()
            assertTrue(push.cleared.isEmpty())
            wire.emit("sessions.changed", "flowRevision" to 1, "catalogChanged" to false)
            controller.foreground(false)
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot(true), "flowRevision" to 1)
            runCurrent()
            controller.foreground(true)
            runCurrent()
            wire.assertNoRequest()
            controller.discussionVisible(false)
            connectSession(controller, wire)
            wire.assertNoRequest()
            assertTrue(push.cleared.isEmpty())

            controller.discussionVisible(true)
            runCurrent()
            val read = wire.take("flow.read")
            assertEquals("job", read.str("runId"))
            assertTrue(push.cleared.isEmpty())
            wire.reply(read, "flow.state", "state" to snapshot(false), "flowRevision" to 2)
            runCurrent()
            assertEquals(listOf("wss://daemon.test/sos"), push.cleared)
            wire.assertNoRequest()
        }
    }

    @Test
    fun flowPushSurvivesFailedAndPartialReadsUntilTheLastUnreadResultAcrossFlows() = runTest {
        val push = FlowPush()
        fun snapshot(first: Boolean, last: Boolean) = Record(flowSnapshot + obj(
            "flows" to listOf(Flow("f").payload(), Flow("g").payload()), "runs" to listOf(
                obj("id" to "one", "flowId" to "f", "status" to "error", "unread" to first),
                obj("id" to "two", "flowId" to "g", "status" to "failure", "unread" to last),
                obj("id" to "pending", "flowId" to "g", "status" to "waiting", "humanValidation" to true,
                    "awaitingDecision" to true, "unread" to false))))
        withController(storage = MemoryStorage().apply { this.push = push }, info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot(true, true), "flowRevision" to 2)
            runCurrent()
            connectSession(controller, wire) // An unrelated conversation.
            wire.assertNoRequest()
            assertTrue(push.cleared.isEmpty())

            controller.readFlow(controller.state.value.flowState.runs.single { it.id == "one" })
            runCurrent()
            val first = wire.take("flow.read")
            assertEquals("one", first.str("runId"))
            wire.reply(first, "flow.state", "state" to snapshot(false, true), "flowRevision" to 3)
            runCurrent()
            wire.assertNoRequest()
            assertTrue(push.cleared.isEmpty())

            fun clearLast(): Record {
                controller.clearFlowNotifications(controller.state.value.flowState.clearableNotifications)
                runCurrent()
                return wire.take("flow.read").also { assertEquals("two", it.str("runId")) }
            }
            wire.reply(clearLast(), "request.failed", "error" to "Could not save")
            runCurrent()
            assertTrue(push.cleared.isEmpty())
            wire.reply(clearLast(), "flow.state", "state" to snapshot(false, false), "flowRevision" to 2)
            runCurrent()
            assertTrue(push.cleared.isEmpty())
            wire.reply(clearLast(), "flow.state", "state" to snapshot(false, false), "flowRevision" to 4)
            runCurrent()
            assertEquals(listOf("wss://daemon.test/sos"), push.cleared)
            assertTrue(controller.state.value.flowState.inbox.single().second.single().awaitingDecision)
            wire.assertNoRequest()
        }
    }

    @Test
    fun clearingNotificationsReadsOnlyTheGlobalSnapshotAndSkipsPendingAndLaterResults() = runTest {
        fun run(id: String, status: String, owner: String = "a", flow: String = "f", unread: Boolean = true) =
            obj("id" to id, "flowId" to flow, "agentId" to owner, "status" to status, "unread" to unread)
        val flows = listOf(Flow("f").payload(), Flow("g").payload())
        fun snapshot(first: Boolean, second: Boolean, late: String, other: Boolean = true) = Record(flowSnapshot + obj("flows" to flows, "runs" to listOf(
            run("two", "error", owner = "b", unread = second), run("read-elsewhere", "failure", unread = first),
            run("late", late), run("one", "running", unread = first),
            run("read", "failure", unread = false), run("queued", "queued"),
            Record(run("pending", "waiting") + obj("humanValidation" to true, "awaitingDecision" to true)),
            run("other-flow", "success", flow = "g", unread = other))))
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot(true, true, "running"), "flowRevision" to 1)
            runCurrent()
            val inbox = controller.state.value.flowState
            controller.clearFlowNotifications(listOf(inbox.runs.single { it.id == "pending" }))
            runCurrent()
            wire.assertNoRequest()
            controller.clearFlowNotifications(inbox.clearableNotifications)
            runCurrent()
            val first = wire.take("flow.read")
            assertEquals("one", first.str("runId"))
            assertEquals("running", first.str("status"))
            controller.clearFlowNotifications(inbox.clearableNotifications)
            runCurrent()
            wire.assertNoRequest()
            wire.reply(first, "flow.state", "state" to snapshot(false, true, "failure"), "flowRevision" to 2)
            runCurrent()
            assertTrue(controller.state.value.flowBusy)
            val second = wire.take("flow.read")
            assertEquals("two", second.str("runId"))
            assertEquals("error", second.str("status"))
            wire.reply(second, "flow.state", "state" to snapshot(false, false, "failure"), "flowRevision" to 3)
            runCurrent()
            val third = wire.take("flow.read")
            assertEquals("other-flow", third.str("runId"))
            val expected = snapshot(false, false, "failure", other = false)
            wire.reply(third, "flow.state", "state" to expected, "flowRevision" to 4)
            runCurrent()
            assertFalse(controller.state.value.flowBusy)
            assertEquals(expected.flowState(), controller.state.value.flowState)
            wire.assertNoRequest()
        }
    }

    @Test
    fun clearingNotificationsStopsOnFailureAndNeverContinuesOnAnotherConnection() = runTest {
        val initial = Record(flowSnapshot + obj("flows" to listOf(Flow("f").payload()), "runs" to listOf("two", "one").map {
            obj("id" to it, "flowId" to "f", "agentId" to "a", "status" to "failure", "unread" to true)
        }))
        withController(connectionCount = 2, info = flowInfo) { controller, (wire, next) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            controller.clearFlowNotifications(controller.state.value.flowState.clearableNotifications)
            runCurrent()
            wire.reply(wire.take("flow.read"), "request.failed", "error" to "Could not save")
            runCurrent()
            assertEquals("Could not save", controller.state.value.flowError)
            assertFalse(controller.state.value.flowBusy)
            assertEquals(initial.flowState(), controller.state.value.flowState)
            wire.assertNoRequest()

            controller.clearFlowNotifications(controller.state.value.flowState.clearableNotifications)
            runCurrent()
            assertEquals("one", wire.take("flow.read").str("runId"))
            controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
            runCurrent()
            next.take("session.list")
            next.reply(next.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            assertNull(controller.state.value.flowError)
            assertFalse(controller.state.value.flowBusy)
            next.assertNoRequest()
        }
    }

    @Test
    fun flowPushRenewsSupportedProfilesAndOpensInboxWithoutReadingAJob() = runTest {
        val storage = MemoryStorage()
        val endpoint = "wss://daemon.test/sos"
        val payload = obj("delivery" to "a".repeat(64), "references" to listOf("b".repeat(64)))
        var enrolled = false
        storage.push = object : ReplyPush {
            override fun prepareFlows(endpoint: String): Record? {
                assertEquals("wss://daemon.test/sos", endpoint)
                return payload.takeIf { enrolled }
            }
            override fun prepare(target: ReplyTarget): Record? = null
            override fun bind(reference: String, target: ReplyTarget) = Unit
            override fun disable(endpoint: String) = Unit
        }
        val info = Record(flowInfo + obj("flow_push" to true))
        withController(storage = storage, info = info) { controller, (wire) ->
            wire.take("session.list")
            val list = wire.take("flow.list")
            assertFalse("flowPush" in list)
            enrolled = true
            controller.flowPushRegistered("other")
            controller.flowPushRegistered(endpoint)
            runCurrent()
            wire.reply(list, "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            val subscribe = wire.take("flow.list")
            assertEquals(payload, subscribe.obj("flowPush"))
            wire.reply(subscribe, "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            controller.listFlows()
            runCurrent()
            val refresh = wire.take("flow.list")
            assertFalse("flowPush" in refresh)
            wire.reply(refresh, "flow.state", "state" to flowSnapshot, "flowRevision" to 17)
            runCurrent()
            var opened = false
            val tap = ReplyTarget(endpoint, "", flows = true, flowReference = "b".repeat(64))
            controller.openReply(tap, openInbox = { opened = true })
            runCurrent()
            val renewal = wire.take("flow.list")
            assertEquals(payload, renewal.obj("flowPush"))
            assertEquals(tap.flowReference, renewal.str("flowPushReference"))
            val result = obj("id" to "run", "sessionId" to "s1", "status" to "success", "unread" to true)
            val validation = obj("id" to "v", "sessionId" to "s2", "status" to "waiting", "humanValidation" to true,
                "awaitingDecision" to true)
            val snapshot = Record(flowSnapshot + obj("runs" to listOf(result, validation)))
            wire.reply(renewal, "flow.state", "state" to snapshot, "flowRevision" to 17)
            runCurrent()
            assertTrue(opened)
            assertTrue(controller.state.value.flowState.runs.first().unread)
            assertTrue(controller.state.value.flowState.runs.last().awaitingDecision)
            wire.assertNoRequest()
        }
        withController(storage = storage, info = flowInfo) { _, (wire) ->
            wire.take("session.list")
            assertFalse("flowPush" in wire.take("flow.list"))
        }
    }

    @Test
    fun pushOnlyOpensTheExactSessionAfterAnInFlightRefresh() = runTest {
        val tap = ReplyTarget("wss://daemon.test/sos", "", flows = true, flowReference = "c".repeat(64))
        withController(info = Record(flowInfo + obj("flow_push" to true))) { controller, (wire) ->
            wire.take("session.list")
            val initial = wire.take("flow.list")
            var opened = false
            controller.openReply(tap, openDiscussion = { opened = true }, openInbox = { fail("Unexpected Inbox") })
            runCurrent()
            wire.assertNoRequest()
            wire.reply(initial, "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            val lookup = wire.take("flow.list")
            assertEquals(tap.flowReference, lookup.str("flowPushReference"))
            val other = obj("id" to "newer", "sessionId" to "s2", "status" to "success", "unread" to true)
            val snapshot = Record(flowSnapshot + obj("runs" to flowSnapshot.items("runs") + other))
            wire.reply(lookup, "flow.chunk", "partIndex" to 0, "data" to snapshot.toString())
            wire.reply(lookup, "flow.state", "parts" to 1, "flowRevision" to 2, "flowPushRunId" to "run")
            runCurrent()
            val attach = wire.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            wire.history(attach, session("s1"), emptyList())
            runCurrent()
            wire.finishBtwList()
            assertTrue(opened)
            assertEquals("run", controller.state.value.flowRun?.id)
            wire.assertNoRequest()
        }
    }

    @Test
    fun tappingDualDeliveryWhileRestoringTheJobDoesNotAcknowledgeIt() = runTest {
        val tap = ReplyTarget("wss://daemon.test/sos", "", flows = true, flowReference = "e".repeat(64))
        withController(info = Record(flowInfo + obj("flow_push" to true))) { controller, (wire) ->
            wire.take("session.list")
            val initial = wire.take("flow.list")
            controller.task { controller.attach("s1") }
            runCurrent()
            val attach = wire.take("session.attach")
            var opened = false
            controller.openReply(tap, openInbox = { opened = true })
            runCurrent()
            val result = obj("id" to "run", "sessionId" to "s1", "status" to "success", "unread" to true)
            val snapshot = Record(flowSnapshot + obj("runs" to listOf(result)))
            wire.reply(initial, "flow.state", "state" to snapshot, "flowRevision" to 1)
            wire.history(attach, session("s1"), emptyList())
            runCurrent()
            val requests = wire.drain()
            assertEquals(listOf("btw.list", "flow.list"), requests.map { it.kind }.sorted())
            wire.reply(requests.single { it.kind == "flow.list" }, "flow.state", "state" to snapshot, "flowRevision" to 1)
            runCurrent()
            assertTrue(opened)
            wire.assertNoRequest()
            controller.discussionVisible(true)
            runCurrent()
            assertEquals("run", wire.take("flow.read").str("runId"))
        }
    }

    @Test
    fun validationOrMissingFlowTargetsAlwaysOpenInbox() = runTest {
        val tap = ReplyTarget("wss://daemon.test/sos", "", flows = true, flowReference = "d".repeat(64))
        withController(info = Record(flowInfo + obj("flow_push" to true))) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            val validation = obj("id" to "v", "sessionId" to "s2", "humanValidation" to true, "awaitingDecision" to true)
            val snapshot = Record(flowSnapshot + obj("runs" to listOf(validation)))
            for (id in listOf("v", "deleted")) {
                var opened = false
                controller.openReply(tap, openInbox = { opened = true })
                runCurrent()
                wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot, "flowRevision" to 2, "flowPushRunId" to id)
                runCurrent()
                assertTrue(opened)
                wire.assertNoRequest()
            }
        }
    }

    @Test
    fun flowCommandsAreCapabilityGatedAndUseOnlyDaemonIdentifiers() = runTest {
        withController { controller, (wire) ->
            assertFalse(controller.state.value.agentFlows)
            controller.listFlows()
            controller.saveFlow(Flow())
            wire.emit("sessions.changed", "flowRevision" to 1)
            runCurrent()
            wire.assertNoRequest()
        }
        withController(info = flowInfo) { controller, (wire) ->
            assertTrue(controller.state.value.agentFlows)
            assertTrue(wire.take("session.list").flag("watch"))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            val source = FlowAgent(id = "a", instructions = "Implement", notify = true)
            val review = FlowAgent(id = "b", instructions = "Review", mode = "sane", notifyFailure = true, policy = "minimum",
                rules = listOf(FlowRule("a", "contains", 2, "done", true)))
            val flow = Flow(name = "Develop", stages = listOf(listOf(source), listOf(review)))
            var savedId = ""
            controller.saveFlow(flow) { savedId = it }
            runCurrent()
            val save = wire.take("flow.save")
            assertFalse("workspace" in save)
            val definition = save.obj("flow")
            assertFalse("paused" in definition)
            assertEquals("", definition.str("id"))
            val agents = definition.getValue("stages").jsonArray.map { it.jsonArray.single().jsonObject }
            assertEquals(listOf("slop", "sane"), agents.map { it.str("mode") })
            assertEquals(listOf("flow", "flow"), agents.map { it.str("scope") })
            val legacy = Record(definition + obj("paused" to true))
            val saved = obj("flows" to listOf(legacy), "tasks" to emptyList<Record>(), "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
            assertEquals("", savedId)
            wire.reply(save, "flow.state", "flowId" to "f", "flowRevision" to 2, "state" to saved)
            runCurrent()
            assertEquals("f", savedId)
            assertEquals(flow, controller.state.value.flowState.flows.single())
            var submitted = false
            controller.submitFlow("f", "  implement  ") { submitted = true }
            controller.submitFlow("f", "duplicate")
            runCurrent()
            val submit = wire.take("flow.submit")
            assertEquals("f", submit.str("flowId"))
            assertEquals("implement", submit.str("request"))
            assertFalse("taskNumber" in submit)
            assertFalse("mode" in submit)
            assertFalse("workspace" in submit)
            wire.assertNoRequest()
            wire.reply(submit, "request.failed", "error" to "No provider")
            runCurrent()
            assertFalse(submitted)
            assertEquals("No provider", controller.state.value.flowError)
            assertFalse(controller.state.value.flowBusy)
            assertEquals("", controller.state.value.failure)
            controller.readFlow(FlowRun(id = "run", status = "success", unread = true))
            runCurrent()
            val read = wire.take("flow.read")
            assertEquals("run", read.str("runId"))
            assertEquals("success", read.str("status"))
            wire.reply(read, "flow.state", "flowRevision" to 3, "state" to saved)
            runCurrent()
            assertNull(controller.state.value.flowError)
        }
    }

    @Test
    fun agentMemoryUsesTheFlowSnapshotAndNeverChangesTheConversation() = runTest {
        val info = Record(flowInfo + obj("memoryMode" to "read_write"))
        val build = FlowAgent(id = "a", name = "Build", instructions = "Build it.")
        val review = build.copy(id = "b", name = "Review", mode = "sane")
        val flow = Flow("f", "Delivery", listOf(listOf(build, review)))
        withController(info = info) { controller, (wire) ->
            wire.take("session.list")
            val initial = Record(flowSnapshot + obj("flows" to listOf(flow.payload()), "defaultMemoryMode" to "read_only"))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            val state = controller.state.value.flowState
            assertEquals(MemoryMode.READ_ONLY, state.defaultMemoryMode)
            val draft = FlowDraft(state.flows.single())
            draft.select(review.id)
            draft.update(draft.agent.copy(memoryMode = MemoryMode.OFF))
            wire.assertNoRequest()
            controller.saveFlow(assertNotNull(draft.prepareSave(modelSelection = false)))
            runCurrent()
            val save = wire.take("flow.save")
            val definition = save.obj("flow")
            assertTrue(definition.flag("memorySupport"))
            val (input, a, b) = definition.getValue("stages").jsonArray.single().jsonArray.map { it.jsonObject }
            assertFalse("memoryMode" in input || "memoryMode" in a)
            assertEquals("off", b.str("memoryMode"))
            val saved = Record(initial + obj("flows" to listOf(definition), "defaultMemoryMode" to "read_write"))
            wire.reply(save, "flow.state", "state" to saved, "flowRevision" to 2)
            runCurrent()
            val reopened = controller.state.value.flowState
            assertEquals(MemoryMode.READ_WRITE, reopened.defaultMemoryMode)
            assertEquals(listOf(null, null, MemoryMode.OFF), reopened.flows.single().stages.single().map { it.memoryMode })
            assertEquals(info, controller.state.value.info)
            wire.assertNoRequest()
        }
        withController(info = info) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            assertNull(controller.state.value.flowState.defaultMemoryMode)
            controller.saveFlow(flow.copy(stages = listOf(listOf(build.copy(memoryMode = MemoryMode.READ_ONLY)))))
            runCurrent()
            wire.assertNoRequest()
            assertNotNull(controller.state.value.flowError)
            controller.saveFlow(flow)
            runCurrent()
            assertFalse("memorySupport" in wire.take("flow.save").obj("flow"))
        }
    }

    @Test
    fun agentReasoningUsesTheExplicitModelWithoutChangingTheConversation() = runTest {
        val selection = ModelSelection("custom-provider", "shared")
        val agent = FlowAgent(id = "a", selection = selection)
        val flow = Flow(name = "Delivery", stages = listOf(listOf(agent)))
        val info = Record(flowInfo + obj("flow_model_selection" to true, "provider" to "openai", "model" to "shared",
            "context_limit" to 80_000, "reasoning" to "high", "reasoning_levels" to listOf("low", "high")))
        withController(info = info) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            assertTrue(controller.state.value.flowModelSelection)
            for (provider in listOf("openai", selection.provider)) {
                val levels = async { runCatching { controller.reasoningLevels(selection, forFlow = true) } }
                runCurrent()
                val request = wire.take("reasoning.list")
                assertEquals(selection.provider, request.str("provider"))
                assertEquals(selection.model, request.str("model"))
                wire.reply(request, "reasoning.listed", "provider" to provider, "model" to "shared", "levels" to emptyList<String>())
                if (provider == selection.provider) assertEquals(emptyList(), levels.await().getOrThrow())
                else assertTrue(levels.await().isFailure)
            }
            controller.saveFlow(flow)
            runCurrent()
            val save = wire.take("flow.save")
            assertEquals(flow.payload(), save.obj("flow"))
            wire.reply(save, "flow.state", "state" to flowSnapshot, "flowRevision" to 2)
            runCurrent()
            assertEquals(info, controller.state.value.info)
            wire.assertNoRequest()
        }
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            assertFalse(controller.state.value.flowModelSelection)
            assertFailsWith<IllegalStateException> { controller.reasoningLevels(selection, forFlow = true) }
            controller.saveFlow(flow)
            runCurrent()
            assertNotNull(controller.state.value.flowError)
            wire.assertNoRequest()
        }
    }

    @Test
    fun crewmateCheckWritesRequireSupportAndDoNotAssignAnOwner() = runTest {
        val draft = FlowDraft(Flow(id = "f", name = "Delivery", crewmateId = "crew"))
        draft.insert(FlowNodeKind.CREWMATE_CHECK)
        val edited = draft.flow
        draft.remove()
        for (supported in listOf(false, true)) {
            val info = Record(flowInfo + obj("flow_crewmate_check" to supported))
            withController(info = info) { controller, (wire) ->
                wire.take("session.list")
                wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
                runCurrent()
                wire.emit(obj("type" to "session.reset"))
                runCurrent()
                assertEquals(supported, controller.state.value.flowCrewmateCheck)
                for ((i, edit) in listOf(edited, draft.flow).withIndex()) {
                    controller.saveFlow(edit)
                    runCurrent()
                    if (supported) {
                        val save = wire.take("flow.save")
                        assertTrue(save.obj("flow").flag("crewmateCheckSupport"))
                        assertFalse("crewmateId" in save.obj("flow"))
                        wire.reply(save, "flow.state", "state" to flowSnapshot, "flowRevision" to (i + 2))
                        runCurrent()
                    } else {
                        wire.assertNoRequest()
                        assertNotNull(controller.state.value.flowError)
                    }
                }
                controller.disconnect().join()
                assertFalse(controller.state.value.flowCrewmateCheck)
            }
        }
    }

    @Test
    fun switchSavesRequireTheDaemonCapabilityEvenWhenRemovingTheLastSwitch() = runTest {
        val draft = FlowDraft(Flow(name = "Delivery"))
        draft.insert(FlowNodeKind.SWITCH)
        val flow = draft.flow
        draft.remove()
        for (supported in listOf(false, true)) {
            val info = if (supported) Record(flowInfo + obj("flow_switch" to true)) else flowInfo
            withController(info = info) { controller, (wire) ->
                wire.take("session.list")
                wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
                runCurrent()
                wire.emit(obj("type" to "session.reset"))
                runCurrent()
                assertEquals(supported, controller.state.value.flowSwitch)
                for ((i, edit) in listOf(flow, draft.flow).withIndex()) {
                    controller.saveFlow(edit)
                    runCurrent()
                    if (supported) {
                        val save = wire.take("flow.save")
                        assertTrue(save.obj("flow").flag("switchSupport"))
                        wire.reply(save, "flow.state", "state" to flowSnapshot, "flowRevision" to (i + 2))
                        runCurrent()
                    } else {
                        wire.assertNoRequest()
                        assertNotNull(controller.state.value.flowError)
                    }
                }
                controller.disconnect().join()
                assertFalse(controller.state.value.flowSwitch)
            }
        }
    }

    @Test
    fun timerSavesRequireTheSeparateTimerCapability() = runTest {
        val group = TriggerGroup(children = listOf(TriggerCondition("source", "success"))).addTimer().group(0)
        val flow = Flow(id = "f", graph = true, stages = listOf(listOf(FlowAgent(id = "agent", trigger = group))))
        val triggerInfo = Record(flowInfo + obj("flow_triggers" to true))
        for (supported in listOf(false, true)) {
            val info = if (supported) Record(triggerInfo + obj("flow_timers" to true)) else triggerInfo
            withController(info = info) { controller, (wire) ->
                wire.take("session.list")
                wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
                runCurrent()
                wire.emit(obj("type" to "session.reset"))
                runCurrent()
                assertTrue(controller.state.value.flowTriggers)
                assertEquals(supported, controller.state.value.flowTimers)
                controller.saveFlow(flow)
                runCurrent()
                if (supported) {
                    val save = wire.take("flow.save")
                    assertEquals(flow.payload(), save.obj("flow"))
                    wire.reply(save, "flow.state", "state" to flowSnapshot, "flowRevision" to 2)
                    runCurrent()
                } else {
                    wire.assertNoRequest()
                    assertNotNull(controller.state.value.flowError)
                }
            }
        }
    }

    @Test
    fun triggersSendOnlyTheExactConfirmedBatchAndRequireDaemonSupport() = runTest {
        val result = TriggerCondition("a", "success", 1, "Build", "bot", "cyan", received = 2, satisfied = true)
        val group = TriggerGroup("and", listOf(result, TriggerCondition("r", "finished")))
        val agent = FlowAgent(id = "b", policy = "any", rules = listOf(FlowRule("a"), FlowRule("r", "finished")), trigger = group)
        val flow = Flow(id = "f", graph = true, stages = listOf(listOf(agent)))
        val progress = obj("op" to "and", "satisfied" to false, "children" to listOf(
            obj("agentId" to "a", "event" to "success", "count" to 1, "name" to "Build", "icon" to "bot",
                "color" to "cyan", "received" to 2, "satisfied" to true), group.children[1].payload()))
        val batch = obj("flowId" to "f", "agentId" to "b", "agentName" to "Ship", "provider" to "openai", "version" to 3,
            "taskId" to "", "runIds" to listOf("r2", "r1"), "trigger" to progress, "hint" to "Need Review.", "canTrigger" to true)
        val sources = listOf(1, 2).map { number ->
            obj("id" to "r$number", "flowId" to "f", "taskId" to "$number", "agentId" to "a", "agentName" to "Build",
                "status" to "success", "flowVersion" to number, "runNumber" to number)
        }
        val queue = obj("flowId" to "f", "agentId" to "b", "sourceId" to "a", "runIds" to listOf("r2", "r1"))
        val snapshot = Record(flowSnapshot + obj("batches" to listOf(batch), "runs" to sources, "queues" to listOf(queue)))
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot, "flowRevision" to 1)
            runCurrent()
            assertFalse(controller.state.value.flowTriggers)
            controller.saveFlow(flow)
            controller.triggerFlow(controller.state.value.flowState.batches.single())
            runCurrent()
            wire.assertNoRequest()
            assertNotNull(controller.state.value.flowError)
        }
        withController(info = Record(flowInfo + obj("flow_triggers" to true))) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            assertTrue(controller.state.value.flowTriggers)
            controller.saveFlow(flow)
            runCurrent()
            val save = wire.take("flow.save")
            val saved = save.obj("flow").getValue("stages").jsonArray.single().jsonArray.single().jsonObject.obj("trigger")
            assertEquals(obj("agentId" to "a", "event" to "success", "count" to 1), saved.items("children").first())
            wire.reply(save, "flow.state", "state" to snapshot, "flowRevision" to 2)
            runCurrent()
            val index = FlowActivityIndex(controller.state.value.flowState, flow.copy(version = 3))
            val pending = index.batches.getValue("b").single()
            assertEquals(mapOf("b" to 2), index.pendingCounts)
            assertEquals(listOf("Build #2 · Flow v2", "Build #1 · Flow v1"), pending.runIds.map { index.byId.getValue(it).label })
            assertEquals(FlowBatch("f", "b", "Ship", 3, "openai", "", listOf("r2", "r1"), group, "Need Review.", true), pending)
            controller.triggerFlow(pending.copy(version = 2))
            controller.triggerFlow(pending.copy(runIds = pending.runIds.reversed()))
            controller.triggerFlow(pending.copy(canTrigger = false))
            runCurrent()
            wire.assertNoRequest()
            controller.triggerFlow(pending)
            controller.triggerFlow(pending)
            runCurrent()
            val message = wire.take("flow.trigger")
            assertEquals(obj("type" to "flow.trigger", "requestId" to message.str("requestId"), "flowId" to "f",
                "agentId" to "b", "runIds" to listOf("r2", "r1")), message)
            wire.assertNoRequest()
            val manual = obj("id" to "r3", "flowId" to "f", "agentId" to "b", "taskId" to "1", "parents" to pending.runIds,
                "manual" to true, "runNumber" to 1, "flowVersion" to 3)
            val next = Record(flowSnapshot + obj("runs" to sources + listOf(manual), "queues" to emptyList<Record>()))
            wire.reply(message, "flow.state", "state" to next, "flowRevision" to 3)
            runCurrent()
            assertTrue(controller.state.value.flowState.batches.isEmpty())
            val child = controller.state.value.flowState.runs.single { it.manual }
            assertEquals("#1 · Flow v3 · Manual", child.numberLabel)
            assertEquals(pending.runIds, child.parents)
            controller.triggerFlow(pending)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun retentionRequiresCapabilityAndSeparateValidDurations() = runTest {
        val saved = FlowRetention(JobAge(30, "days"), false)
        val initial = RetentionDraft(saved)
        assertEquals("Off", saved.label)
        val manual = initial.copy(amount = "7")
        val draft = initial.copy(amount = "1", unit = "months", automatic = true)
        assertEquals("7 days", manual.age?.label)
        assertEquals("On · 1 month", draft.policy?.label)
        assertEquals(saved, initial.policy)
        assertEquals(9999, draft.copy(amount = "9999").age?.amount)
        for (invalid in listOf("", "0", "10000", "-1", "+1", "1.5", "1e3")) assertNull(draft.copy(amount = invalid).policy)
        assertNull(draft.copy(unit = "years").age)
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            assertFalse(controller.state.value.flowRetention)
            assertNull(controller.state.value.flowState.retention)
            controller.saveFlowRetention(saved) { fail() }
            controller.purgeFlowConversations(saved.age) { fail() }
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun retentionSavesOnlyAfterAckAndPurgesUsingTheConfirmedAgeAndReturnedCount() = runTest {
        withController(info = Record(flowInfo + obj("flow_retention" to true))) { controller, (wire) ->
            wire.take("session.list")
            val off = obj("amount" to 30, "unit" to "days", "automatic" to false)
            val on = obj("amount" to 3, "unit" to "months", "automatic" to true)
            val initial = Record(flowSnapshot + obj("retention" to off))
            val saved = Record(flowSnapshot + obj("retention" to on))
            val empty = obj("retention" to on, "flows" to emptyList<Record>(), "tasks" to emptyList<Record>(),
                "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            val policy = FlowRetention(JobAge(3, "months"), true)
            val manual = JobAge(7, "days")
            controller.saveFlowRetention(policy.copy(age = JobAge(0, "days"))) { fail() }
            controller.purgeFlowConversations(JobAge(10000, "months")) { fail() }
            runCurrent()
            wire.assertNoRequest()

            var acknowledged = false
            controller.saveFlowRetention(policy) { acknowledged = true }
            runCurrent()
            val save = wire.take("flow.retention")
            assertEquals(Record(on + obj("type" to "flow.retention", "requestId" to save.str("requestId"))), save)
            assertFalse(acknowledged)
            assertEquals(initial.flowState(), controller.state.value.flowState)
            wire.reply(save, "flow.state", "flowRevision" to 2, "state" to saved)
            runCurrent()
            assertTrue(acknowledged)
            assertEquals(policy, controller.state.value.flowState.retention)

            val results = mutableListOf<String>()
            controller.purgeFlowConversations(manual) { results.add(purgeResult(it)) }
            controller.purgeFlowConversations(manual) { fail() }
            runCurrent()
            val purge = wire.take("flow.purge")
            assertEquals(obj("type" to "flow.purge", "requestId" to purge.str("requestId"), "amount" to 7, "unit" to "days", "confirmed" to true), purge)
            wire.assertNoRequest()
            wire.reply(purge, "flow.chunk", "partIndex" to 0, "data" to empty.toString())
            runCurrent()
            assertEquals(saved.flowState(), controller.state.value.flowState)
            assertTrue(results.isEmpty())
            // The global count includes retired jobs not present on this dashboard.
            wire.reply(purge, "flow.state", "parts" to 1, "flowRevision" to 3, "deleted" to 4)
            runCurrent()
            assertEquals(empty.flowState(), controller.state.value.flowState)
            assertEquals("Deleted 4 job conversations.", results.single())
            controller.purgeFlowConversations(manual) { results.add(purgeResult(it)) }
            runCurrent()
            wire.reply(wire.take("flow.purge"), "flow.state", "flowRevision" to 3, "state" to empty, "deleted" to 0)
            runCurrent()
            assertEquals("No conversations to delete.", results.last())
            assertEquals("Deleted 1 job conversation.", purgeResult(1))

            controller.purgeFlowConversations(manual) { fail() }
            runCurrent()
            wire.reply(wire.take("flow.purge"), "flow.state", "flowRevision" to 3, "state" to empty)
            runCurrent()
            assertEquals("Missing deletion count.", controller.state.value.flowError)

            controller.purgeFlowConversations(manual) { fail() }
            runCurrent()
            val failed = wire.take("flow.purge")
            val changed = Record(empty + obj("retention" to off, "retentionError" to "Automatic deletion failed."))
            wire.emit("sessions.changed", "flowRevision" to 4, "catalogChanged" to false)
            runCurrent()
            wire.reply(failed, "request.failed", "error" to "Deletion failed.")
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "flowRevision" to 4, "state" to changed)
            runCurrent()
            assertEquals("Deletion failed.", controller.state.value.flowError)
            assertEquals("Off", controller.state.value.flowState.retention?.label)
            assertEquals("Automatic deletion failed.", controller.state.value.flowState.retentionError)
            wire.assertNoRequest()
        }
    }

    @Test
    fun flowSharingRequiresExplicitSupportAndBoundsTheTrimmedString() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            assertFalse(controller.state.value.flowSharing)
            controller.exportFlow("f", { fail(it) }) { fail() }
            controller.importFlow("SOSF1:abc", { fail(it) }) { fail() }
            runCurrent()
            wire.assertNoRequest()
        }
        withController(info = obj("agent_flows" to true, "flow_sharing" to true)) { controller, (wire) ->
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            assertTrue(controller.state.value.flowSharing)
            val limit = "SOSF1:".padEnd(512 * 1024, 'x')
            val errors = mutableListOf<String>()
            for (invalid in listOf(" \n", limit + "x", limit.dropLast(1) + "é")) {
                controller.importFlow(invalid, { errors += it }) { fail() }
                runCurrent()
            }
            assertEquals(3, errors.size)
            wire.assertNoRequest()
            controller.importFlow("\n$limit ", { fail(it) }) { fail() }
            runCurrent()
            assertEquals(limit, wire.take("flow.import").str("blueprint"))
        }
    }

    @Test
    fun sharingUsesOnlyAnOpaqueStringAndSelectsTheConfirmedCopyWithoutStartingWork() = runTest {
        withController(info = obj("agent_flows" to true, "flow_sharing" to true)) { controller, (wire) ->
            val original = Flow("f", "Shipping")
            val initial = Record(flowSnapshot + obj("flows" to listOf(original.payload())))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            var exported = ""
            controller.exportFlow("f", { fail(it) }) { exported = it }
            runCurrent()
            val export = wire.take("flow.export")
            assertEquals(obj("type" to "flow.export", "requestId" to export.str("requestId"), "flowId" to "f"), export)
            wire.reply(export, "flow.chunk", "partIndex" to 0, "data" to initial.toString())
            wire.reply(export, "flow.state", "flowId" to "f", "flowRevision" to 1, "parts" to 1, "blueprint" to "SOSF1:abc-_XYZ")
            runCurrent()
            assertEquals("SOSF1:abc-_XYZ", exported)
            var selected = ""
            var error = ""
            controller.importFlow("incomplete", { error = it }) { selected = it }
            runCurrent()
            wire.reply(wire.take("flow.import"), "request.failed", "error" to "Incomplete flow string.")
            runCurrent()
            assertEquals("Incomplete flow string.", error)
            assertEquals("", selected)
            assertNull(controller.state.value.flowError)
            assertEquals(initial.flowState(), controller.state.value.flowState)
            repeat(2) { controller.importFlow(" \n$exported\t", { fail(it) }) { selected = it } }
            runCurrent()
            val request = wire.take("flow.import")
            assertEquals(obj("type" to "flow.import", "requestId" to request.str("requestId"), "blueprint" to exported), request)
            val copy = original.copy(id = "copy")
            val updated = Record(initial + obj("flows" to listOf(original.payload(), copy.payload())))
            wire.reply(request, "flow.state", "flowId" to "copy", "flowRevision" to 2, "state" to updated)
            runCurrent()
            assertEquals("copy", selected)
            assertEquals(updated.flowState(), controller.state.value.flowState)
            wire.assertNoRequest()
        }
    }

    @Test
    fun removingAFlowRequiresCurrentDaemonApprovalAndKeepsTheAttachedConversation() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            val flow = Flow("f", "Delivery", canDelete = true)
            assertFalse("canDelete" in flow.payload())
            val allowed = Record(flow.payload() + obj("canDelete" to true))
            val blocked = Record(flow.payload() + obj("canDelete" to false))
            val legacy = Flow("other", "Other").payload()
            val initial = Record(flowSnapshot + obj("flows" to listOf(blocked, legacy)))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            val locked = controller.state.value.flowState.flows
            assertTrue(locked.none { it.canDelete })
            locked.forEach(controller::removeFlow)
            controller.removeFlow(flow)
            runCurrent()
            wire.assertNoRequest()

            val result = obj("id" to "run", "flowId" to "f", "sessionId" to "s1", "status" to "success", "unread" to true)
            val ready = Record(flowSnapshot + obj("flows" to listOf(allowed), "runs" to listOf(result)))
            wire.emit("sessions.changed", "flowRevision" to 2, "catalogChanged" to false)
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "state" to ready, "flowRevision" to 2)
            runCurrent()
            controller.discussionVisible(false)
            val message = connectSession(controller, wire)
            assertEquals(flow, controller.state.value.flowState.inbox.single().first)
            controller.removeFlow(flow)
            controller.removeFlow(flow)
            runCurrent()
            val request = wire.take("flow.remove")
            assertEquals(obj("type" to "flow.remove", "requestId" to request.str("requestId"), "flowId" to "f"), request)
            assertTrue(controller.state.value.updatingFlow)
            wire.assertNoRequest()
            wire.emit("sessions.changed", "flowRevision" to 3, "catalogChanged" to false)
            runCurrent()
            wire.reply(request, "request.failed", "error" to "Flow is in use")
            runCurrent()
            assertEquals(ready.flowState(), controller.state.value.flowState)
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 3)
            runCurrent()
            assertEquals("Flow is in use", controller.state.value.flowError)
            assertEquals(initial.flowState(), controller.state.value.flowState)
            assertFalse(controller.state.value.flowBusy)

            controller.removeFlow(flow)
            runCurrent()
            wire.assertNoRequest()
            wire.emit("sessions.changed", "flowRevision" to 4, "catalogChanged" to false)
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "state" to ready, "flowRevision" to 4)
            runCurrent()
            controller.removeFlow(flow)
            runCurrent()
            val empty = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(),
                "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
            wire.reply(wire.take("flow.remove"), "flow.state", "flowId" to "f", "flowRevision" to 5, "state" to empty)
            runCurrent()
            val state = controller.state.value
            assertNull(state.flowError)
            assertEquals(FlowState(), state.flowState)
            assertTrue(state.flowState.inbox.isEmpty())
            assertNull(state.flowRun)
            assertEquals("s1", state.sessionId)
            assertEquals(message, state.records.single())
            controller.removeFlow(flow)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun deletingAJobUsesDaemonEligibilityAndKeepsTheAttachedConversation() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            val kept = listOf(obj("id" to "legacy"), obj("id" to "blocked", "canDelete" to false))
            val run = obj("id" to "run", "sessionId" to "s1", "status" to "success", "canDelete" to true, "unread" to true)
            val initial = Record(flowSnapshot + obj("runs" to kept + run))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            controller.discussionVisible(false)
            val message = connectSession(controller, wire)
            assertTrue(assertNotNull(controller.state.value.flowRun).canDelete)
            controller.deleteFlowRun("legacy")
            controller.deleteFlowRun("blocked")
            runCurrent()
            wire.assertNoRequest()

            controller.deleteFlowRun("run")
            runCurrent()
            val request = wire.take("flow.delete")
            assertEquals(obj("type" to "flow.delete", "requestId" to request.str("requestId"), "runId" to "run"), request)
            assertTrue(controller.state.value.flowBusy)
            controller.deleteFlowRun("run")
            runCurrent()
            wire.assertNoRequest()
            wire.reply(request, "request.failed", "error" to "Job is in use")
            runCurrent()
            assertEquals("Job is in use", controller.state.value.flowError)
            assertEquals(initial.flowState(), controller.state.value.flowState)
            assertFalse(controller.state.value.flowBusy)

            controller.deleteFlowRun("run")
            runCurrent()
            val updated = Record(initial + obj("runs" to kept, "queues" to emptyList<Record>()))
            wire.reply(wire.take("flow.delete"), "flow.state", "state" to updated, "flowRevision" to 2)
            runCurrent()
            val state = controller.state.value
            assertNull(state.flowError)
            assertEquals(updated.flowState(), state.flowState)
            assertNull(state.flowRun)
            assertEquals("s1", state.sessionId)
            assertEquals(message, state.records.single())
            controller.deleteFlowRun("run")
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun selectedJobsDeleteOneAtATimeAndStopOnFailureOrChangedEligibility() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            fun snapshot(vararg ids: String, blocked: String = "") = Record(flowSnapshot + obj("runs" to ids.map {
                obj("id" to it, "canDelete" to (it != blocked))
            }))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot("a", "b", "c"), "flowRevision" to 1)
            runCurrent()
            var completed = false
            controller.deleteFlowRuns(setOf("a", "missing"))
            runCurrent()
            wire.assertNoRequest()
            controller.deleteFlowRuns(setOf("a", "b", "c")) { completed = true }
            runCurrent()
            val first = wire.take("flow.delete")
            assertEquals("a", first.str("runId"))
            wire.assertNoRequest()
            val remaining = snapshot("b", "c")
            wire.reply(first, "flow.state", "state" to remaining, "flowRevision" to 2)
            runCurrent()
            assertTrue(controller.state.value.flowBusy)
            assertFalse(completed)
            val second = wire.take("flow.delete")
            assertEquals("b", second.str("runId"))
            wire.reply(second, "request.failed", "error" to "Job is in use")
            runCurrent()
            wire.assertNoRequest()
            assertFalse(completed)
            assertEquals("Job is in use", controller.state.value.flowError)
            assertEquals(remaining.flowState(), controller.state.value.flowState)

            controller.deleteFlowRuns(setOf("b", "c")) { completed = true }
            runCurrent()
            val retry = wire.take("flow.delete")
            assertEquals("b", retry.str("runId"))
            wire.reply(retry, "flow.state", "state" to snapshot("c", blocked = "c"), "flowRevision" to 3)
            runCurrent()
            wire.assertNoRequest()
            assertFalse(completed)
            assertNotNull(controller.state.value.flowError)
            assertFalse(controller.state.value.flowBusy)
        }
    }

    @Test
    fun deletingFailuresStopsIfTheNextJobSucceededElsewhere() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            val agent = FlowAgent(id = "build")
            val flow = Flow("f", "Delivery", listOf(listOf(agent)))
            fun job(id: String, status: String) = obj("id" to id, "flowId" to flow.id, "agentId" to agent.id,
                "status" to status, "canDelete" to true)
            fun snapshot(vararg jobs: Record) = Record(flowSnapshot + obj("flows" to listOf(flow.payload()), "runs" to jobs.toList()))
            val initial = snapshot(job("a", "failure"), job("b", "failure"))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to initial, "flowRevision" to 1)
            runCurrent()
            val selection = FlowJobSelection(FlowJobTabKey(flow.id, agent.id, "failure"))
            controller.deleteFlowRuns(setOf("a", "b"), selection::visibleRuns)
            runCurrent()
            val first = wire.take("flow.delete")
            assertEquals("a", first.str("runId"))
            wire.reply(first, "flow.state", "state" to snapshot(job("b", "success")), "flowRevision" to 2)
            runCurrent()
            wire.assertNoRequest()
            assertNotNull(controller.state.value.flowError)
        }
    }

    @Test
    fun watchedFlowRevisionsCoalesceAndIncompleteSnapshotsNeverReplaceState() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            val list = wire.take("flow.list")
            val json = flowSnapshot.toString()
            wire.reply(list, "flow.chunk", "partIndex" to 0, "data" to json.take(20))
            wire.emit("flow.chunk", "requestId" to "another", "partIndex" to 1, "data" to "wrong")
            wire.reply(list, "flow.chunk", "partIndex" to 1, "data" to json.drop(20))
            controller.stopWatchingSessions()
            runCurrent()
            assertTrue(controller.state.value.flowBusy)
            assertEquals(FlowState(), controller.state.value.flowState)
            wire.assertNoRequest()
            wire.reply(list, "flow.state", "parts" to 2, "flowRevision" to 7)
            runCurrent()
            val current = controller.state.value.flowState
            assertEquals(listOf("first"), current.runs.single().parents)
            assertEquals(listOf("run"), current.queues.single().runIds)
            assertEquals("Implement", current.tasks.single().request)
            wire.emit("sessions.changed", "flowRevision" to 7)
            runCurrent()
            wire.assertNoRequest()
            wire.emit("sessions.changed", "flowRevision" to 8, "catalogChanged" to false)
            runCurrent()
            val refresh = wire.take("flow.list")
            wire.emit("sessions.changed", "flowRevision" to 9)
            wire.emit("sessions.changed", "flowRevision" to 10)
            runCurrent()
            wire.assertNoRequest()
            wire.reply(refresh, "flow.state", "state" to flowSnapshot, "flowRevision" to 8)
            runCurrent()
            val latest = wire.take("flow.list")
            wire.assertNoRequest()
            wire.reply(latest, "flow.chunk", "partIndex" to 0, "data" to "{}")
            wire.reply(latest, "flow.state", "parts" to 2, "flowRevision" to 10)
            runCurrent()
            assertEquals("Incomplete flow state.", controller.state.value.flowError)
            assertEquals(current, controller.state.value.flowState)
            controller.listFlows()
            runCurrent()
            val retry = wire.take("flow.list")
            wire.reply(retry, "flow.chunk", "partIndex" to 1, "data" to json)
            wire.reply(retry, "flow.state", "parts" to 1, "flowRevision" to 10)
            runCurrent()
            assertEquals("Invalid flow fragment.", controller.state.value.flowError)
            assertEquals(current, controller.state.value.flowState)
            assertTrue(controller.state.value.connected)
            controller.disconnect().join()
            assertEquals(FlowState(), controller.state.value.flowState)
            assertFalse(controller.state.value.agentFlows)
            assertNull(controller.state.value.flowError)
        }
    }

    @Test
    fun validationPreviewsOnlyTheAttachedCheckoutWithoutAChatTurn() = runTest {
        val text = "[Image](out/a.png) [Demo](out/demo.mp4) [Again](out/a.png) [Notes](notes.md) [Bad](../bad.png)"
        val earlier = obj("agentName" to "Plan", "status" to "success", "output" to text)
        val latest = Record(earlier + obj("agentName" to "Build", "sourceWorkspace" to "/branch"))
        val job = obj("id" to "gate", "sessionId" to "s1", "humanValidation" to true, "status" to "waiting",
            "awaitingDecision" to true, "validationContext" to obj("task" to "Check", "outputs" to listOf(earlier, latest)))
        val info = Record(flowInfo + obj("flow_human_validation" to true, "workspace" to "/main"))
        withController(info = info) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to Record(flowSnapshot + obj("runs" to listOf(job))), "flowRevision" to 1)
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList(), info = obj("workspace" to "/branch"))
            runCurrent()
            wire.finishBtwList()
            val state = controller.state.value
            val context = assertNotNull(state.waitingValidation?.validationContext)
            assertTrue(state.records.isEmpty())
            assertFalse(state.canPreviewOutput(context.previous.single()))
            assertTrue(state.canPreviewOutput(context.latest))
            val main = state.copy(info = obj("workspace" to "/main"))
            assertTrue(main.canPreviewOutput(context.previous.single()))
            assertFalse(main.canPreviewOutput(context.latest))
            for (blocked in listOf(state.copy(session = obj("id" to "s1", "frozen" to true)),
                state.copy(session = obj("id" to "s1", "workspace" to "/other")), state.copy(restoring = true),
                state.copy(info = obj("workspace" to "/branch", "implementation_view" to true)))) {
                assertFalse(blocked.canPreviewOutput(context.latest))
            }
            val files = controller.workspaceFiles(assertNotNull(state.workspaceTarget))
            val markdown = MarkdownCache()
            val links = markdown.workspaceLinks(context.latest.output)
            val selection = assertNotNull(files.outputSelection(text, links[2], markdown))
            assertEquals(2, selection.index)
            assertEquals(listOf("a.png", "demo.mp4", "a.png", "notes.md"), selection.files.map { it.name })
            wire.assertNoRequest()
            val open = async { assertNotNull(selection.files[1].video).invoke() }
            runCurrent()
            val request = wire.take("workspace.file")
            assertEquals("s1", request.str("sessionId"))
            assertEquals("out/demo.mp4", request.str("path"))
            wire.reply(request, "workspace.file_chunk", "size" to 2, "data" to "YWI=", "device" to 1, "inode" to 3, "mtime" to 8)
            assertEquals("video/mp4", open.await().mime)
            controller.task { controller.attach("other") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("other"), emptyList(), info = obj("workspace" to "/branch"))
            runCurrent()
            wire.finishBtwList()
            assertFailsWith<IllegalStateException> { selection.files.last().load() }
            wire.assertNoRequest()
        }
    }

    @Test
    fun inboxDecisionTargetsTheIdleValidationWithoutAttachingOrReplayingOnError() = runTest {
        val flow = Flow("f", "Delivery")
        val waiting = obj("id" to "job", "flowId" to "f", "sessionId" to "validator", "humanValidation" to true,
            "awaitingDecision" to true, "status" to "waiting", "unread" to true)
        fun snapshot(job: Record) = Record(flowSnapshot + obj("flows" to listOf(flow.payload()), "runs" to listOf(job)))
        val info = Record(flowInfo + obj("flow_human_validation" to true, "flow_decision_text" to true))
        withController(info = info) { controller, (wire) ->
            wire.take("session.list")
            fun reply(request: Record, revision: Int, job: Record) {
                wire.reply(request, "flow.state", "state" to snapshot(job), "flowRevision" to revision)
                runCurrent()
            }
            reply(wire.take("flow.list"), 1, Record(waiting + obj("status" to "running")))
            assertTrue(controller.state.value.flowDashboard.inbox.isEmpty())
            connectSession(controller, wire)
            controller.editDraft("Still editing")
            fun current() = controller.state.value.flowState.runs.single()
            fun decide(run: FlowRun, approved: Boolean = false) = controller.decideFlow(run, approved, fromInbox = true)
            decide(current())
            runCurrent()
            wire.assertNoRequest()
            controller.listFlows()
            runCurrent()
            reply(wire.take("flow.list"), 2, waiting)
            val job = current()
            assertEquals(listOf(job), controller.state.value.flowDashboard.inbox.single().second)
            decide(job.copy(sessionId = "other"))
            decide(job.copy(id = "stale"))
            decide(job)
            decide(job, true)
            runCurrent()
            val reject = wire.take("flow.decide")
            assertEquals(obj("type" to "flow.decide", "requestId" to reject.str("requestId"), "runId" to job.id,
                "sessionId" to job.sessionId, "approved" to false, "inbox" to true), reject)
            wire.assertNoRequest()
            wire.reply(reject, "request.failed", "error" to "Busy")
            runCurrent()
            assertTrue(controller.state.value.flowBusy)
            assertEquals(job, current())
            reply(wire.take("flow.list"), 3, waiting)
            assertEquals("Busy", controller.state.value.flowError)
            decide(job, true)
            runCurrent()
            val approve = wire.take("flow.decide")
            assertTrue(approve.flag("approved"))
            assertTrue(approve.flag("inbox"))
            reply(approve, 4, Record(waiting + obj("status" to "success", "awaitingDecision" to false, "unread" to false)))
            assertTrue(controller.state.value.flowState.inbox.isEmpty())
            assertNull(controller.state.value.flowError)
            assertEquals("s1", controller.state.value.sessionId)
            assertEquals("Still editing", controller.state.value.draft.text)
            decide(job)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun concurrentInboxDecisionReconcilesTheOtherViewersVerdict() = runTest {
        val job = obj("id" to "job", "flowId" to "f", "sessionId" to "validator", "humanValidation" to true)
        fun snapshot(pending: Boolean) = Record(flowSnapshot + obj("flows" to listOf(Flow("f").payload()),
            "runs" to listOf(Record(job + obj("awaitingDecision" to pending, "status" to if (pending) "waiting" else "failure")))))
        withController(info = Record(flowInfo + obj("flow_human_validation" to true))) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot(true), "flowRevision" to 1)
            runCurrent()
            val pending = controller.state.value.flowState.runs.single()
            controller.decideFlow(pending, true, fromInbox = true)
            runCurrent()
            wire.emit("sessions.changed", "flowRevision" to 2)
            wire.reply(wire.take("flow.decide"), "request.failed", "error" to "Already decided")
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot(false), "flowRevision" to 2)
            runCurrent()
            val state = controller.state.value
            assertEquals("Already decided", state.flowError)
            assertEquals("Rejected", state.flowState.runs.single().statusLabel)
            assertTrue(state.flowState.inbox.isEmpty())
            controller.decideFlow(pending, true, fromInbox = true)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun validationRequiresCapabilityAndExplicitDecisionAfterRepeatedChat() = runTest {
        val validation = FlowAgent(id = "v", humanValidation = true, name = "Human validation", notifyArrival = true)
        val flow = Flow(id = "f", stages = listOf(listOf(validation)))
        fun snapshot(status: String) = Record(flowSnapshot + obj("flows" to listOf(flow.payload()), "runs" to listOf(
            obj("id" to "job", "flowId" to flow.id, "agentId" to validation.id, "sessionId" to "s1", "humanValidation" to true,
                "sourceName" to "Implement", "status" to status, "awaitingDecision" to (status == "waiting")))))
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            controller.saveFlow(flow)
            assertNotNull(controller.state.value.flowError)
            wire.assertNoRequest()
        }
        withController(info = Record(flowInfo + obj("flow_human_validation" to true))) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot("waiting"), "flowRevision" to 1)
            runCurrent()
            val run = controller.state.value.flowState.runs.single()
            assertEquals(validation, controller.state.value.flowState.flows.single().stages.single().single())
            assertEquals("Implement", run.sourceName)
            controller.decideFlow(run, true)
            runCurrent()
            wire.assertNoRequest()
            connectSession(controller, wire)
            controller.editDraft("/check literally", commands = false)
            controller.chatFlow(run.copy(sessionId = "other"))
            controller.decideFlow(run.copy(id = "stale"), true)
            controller.resumeFlow(run)
            runCurrent()
            wire.assertNoRequest()
            controller.chatFlow(run)
            controller.chatFlow(run)
            controller.decideFlow(run, false)
            runCurrent()
            val refused = wire.take("flow.chat")
            assertTrue(controller.state.value.flowDashboard.inbox.isEmpty())
            assertFalse(flowIndicators(controller.state.value.flowDashboard.runs).awaitingDecision)
            assertEquals(obj("type" to "flow.chat", "requestId" to refused.str("requestId"), "runId" to run.id,
                "sessionId" to run.sessionId, "text" to "/check literally"), refused)
            wire.assertNoRequest()
            wire.reply(refused, "request.failed", "error" to "Busy")
            runCurrent()
            assertEquals("/check literally", controller.state.value.draft.text)
            assertEquals("Busy", controller.state.value.failure)
            assertEquals(listOf(run), controller.state.value.flowDashboard.inbox.single().second)
            repeat(2) { number ->
                controller.editDraft("Check $number", commands = false)
                controller.chatFlow(run)
                runCurrent()
                val chat = wire.take("flow.chat")
                wire.reply(chat, "message.accepted", "session" to session("s1"))
                runCurrent()
                assertTrue(controller.state.value.flowDashboard.inbox.isEmpty())
                assertTrue(controller.state.value.flowRun!!.awaitingDecision)
                controller.decideFlow(run, true)
                runCurrent()
                wire.assertNoRequest()
                wire.reply(chat, "execution.completed")
                runCurrent()
                assertEquals(run, controller.state.value.waitingValidation)
                assertEquals(listOf(run), controller.state.value.flowDashboard.inbox.single().second)
                assertTrue(controller.state.value.draft.blank)
            }
            var decisions = 0
            controller.editDraft("Old daemon draft", commands = false)
            controller.decideFlow(run, false) { decisions++ }
            controller.decideFlow(run, true) { decisions++ }
            runCurrent()
            val reject = wire.take("flow.decide")
            assertEquals(obj("type" to "flow.decide", "requestId" to reject.str("requestId"), "runId" to run.id,
                "sessionId" to run.sessionId, "approved" to false), reject)
            wire.assertNoRequest()
            assertEquals(run, controller.state.value.flowRun)
            assertEquals(listOf(run), controller.state.value.flowDashboard.inbox.single().second)
            wire.reply(reject, "request.failed", "error" to "Not saved")
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot("waiting"), "flowRevision" to 1)
            runCurrent()
            assertEquals("Not saved", controller.state.value.flowError)
            assertEquals(run, controller.state.value.waitingValidation)
            assertEquals(0, decisions)
            controller.decideFlow(run, true) { decisions++ }
            runCurrent()
            val approve = wire.take("flow.decide")
            assertTrue(approve.flag("approved"))
            assertFalse("text" in approve)
            assertEquals(0, decisions)
            wire.reply(approve, "flow.state", "state" to snapshot("success"), "flowRevision" to 2)
            runCurrent()
            assertEquals("Approved", controller.state.value.flowRun?.statusLabel)
            assertEquals("Old daemon draft", controller.state.value.draft.text)
            assertNull(controller.state.value.waitingValidation)
            assertEquals(1, decisions)
            controller.decideFlow(run, false)
            controller.chatFlow(run)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun validationDecisionSendsOnlyNonblankTextAndClearsOnlyTheConfirmedDraft() = runTest {
        val info = Record(flowInfo + obj("flow_human_validation" to true, "flow_decision_text" to true))
        val text = "  /check literally\nAdd the year to the date range.  "
        fun snapshot(status: String, note: String = "") = Record(flowSnapshot + obj("runs" to listOf(
            obj("id" to "gate", "sessionId" to "s1", "humanValidation" to true, "status" to status,
                "awaitingDecision" to (status == "waiting"), "decisionText" to note))))
        for (approved in listOf(false, true)) withController(info = info) { controller, (wire) ->
            wire.take("session.list")
            fun reply(request: Record, status: String = "waiting", note: String = "") {
                wire.reply(request, "flow.state", "state" to snapshot(status, note), "flowRevision" to 1)
                runCurrent()
            }
            reply(wire.take("flow.list"))
            connectSession(controller, wire)
            val run = assertNotNull(controller.state.value.waitingValidation)
            fun decide(): Record {
                controller.decideFlow(run, approved)
                controller.chatFlow(run)
                runCurrent()
                val request = wire.take("flow.decide")
                wire.assertNoRequest()
                return request
            }
            controller.editDraft(" \n ", commands = false)
            val bare = decide()
            assertFalse("text" in bare)
            wire.reply(bare, "request.failed", "error" to "Busy")
            runCurrent()
            reply(wire.take("flow.list"))
            controller.editDraft(text, commands = false)
            val first = decide()
            assertEquals(obj("type" to "flow.decide", "requestId" to first.str("requestId"), "runId" to run.id,
                "sessionId" to run.sessionId, "approved" to approved, "text" to text), first)
            assertEquals(text, controller.state.value.draft.text)
            wire.reply(first, "request.failed", "error" to "Not saved")
            runCurrent()
            reply(wire.take("flow.list"))
            assertEquals(text, controller.state.value.draft.text)
            assertEquals("Not saved", controller.state.value.flowError)
            val retry = decide()
            assertEquals(text, retry.str("text"))
            if (!approved) controller.editDraft("New draft", commands = false)
            reply(retry, if (approved) "success" else "failure", text)
            assertNull(controller.state.value.flowError)
            assertEquals(text, controller.state.value.flowRun?.decisionText)
            assertEquals(if (approved) "" else "New draft", controller.state.value.draft.text)
            wire.assertNoRequest()
        }
    }

    @Test
    fun decisionAfterLeavingValidationUpdatesFlowsWithoutNavigating() = runTest {
        val job = obj("id" to "job", "sessionId" to "s1", "humanValidation" to true)
        fun snapshot(status: String) = Record(flowSnapshot + obj("runs" to listOf(Record(job + obj(
            "status" to status, "awaitingDecision" to (status == "waiting"), "decisionText" to if (status == "failure") "Not ready" else "")))))
        val info = Record(flowInfo + obj("flow_human_validation" to true, "flow_decision_text" to true))
        withController(info = info) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot("waiting"), "flowRevision" to 1)
            runCurrent()
            controller.editDraft("Unsent draft")
            connectSession(controller, wire)
            controller.editDraft("Not ready", commands = false)
            var returned = false
            controller.decideFlow(assertNotNull(controller.state.value.waitingValidation), false) { returned = true }
            runCurrent()
            val request = wire.take("flow.decide")
            controller.task { controller.restoreEmptyChat(temporary = false) }
            runCurrent()
            wire.reply(wire.take("session.new"), "session.reset")
            runCurrent()
            wire.reply(request, "flow.state", "state" to snapshot("failure"), "flowRevision" to 2)
            runCurrent()
            assertFalse(returned)
            assertEquals("Unsent draft", controller.state.value.draft.text)
            assertEquals("Rejected", controller.state.value.flowState.runs.single().statusLabel)
            connectSession(controller, wire)
            assertTrue(controller.state.value.draft.blank)
            wire.assertNoRequest()
        }
    }

    @Test
    fun resumeUsesTheAttachedRunAndRestoresRejectedInput() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            val failed = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(), "queues" to emptyList<Record>(),
                "runs" to listOf(obj("id" to "run", "sessionId" to "s1", "anchor" to "work", "status" to "failure", "canResume" to true)))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to failed, "flowRevision" to 1)
            runCurrent()
            val run = controller.state.value.flowState.runs.single()
            assertTrue(run.canResume)
            controller.editDraft("Unrelated chat")
            controller.resumeFlow(run)
            runCurrent()
            wire.assertNoRequest()
            connectSession(controller, wire)
            controller.editDraft(" \n ")
            controller.resumeFlow(run)
            runCurrent()
            wire.assertNoRequest()
            val text = "/new is literal here"
            controller.editDraft(text, commands = false)
            controller.submit()
            controller.resumeFlow(run.copy(id = "other"))
            controller.resumeFlow(run.copy(sessionId = "other"))
            controller.resumeFlow(run, quick = true)
            runCurrent()
            wire.assertNoRequest()
            controller.resumeFlow(run)
            controller.resumeFlow(run)
            runCurrent()
            val send = wire.take("flow.resume")
            assertEquals(obj("type" to "flow.resume", "requestId" to send.str("requestId"), "runId" to "run",
                "sessionId" to "s1", "text" to text), send)
            wire.assertNoRequest()
            assertEquals(Work.SENDING, controller.state.value.work)
            wire.reply(send, "request.failed", "error" to "This flow job cannot be resumed")
            runCurrent()
            assertEquals(text, controller.state.value.draft.text)
            assertEquals("This flow job cannot be resumed", controller.state.value.failure)
            controller.resumeFlow(run)
            runCurrent()
            val retry = wire.take("flow.resume")
            wire.reply(retry, "message.accepted", "session" to session("s1"))
            wire.emit("sessions.changed", "flowRevision" to 2)
            runCurrent()
            assertTrue(controller.state.value.draft.blank)
            assertNull(controller.state.value.unconfirmed)
            assertEquals(Work.RUNNING, controller.state.value.work)
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 2)
            wire.reply(retry, "execution.completed")
            runCurrent()
            assertFalse(assertNotNull(controller.state.value.flowRun).canResume)
            controller.editDraft("Old action")
            controller.resumeFlow(run)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun switchFollowUpsKeepOneJobAndWaitForTheNewActivationEvenAfterCompletion() = runTest {
        withController(info = Record(flowInfo + obj("flow_switch" to true))) { controller, (wire) ->
            wire.take("session.list")
            val text = "  /new is literal here\nRestore drafts on web and mobile.  "
            val correction = "Correction: mobile only."
            fun result(name: String, matched: Boolean, reason: String) = obj("id" to name, "name" to name,
                "satisfied" to matched, "reason" to reason)
            val none = listOf(result("Web", false, "No web."), result("Mobile", false, "No mobile."))
            val both = listOf(result("Web", true, "Browser."), result("Mobile", true, "App."))
            val mobile = listOf(result("Web", false, "Excluded."), result("Mobile", true, "App only."))
            val history = mutableListOf<Record>()
            fun refresh(revision: Int, activation: String, message: String, results: List<Record>) {
                if (revision > 1) {
                    wire.emit("sessions.changed", "flowRevision" to revision)
                    runCurrent()
                }
                val job = obj("id" to "run", "sessionId" to "s1", "anchor" to "work", "taskId" to "1", "switchNode" to true,
                    "switchActivation" to activation, "switchMessage" to message, "switchHistory" to history,
                    "status" to if (results.isEmpty()) "running" else "success", "canReevaluate" to results.isNotEmpty(), "results" to results)
                wire.reply(wire.take("flow.list"), "flow.state", "state" to Record(flowSnapshot + obj("runs" to listOf(job))),
                    "flowRevision" to revision)
                runCurrent()
            }
            refresh(1, "start", "", none)
            val work = textRecord("work", "user", "Implement")
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), listOf(work), info = obj("flow_message_queue" to true))
            runCurrent()
            wire.finishBtwList()
            val run = assertNotNull(controller.state.value.resumableFlowRun)
            controller.editDraft(" \n ", commands = false)
            controller.resumeFlow(run)
            runCurrent()
            wire.assertNoRequest()
            controller.editDraft(text, commands = false)
            controller.resumeFlow(run)
            controller.resumeFlow(run)
            runCurrent()
            val send = wire.take("flow.resume")
            assertEquals(obj("type" to "flow.resume", "requestId" to send.str("requestId"), "runId" to "run",
                "sessionId" to "s1", "text" to text, "switchActivation" to "start"), send)
            wire.assertNoRequest()
            wire.reply(send, "request.failed", "error" to "Try again.")
            runCurrent()
            assertEquals(Draft(text, commands = false), controller.state.value.draft)
            assertEquals("Try again.", controller.state.value.failure)
            controller.resumeFlow(run)
            runCurrent()
            val retry = wire.take("flow.resume")
            wire.reply(retry, "message.accepted", "session" to session("s1"))
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("again", "user", text)))
            history += obj("id" to "start", "status" to "success", "results" to none)
            refresh(2, "second", text, emptyList())
            assertTrue(controller.state.value.draft.blank)
            assertNull(controller.state.value.resumableFlowRun)
            assertFalse(controller.state.value.canQueue)
            wire.reply(retry, "execution.completed")
            refresh(3, "second", text, both)
            val second = assertNotNull(controller.state.value.resumableFlowRun)
            controller.editDraft(correction, commands = false)
            controller.resumeFlow(run)
            runCurrent()
            wire.assertNoRequest()
            controller.resumeFlow(second)
            runCurrent()
            val next = wire.take("flow.resume")
            assertEquals("second", next.str("switchActivation"))
            assertEquals(correction, next.str("text"))
            wire.reply(next, "message.accepted", "session" to session("s1"))
            wire.reply(next, "execution.completed", "messages" to listOf(textRecord("fix", "user", correction)))
            runCurrent()
            assertEquals(Work.IDLE, controller.state.value.work)
            assertNull(controller.state.value.resumableFlowRun)
            history += obj("id" to "second", "status" to "success", "message" to text, "results" to both)
            refresh(4, "third", correction, mobile)
            val done = controller.state.value
            assertEquals("third", done.resumableFlowRun?.switchActivation)
            assertEquals("run", done.flowState.runs.single().id)
            val rows = project(done.records)
            val discussion = assertNotNull(done.runDiscussion(rows))
            assertEquals("work", discussion.visibleRows(rows).single().key)
            assertEquals(listOf("", text, correction), discussion.evaluations.map { it.message })
            assertEquals(listOf(emptyList(), listOf("Web", "Mobile"), listOf("Mobile")),
                discussion.evaluations.map { turn -> turn.results.filter { it.satisfied }.map { it.name } })
            wire.assertNoRequest()
        }
    }

    @Test
    fun errorResumeSendsLiteralDraft() = runTest { resumeErroredJob(quick = false) }

    @Test
    fun errorResumeShortcutKeepsTheDraft() = runTest { resumeErroredJob(quick = true) }

    private suspend fun TestScope.resumeErroredJob(quick: Boolean) {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            fun snapshot(status: String, output: String) = Record(flowSnapshot + obj("runs" to listOf(
                obj("id" to "run", "taskId" to "1", "sessionId" to "s1", "anchor" to "work", "status" to status,
                    "output" to output, "canResume" to (status == "error")))))
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot("error", "Timed out"), "flowRevision" to 1)
            controller.task { controller.attach("s1") }
            runCurrent()
            val history = listOf(textRecord("work", "user", "Implement"),
                obj("role" to "activity", "id" to "tools", "count" to 2, "content" to emptyList<Record>()))
            wire.history(wire.take("session.attach"), session("s1"), history)
            runCurrent()
            wire.finishBtwList()
            val run = assertNotNull(controller.state.value.resumableFlowRun)
            val draft = Draft("  /new is literal\nTry again.  ", commands = false)
            val text = if (quick) "Resume" else draft.text
            controller.editDraft(draft.text, commands = false)
            controller.resumeFlow(run, quick)
            controller.resumeFlow(run, quick = true)
            controller.resumeFlow(run)
            runCurrent()
            val send = wire.take("flow.resume")
            assertEquals(obj("type" to "flow.resume", "requestId" to send.str("requestId"), "runId" to "run",
                "sessionId" to "s1", "text" to text), send)
            wire.assertNoRequest()
            assertNull(controller.state.value.resumableFlowRun)
            wire.reply(send, "request.failed", "error" to "This flow job cannot be resumed")
            runCurrent()
            assertEquals(draft, controller.state.value.draft)
            assertEquals("This flow job cannot be resumed", controller.state.value.failure)
            assertEquals(history, controller.state.value.records)
            assertEquals(run, controller.state.value.resumableFlowRun)

            controller.resumeFlow(run, quick)
            runCurrent()
            val retry = wire.take("flow.resume")
            wire.reply(retry, "message.accepted", "session" to session("s1"))
            val followUp = textRecord("followup", "user", text)
            wire.emit("harness.message_arrived", "messages" to listOf(followUp))
            wire.emit("sessions.changed", "flowRevision" to 2)
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot("running", ""), "flowRevision" to 2)
            runCurrent()
            val running = controller.state.value
            assertEquals(Work.RUNNING, running.work)
            assertEquals(run.copy(status = "running", output = "", canResume = false), running.flowRun)
            assertEquals(if (quick) draft else Draft(), running.draft)
            assertEquals(history + followUp, running.records)

            val reply = Record(textRecord("result", "assistant", "Done.") + obj("metadata" to obj("flow_success" to true)))
            wire.reply(retry, "execution.completed", "messages" to listOf(reply))
            wire.emit("sessions.changed", "flowRevision" to 3)
            runCurrent()
            wire.reply(wire.take("flow.list"), "flow.state", "state" to snapshot("success", "Done."), "flowRevision" to 3)
            runCurrent()
            val done = controller.state.value
            assertEquals(Work.IDLE, done.work)
            assertEquals(run.copy(status = "success", output = "Done.", canResume = false), done.flowRun)
            assertEquals(history + followUp + reply, done.records)
            assertEquals(FlowResult("success", "Done."), done.runDiscussion(project(done.records))?.results?.get("result:0"))
            controller.resumeFlow(run, quick)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun liveRunUsesSharedLiteralPendingWithoutStartingOrResumingATurn() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            val info = obj("message_queue" to true, "flow_message_queue" to true, "skills" to listOf(obj("name" to "audit")))
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList(), info = info, live = obj("executing" to true))
            runCurrent()
            wire.finishBtwList()
            val active = controller.state.value
            val run = assertNotNull(active.flowRun)
            assertTrue(active.canQueue)
            assertFalse(active.canCompose)
            assertFalse(active.copy(question = obj("questionId" to "q")).canQueue)
            assertFalse(active.copy(permission = obj("permissionId" to "p")).canQueue)
            assertFalse(active.copy(work = Work.CANCELLING).canQueue)
            assertFalse(active.copy(flowState = FlowState(runs = listOf(run.copy(status = "success")))).canQueue)
            val text = "/audit literal"
            controller.editDraft(text)
            controller.queueFlow(run.copy(id = "other"))
            controller.resumeFlow(run)
            controller.submit()
            runCurrent()
            wire.assertNoRequest()
            controller.queueFlow(run)
            runCurrent()
            val queue = wire.take("message.queue")
            val revision = queue.str("requestId")
            assertEquals(obj("type" to "message.queue", "requestId" to revision, "sessionId" to "s1",
                "previousQueueId" to "", "text" to text, "interpretCommands" to false), queue)
            wire.reply(queue, "message.queued", "sessionId" to "s1")
            runCurrent()
            assertEquals(Draft(text, commands = false), controller.state.value.pending)
            controller.editDraft("Still typing", commands = false)
            controller.unqueue(revision)
            runCurrent()
            val recall = wire.take("message.unqueue")
            assertEquals(revision, recall.str("previousQueueId"))
            wire.reply(recall, "message.unqueued", "sessionId" to "s1")
            runCurrent()
            assertEquals(Draft("$text\n\nStill typing", commands = false), controller.state.value.draft)
            assertNull(controller.state.value.pending)

            wire.emit("message.accepted", "turnRequestId" to "turn")
            wire.emit("message.queue_changed", "sessionId" to "s1", "queued" to obj("requestId" to "peer", "text" to "Peer"))
            runCurrent()
            controller.queueFlow(run)
            runCurrent()
            val append = wire.take("message.queue")
            assertEquals("turn", append.str("afterRequestId"))
            assertEquals("peer", append.str("previousQueueId"))
            assertEquals("Peer\n\n$text\n\nStill typing", append.str("text"))
            wire.reply(append, "message.queued", "sessionId" to "s1")
            controller.editDraft("Newer", commands = false)
            wire.emit("execution.completed", "queueError" to "Job finished")
            runCurrent()
            assertEquals("${append.str("text")}\n\nNewer", controller.state.value.draft.text)
            assertEquals("Job finished", controller.state.value.failure)
            assertFalse(controller.state.value.canQueue)
            controller.queueFlow(run)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun liveRunBlocksOrdinarySendsButAllowsIndependentForkAtItsRecordedAnchor() = runTest {
        withController(info = flowInfo) { controller, (wire) ->
            wire.take("session.list")
            wire.reply(wire.take("flow.list"), "flow.state", "state" to flowSnapshot, "flowRevision" to 1)
            runCurrent()
            controller.task { controller.attach("s1") }
            runCurrent()
            val message = textRecord("work", "user", "Implement")
            wire.history(wire.take("session.attach"), session("s1"), listOf(message), info = queueInfo,
                live = obj("executing" to true, "turnRequestId" to "turn"))
            runCurrent()
            wire.finishBtwList()
            val run = assertNotNull(controller.state.value.flowRun)
            assertTrue(controller.state.value.busy)
            assertFalse(controller.state.value.canQueue)
            assertFalse(controller.state.value.canCompose)
            assertTrue(controller.state.value.canStartNew)
            controller.editDraft("Not for a job")
            controller.submit()
            controller.queueFlow(run)
            val error = assertFailsWith<IllegalArgumentException> { controller.forkFlow(run.copy(anchor = "other")) }
            assertEquals("Open the agent job before forking it.", error.message)
            runCurrent()
            wire.assertNoRequest()
            controller.task { controller.forkFlow(run) }
            runCurrent()
            val fork = wire.take("session.fork")
            assertEquals("work", fork.str("anchor"))
            assertEquals("s1", fork.str("sessionId"))
            wire.history(fork, session("independent"), listOf(message), info = queueInfo)
            runCurrent()
            wire.finishBtwList()
            assertTrue(controller.state.value.canCompose)
            assertNull(controller.state.value.flowRun)
            assertTrue(controller.state.value.draft.blank)
            assertEquals(run, controller.state.value.flowState.runs.single())
        }
    }

    @Test
    fun undoAfterCompletionRestoresOnlyTheSendersOriginalAndNewInput() = runTest {
        withController { controller, (wire) ->
            val previous = connectSession(controller, wire)
            val image = ImageAsset("first.png", "image/png", "AAAA", 3)
            controller.addAttachment(image)
            val sent = firstMessage(controller, wire)
            assertTrue(sent.flag("retractable"))
            wire.reply(sent, "message.accepted", "session" to session("s1"), "retractMs" to 3500)
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("u", "user", "First message")))
            wire.emit("execution.completed", "messages" to listOf(textRecord("answer", "assistant", "Done")))
            runCurrent()
            assertFalse(controller.state.value.busy)
            assertEquals("u", controller.state.value.retractable?.messageId)
            controller.editDraft("Next", commands = false)
            controller.retract("u")
            controller.retract("u")
            runCurrent()
            val undo = wire.take("message.retract")
            wire.assertNoRequest()
            assertEquals("s1", undo.str("sessionId"))
            assertEquals(sent.str("requestId"), undo.str("afterRequestId"))
            advanceTimeBy(4_000)
            assertEquals("Next", controller.state.value.draft.text)
            wire.reply(undo, "message.retracted", "sessionId" to "s1", "messageId" to "u")
            runCurrent()
            with(controller.state.value) {
                assertNull(retractable)
                assertEquals(Draft("First message\n\nNext", listOf(image), false), draft)
                assertEquals(listOf(previous), records)
                assertEquals(previous.str("id"), page.str("last"))
            }
        }
    }

    @Test
    fun retractionExpiresAndFailuresNeverRestoreTheSentDraft() = runTest {
        withController(info = obj("mode" to "slop")) { controller, (wire) ->
            val sent = firstMessage(controller, wire)
            assertTrue(sent.flag("retractable"))
            assertEquals("slop", sent.str("mode"))
            wire.reply(sent, "session.created", "session" to session("s1"), "retractMs" to 1200)
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("u1", "user", "First")))
            wire.emit("execution.completed")
            runCurrent()
            assertNotNull(controller.state.value.retractable)
            advanceTimeBy(1_201)
            assertNull(controller.state.value.retractable)
            controller.retract("u1")
            val second = firstMessage(controller, wire)
            wire.reply(second, "message.accepted", "session" to session("s1"), "retractMs" to 5000)
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("u2", "user", "Second")))
            runCurrent()
            controller.editDraft("Keep me")
            controller.retract("u2")
            runCurrent()
            wire.reply(wire.take("message.retract"), "request.failed", "error" to "Too late")
            runCurrent()
            with(controller.state.value) {
                assertNull(retractable)
                assertEquals("Too late", failure)
                assertTrue(busy)
                assertEquals("Keep me", draft.text)
                assertEquals(2, records.size)
            }
        }
    }

    @Test
    fun steeringClearsPendingAndUndoRetainsSteeredAndPendingImages() = runTest {
        withController { controller, (wire) ->
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "session.created", "session" to session("s1"), "retractMs" to 5000, "info" to obj("message_queue" to true))
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("u", "user", "First message")))
            runCurrent()
            val image = ImageAsset("notes.png", "image/png", "AAAA", 3)
            controller.editDraft("Steer", commands = false)
            controller.addAttachment(image)
            controller.submit()
            runCurrent()
            val queue = wire.take("message.queue")
            assertFalse("retractable" in queue || "mode" in queue || queue.flag("interpretCommands"))
            assertEquals(sent.str("requestId"), queue.str("afterRequestId"))
            assertEquals(listOf(image.payload()), queue.items("images"))
            wire.reply(queue, "message.queued", "sessionId" to "s1")
            runCurrent()
            assertEquals("Steer", controller.state.value.queued?.text)
            wire.emit("message.queue_changed", "sessionId" to "s1")
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("steer_1", "user", "Steer")))
            runCurrent()
            assertNull(controller.state.value.pending)
            assertTrue(controller.state.value.busy)
            controller.editDraft("Pending")
            controller.submit()
            runCurrent()
            wire.reply(wire.take("message.queue"), "message.queued", "sessionId" to "s1")
            controller.editDraft("Typing")
            runCurrent()
            controller.retract("u")
            runCurrent()
            wire.reply(wire.take("message.retract"), "message.retracted", "sessionId" to "s1", "messageId" to "u")
            runCurrent()
            with(controller.state.value) {
                assertFalse(busy)
                assertTrue(records.isEmpty())
                assertNull(pending)
                assertEquals(Draft("First message\n\nSteer\n\nPending\n\nTyping", listOf(image), false), draft)
            }
            wire.assertNoRequest()
        }
    }

    @Test
    fun undoDoesNotRecoverInputRecalledByAnotherDevice() = runTest {
        withController { controller, (wire) ->
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "session.created", "session" to session("s1"), "retractMs" to 5000, "messageId" to "u")
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("u", "user", "First message")))
            runCurrent()
            controller.editDraft("Recalled elsewhere")
            controller.submit()
            runCurrent()
            wire.reply(wire.take("message.queue"), "message.queued", "sessionId" to "s1")
            wire.emit("message.queue_changed", "sessionId" to "s1")
            runCurrent()
            controller.retract("u")
            runCurrent()
            wire.reply(wire.take("message.retract"), "message.retracted", "sessionId" to "s1", "messageId" to "u")
            runCurrent()
            assertEquals(Draft("First message"), controller.state.value.draft)
            wire.assertNoRequest()
        }
    }

    @Test
    fun daemonQueueCanBeRecalledAndContinuedWithoutSendingAgain() = runTest {
        withController { controller, (wire) ->
            controller.task { controller.attach("s1") }
            runCurrent()
            val queued = obj("text" to "Pending", "requestId" to "q", "interpretCommands" to true)
            wire.history(wire.take("session.attach"), session("s1"), emptyList(), info = obj("message_queue" to true),
                live = obj("executing" to true, "turnRequestId" to "external", "queued" to queued))
            runCurrent()
            wire.finishBtwList()
            controller.unqueue("q")
            runCurrent()
            val recall = wire.take("message.unqueue")
            assertEquals("q", recall.str("previousQueueId"))
            assertEquals("external", recall.str("afterRequestId"))
            wire.reply(recall, "message.unqueued", "sessionId" to "s1")
            runCurrent()
            assertEquals("Pending", controller.state.value.draft.text)
            controller.submit()
            runCurrent()
            val queue = wire.take("message.queue")
            wire.reply(queue, "message.queued", "sessionId" to "s1")
            runCurrent()
            controller.editDraft("Addition")
            controller.submit()
            runCurrent()
            val replacement = wire.take("message.queue")
            assertEquals(queue.str("requestId"), replacement.str("previousQueueId"))
            assertEquals("Pending\n\nAddition", replacement.str("text"))
            wire.reply(replacement, "request.failed", "error" to "Already consumed")
            wire.emit("execution.completed", "continued" to queue.str("requestId"))
            runCurrent()
            with(controller.state.value) {
                assertEquals("Addition", draft.text)
                assertNull(pending)
                assertTrue(busy)
                assertNull(retractable)
            }
            wire.emit("execution.completed")
            runCurrent()
            assertFalse(controller.state.value.busy)
            wire.assertNoRequest()
        }
    }

    @Test
    fun observingRetractionClearsTheTurnButDoesNotRestoreAnotherClientsDraft() = runTest {
        withController { controller, (wire) ->
            val previous = connectSession(controller, wire)
            controller.editDraft("Local")
            wire.emit("message.accepted", "turnRequestId" to "web", "retractMs" to 5000)
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("u", "user", "From web")))
            wire.emit("message.queue_changed", "sessionId" to "s1", "queued" to obj("text" to "Later", "requestId" to "q"))
            wire.emit("message.retracted", "sessionId" to "other", "messageId" to "u")
            runCurrent()
            assertEquals("Later", controller.state.value.pending?.text)
            assertNull(controller.state.value.retractable)
            wire.emit("message.retracted", "sessionId" to "s1", "messageId" to "u")
            runCurrent()
            with(controller.state.value) {
                assertEquals("Local", draft.text)
                assertEquals(listOf(previous), records)
                assertNull(pending)
                assertFalse(busy)
            }
            wire.assertNoRequest()
        }
    }

    @Test
    fun initialAndNewChatsUseTheDaemonsEffectiveWorkspace() = runTest {
        withController(info = obj("workspace" to "/initial")) { controller, (wire) ->
            assertEquals("/initial", controller.state.value.info.str("workspace"))
            val sent = firstMessage(controller, wire)
            assertFalse("workspace" in sent)
            wire.reply(sent, "message.accepted", "session" to session("s1"))
            wire.emit("execution.completed")
            runCurrent()
            controller.task { controller.freshSession() }
            runCurrent()
            val reset = wire.take("session.new")
            assertFalse("workspace" in reset)
            wire.reply(reset, "session.reset", "info" to obj("workspace" to "/new-default"))
            runCurrent()
            assertEquals("/new-default", controller.state.value.info.str("workspace"))
            assertFalse("workspace" in firstMessage(controller, wire))
        }
    }

    @Test
    fun workspaceChangesKeepConversationAndDraftAndPreviewUsesAnArrayOfPaths() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            controller.editDraft("Keep this draft")
            val paths = listOf("/repo/a", "/repo/b")
            val preview = async { controller.ask("worktree.preview", "paths" to paths) }
            runCurrent()
            val request = wire.take("worktree.preview")
            assertEquals(paths, request.words("paths"))
            wire.reply(request, "worktree.previewed", "requiresLoss" to true)
            runCurrent()
            assertTrue(preview.await().flag("requiresLoss"))
            wire.emit("session.updated", "info" to obj("workspace" to "/primary"))
            runCurrent()
            val state = controller.state.value
            assertEquals("/primary", state.info.str("workspace"))
            assertEquals("s1", state.sessionId)
            assertEquals("Keep this draft", state.draft.text)
            wire.assertNoRequest()
        }
    }

    @Test
    fun worktreeSizesDistinguishPendingUnavailableAndLargeCheckouts() {
        val values = obj("a" to 920_000_000L, "b" to 4_100_000_000L, "c" to null)
        val sizes = obj("sizes" to values)
        assertEquals("920 MB", worktreeSize(listOf("a"), sizes))
        assertEquals("5.0 GB", worktreeSize(listOf("a", "b"), sizes))
        assertEquals("N/A", worktreeSize(listOf("c"), sizes))
        assertEquals("…", worktreeSize(listOf("d"), obj("sizes" to values, "scan" to "1")))
        assertEquals("N/A", worktreeSize(listOf("d"), sizes))
        assertEquals("≈920 MB", worktreeSize(listOf("a", "c", "d"), sizes))
        assertEquals("≈920 MB", worktreeSize(listOf("a"), obj("sizes" to values, "partial" to listOf("a"))))
        assertEquals("≈4.1 GB", worktreeSize(listOf("b"), obj("sizes" to values, "cached" to listOf("b"))))
        assertEquals("sos/feature", obj("branch" to "refs/heads/sos/feature").branchLabel())
    }

    @Test
    fun transcriptionIsPrivateAndInsertsAfterSelectionWithoutSubmitting() = runTest {
        withController { controller, (wire) ->
            controller.editDraft("one three")
            runCurrent()
            val target = controller.state.value
            val result = controller.dictate(target, target.draft, null) { " two " }
            val input = TextFieldValue(target.draft.text, TextRange(3, 0))
            assertEquals(TextFieldValue("one two three", TextRange(7)), input.insertDictation(result))
            assertEquals(target.draft, controller.state.value.draft)
            assertTrue(controller.state.value.records.isEmpty())
            wire.assertNoRequest()
        }
    }

    @Test
    fun backgroundCancelsLocalInferenceAndLateResultsCannotChangeReviewDrafts() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            runCurrent()
            val target = controller.state.value
            val review = ReviewDraftTarget(target.endpoint, target.sessionId, 1, "step")
            val original = Draft("/model", commands = false)
            controller.editReviewDraft(review, original)
            val cancelled = async { controller.dictate(target, original, review) { kotlinx.coroutines.awaitCancellation() } }
            runCurrent()
            controller.foreground(false)
            runCurrent()
            assertTrue(cancelled.isCancelled)
            controller.foreground(true)
            val edited = original.copy(text = "/model notes")
            assertFailsWith<IllegalStateException> {
                controller.dictate(target, original, review) {
                    controller.editReviewDraft(review, edited)
                    "ignored"
                }
            }
            assertEquals(edited, controller.reviewDrafts.value[review])
            wire.assertNoRequest()
        }
    }

    @Test
    fun watchAnExternalReplyOnlyForTheSelectedRunningTurn() = runTest {
        val storage = MemoryStorage()
        val target = ReplyTarget("wss://daemon.test/sos", "s1")
        val payload = obj("reference" to "1".repeat(64), "delivery" to "a".repeat(64))
        val watched = mutableSetOf<String>()
        storage.push = object : ReplyPush {
            override fun prepare(target: ReplyTarget) = payload
            override fun canWatch(target: ReplyTarget, turn: String) = turn !in watched
            override fun watched(reference: String, turn: String) {
                assertEquals(payload.str("reference"), reference)
                watched += turn
            }
            override fun bind(reference: String, target: ReplyTarget) = Unit
            override fun disable(endpoint: String) = Unit
        }
        withController(storage = storage) { controller, (wire) ->
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList(),
                live = obj("executing" to true, "replyWatchId" to "external"))
            runCurrent()
            wire.finishBtwList()
            assertEquals("external", controller.state.value.replyWatchId)
            controller.watchReply(target, "stale")
            controller.watchReply(target.copy(session = "wrong"), "external")
            runCurrent()
            wire.assertNoRequest()
            controller.watchReply(target, "external")
            controller.watchReply(target, "external")
            runCurrent()
            val watch = wire.take("message.watch")
            assertEquals("s1", watch.str("sessionId"))
            assertEquals("external", watch.str("replyWatchId"))
            assertEquals(payload, watch.obj("replyPush"))
            assertTrue(controller.state.value.requestingWatch)
            wire.assertNoRequest()
            wire.reply(watch, "message.watched")
            runCurrent()
            assertEquals("", controller.state.value.replyWatchId)
            assertFalse(controller.canWatchReply(target, "external"))
            wire.emit("execution.completed")
            wire.emit("message.accepted", "turnRequestId" to "web", "replyWatchId" to "next")
            runCurrent()
            assertEquals("next", controller.state.value.replyWatchId)
            controller.watchReply(target, "next")
            runCurrent()
            wire.reply(wire.take("message.watch"), "request.failed", "error" to "Not available")
            runCurrent()
            assertFalse(controller.state.value.requestingWatch)
            assertEquals("next", controller.state.value.replyWatchId)
            assertTrue(controller.canWatchReply(target, "next"))
            controller.clearError()
            wire.emit("execution.cancelled")
            runCurrent()
            assertEquals("", controller.state.value.replyWatchId)
            val own = firstMessage(controller, wire)
            wire.reply(own, "message.accepted", "session" to session("s1"), "replyWatchId" to "own")
            runCurrent()
            assertEquals("", controller.state.value.replyWatchId)
            assertFalse(controller.canWatchReply(target, "own"))
        }
    }

    @Test
    fun replyNotificationOnlyTargetsTheSendingProfileAndAcceptedConversation() = runTest {
        val storage = MemoryStorage()
        val payload = obj("reference" to "1".repeat(64), "delivery" to "a".repeat(64))
        var bound: ReplyTarget? = null
        var observed: Triple<ReplyTarget, String, Boolean>? = null
        var profilesAdded = 0
        storage.push = object : ReplyPush {
            override fun profileAdded() { profilesAdded++ }
            override fun observe(target: ReplyTarget, title: String, visible: Boolean) {
                observed = Triple(target, title, visible)
            }
            override fun prepare(target: ReplyTarget) = payload
            override fun bind(reference: String, target: ReplyTarget) {
                assertEquals(payload.str("reference"), reference)
                bound = target
            }
            override fun disable(endpoint: String) = Unit
        }
        withController(storage = storage) { controller, (wire) ->
            val sent = firstMessage(controller, wire)
            assertEquals(1, profilesAdded)
            assertEquals(payload, sent.obj("replyPush"))
            wire.reply(sent, "session.created", "session" to session("first"))
            wire.emit("execution.completed")
            runCurrent()
            val target = ReplyTarget("wss://daemon.test/sos", "first")
            assertEquals(target, bound)
            controller.discussionVisible(false)
            wire.emit("session.renamed", "sessionId" to "first", "title" to "Android alerts")
            runCurrent()
            assertEquals(Triple(target, "Android alerts", false), observed)
            controller.discussionVisible(true)
            assertEquals(Triple(target, "Android alerts", true), observed)
            assertTrue(controller.viewing(target))
            assertFalse(controller.viewing(target.copy(endpoint = "other")))
            controller.foreground(false)
            assertFalse(controller.viewing(target))
            controller.foreground(true)
            controller.discussionVisible(false)
            connectSession(controller, wire)
            assertFalse(controller.viewing(target))
            val second = target.copy(session = "s1")
            assertEquals(second, observed?.first)
            assertEquals(false, observed?.third)
            controller.discussionVisible(true)
            assertEquals(second, observed?.first)
            assertEquals(true, observed?.third)
            controller.openReply(target)
            runCurrent()
            assertEquals("first", wire.take("session.attach").str("sessionId"))
        }
        withController { controller, (wire) -> assertFalse("replyPush" in firstMessage(controller, wire)) }
    }

    @Test
    fun notificationHighlightsOnlyTheFinalBodyAfterACompleteAttach() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            val target = ReplyTarget(controller.state.value.endpoint, "away")
            controller.openReply(target)
            runCurrent()
            val request = wire.take("session.attach")
            assertEquals(target.session, request.str("sessionId"))
            val unseen = Record(session("away") + obj("unseenCompletion" to true))
            val records = listOf(textRecord("old", "assistant", "Older reply"), textRecord("u", "user", "Request"),
                textRecord("progress", "assistant", "Checking"), obj("id" to "group", "role" to "activity", "content" to emptyList<Record>()),
                textRecord("a", "assistant", "First part"), Record(textRecord("a", "assistant", "**Done**") + obj("textPart" to 2)))
            wire.historyStart(request, unseen, records.size)
            records.forEachIndexed { index, record -> wire.historyRecord(request, "away", index, record) }
            runCurrent()
            assertEquals("s1", controller.state.value.sessionId)
            assertNull(controller.state.value.unseenReply)
            wire.historyEnd(request, "away", records.size)
            wire.emit("sessions.changed", "catalogChanged" to true, "sessions" to listOf(session("away")))
            runCurrent()
            wire.finishBtwList()
            val highlight = assertNotNull(controller.state.value.unseenReply)
            assertEquals("**Done**", project(controller.state.value.records).filterIsInstance<MessageRow>().single { highlight.matches("away", it) }.text)
            controller.task { controller.loadPage("before") }
            runCurrent()
            wire.history(wire.take("session.history"), session("away"), records.take(1))
            runCurrent()
            assertEquals(highlight, controller.state.value.unseenReply)
            controller.task { controller.loadPage("latest") }
            runCurrent()
            wire.history(wire.take("session.history"), session("away"), records)
            runCurrent()
            assertEquals(highlight, controller.state.value.unseenReply)
            assertTrue(highlight.start())
            wire.emit("session.updated", "session" to session("away"))
            runCurrent()
            assertFalse(assertNotNull(controller.state.value.unseenReply).start())
            controller.task { controller.loadPage("latest") }
            runCurrent()
            wire.history(wire.take("session.history"), unseen, records)
            runCurrent()
            assertNull(controller.state.value.unseenReply)
            connectSession(controller, wire)
            wire.emit("sessions.changed", "catalogChanged" to true, "sessions" to listOf(unseen))
            controller.task { controller.attach("away") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("away"), records)
            runCurrent()
            assertNull(controller.state.value.unseenReply)
            wire.finishBtwList()
            connectSession(controller, wire)
            controller.task { controller.attach("away") }
            runCurrent()
            val next = textRecord("next", "assistant", "Another reply")
            wire.history(wire.take("session.attach"), unseen, records + textRecord("u2", "user", "More") + next)
            runCurrent()
            val second = assertNotNull(controller.state.value.unseenReply)
            val row = project(controller.state.value.records).last() as MessageRow
            assertTrue(second.matches("away", row))
            assertFalse(highlight.matches("away", row))
            assertTrue(second.start())
            assertFalse(second.start())
        }
    }

    @Test
    fun switchingBeforeDisplayDoesNotHighlightAnotherSessionOrLiveReply() = runTest {
        withController { controller, (wire) ->
            val reply = textRecord("a", "assistant", "Same message ID")
            fun attach(id: String, running: Boolean) {
                controller.task { controller.attach(id) }
                runCurrent()
                wire.history(wire.take("session.attach"), Record(session(id) + obj("unseenCompletion" to true)),
                    listOf(reply), live = obj("executing" to running))
                runCurrent()
                wire.finishBtwList()
            }
            attach("one", running = false)
            val first = assertNotNull(controller.state.value.unseenReply)
            attach("two", running = true)
            assertNull(controller.state.value.unseenReply)
            assertFalse(first.matches("two", project(controller.state.value.records).single() as MessageRow))
            wire.emit("execution.completed", "messages" to listOf(textRecord("new", "assistant", "Live reply")))
            runCurrent()
            assertNull(controller.state.value.unseenReply)
        }
    }

    @Test
    fun missingFinalBodyDoesNotFallBackToEarlierText() {
        val unseen = Record(session("s1") + obj("unseenCompletion" to true))
        val previous = textRecord("previous", "assistant", "Older reply")
        val user = textRecord("u", "user", "Request")
        for (last in listOf(user, textRecord("a", "assistant", " "), textRecord("tool", "tool", "result"),
            Record(previous + obj("recap" to true)), Record(previous + obj("compaction" to emptyRecord)))) {
            assertNull(HistoryPage(unseen, emptyRecord, listOf(previous, user, last), emptyRecord).unseenReply())
        }
        assertNull(HistoryPage(unseen, obj("hasNewer" to true), listOf(previous), emptyRecord).unseenReply())
    }

    @Test
    fun bothMotionPreferencesFadeToZeroAfterThreeSeconds() {
        for (reduced in listOf(false, true)) {
            val peak = if (reduced) .13f else 1f
            assertEquals(peak, replyLight(0, reduced))
            assertEquals(peak, replyLight(1900, reduced))
            assertEquals(peak / 2, replyLight(2450, reduced))
            assertEquals(0f, replyLight(3000, reduced))
            assertEquals(0f, replyLight(3100, reduced))
        }
    }

    @Test
    fun coldStartReopensOnlyTheLastConfirmedConversationAndNewChatClearsIt() = runTest {
        val storage = MemoryStorage()
        withController(storage = storage) { controller, (wire) ->
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "session.created", "session" to session("first"))
            wire.emit("execution.completed")
            runCurrent()
            assertEquals("first", Endpoints.load(storage).saved.single().lastSession)
            connectSession(controller, wire)
            controller.editDraft("This text stays in memory")
            controller.task { controller.attach("unfinished") }
            runCurrent()
            wire.historyStart(wire.take("session.attach"), session("unfinished"), 2)
            runCurrent()
            assertEquals("s1", Endpoints.load(storage).saved.single().lastSession)
            assertFalse(storage.preferences().orEmpty().contains("This text stays in memory"))
        }
        val wire = TestWire()
        val reopened = MobileController(storage, dispatcher = StandardTestDispatcher(testScheduler), dial = { _, _ -> wire })
        try {
            wire.emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord)
            reopened.start()
            runCurrent()
            val attach = wire.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            assertTrue(reopened.state.value.restoring)
            wire.history(attach, session("s1"), emptyList(), info = obj("reasoning" to "high"))
            runCurrent()
            wire.finishBtwList()
            assertEquals("high", reopened.state.value.info.str("reasoning"))
            assertTrue(reopened.state.value.draft.blank)
            reopened.task { reopened.freshSession() }
            runCurrent()
            wire.reply(wire.take("session.new"), "session.reset")
            runCurrent()
            val profile = Endpoints.load(storage).saved.single()
            assertEquals("", profile.lastSession)
            wire.assertNoRequest()
        } finally { reopened.close() }
    }

    @Test
    fun authenticationAndMetadataFailuresKeepTheSavedSessionForRetry() = runTest {
        val profile = Endpoint("Fixture", "wss://daemon.test/sos", lastSession = "s1")
        val storage = MemoryStorage()
        storage.savePreferences(Endpoints(profile.id, listOf(profile)).encode())
        storage.saveToken(profile.id, "0".repeat(64))
        val wire = TestWire()
        var rejected = true
        val controller = MobileController(storage, dispatcher = StandardTestDispatcher(testScheduler), dial = { _, _ ->
            if (rejected) throw ConnectionFailure("Unauthorized", retryable = false, rejectedToken = true)
            wire
        })
        try {
            controller.start()
            runCurrent()
            assertEquals("Unauthorized", controller.state.value.connectionError)
            assertEquals(profile, Endpoints.load(storage).saved.single())
            rejected = false
            wire.emit("daemon.ready", "protocolVersion" to 7, "info" to queueInfo)
            controller.retry()
            runCurrent()
            val attach = wire.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            wire.reply(attach, "request.failed", "error" to "Session metadata not found")
            runCurrent()
            assertEquals("s1", controller.state.value.unavailableSession)
            assertFalse(controller.state.value.canCompose)
            assertEquals(profile, Endpoints.load(storage).saved.single())
            wire.assertNoRequest()
        } finally { controller.close() }
    }

    @Test
    fun historyTimeoutAndFailureAfterTheHeaderKeepTheRestoreTarget() = runTest {
        val storage = MemoryStorage()
        withController(connectionCount = 4, storage = storage) { controller, (first, stalled, partial, last) ->
            connectSession(controller, first)
            first.drop()
            advanceTimeBy(1_000)
            stalled.take("session.attach")
            advanceTimeBy(92_000)
            assertTrue(stalled.closed)
            val attach = partial.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            partial.historyStart(attach, session("s1"), 1)
            partial.reply(attach, "request.failed", "error" to "Session not found")
            runCurrent()
            assertTrue(partial.closed)
            assertEquals("s1", Endpoints.load(storage).saved.single().lastSession)
            assertFalse(controller.state.value.canCompose)
            controller.retry()
            runCurrent()
            assertEquals("s1", last.take("session.attach").str("sessionId"))
        }
    }

    @Test
    fun missingSavedSessionIsForgottenOnlyOnTheActiveProfileAndNotRetriedOnLaunch() = runTest {
        val direct = Endpoint("Fixture", "wss://daemon.test/sos", lastSession = "gone")
        val portal = Endpoint("", direct.url, portal = PortalAccount("https://portal.test", "alice"), lastSession = "gone")
        val storage = MemoryStorage()
        storage.savePreferences(Endpoints(direct.id, listOf(direct, portal)).encode())
        storage.saveToken(direct.id, "0".repeat(64))
        repeat(2) { launch ->
            val wire = TestWire().apply { emit("daemon.ready", "protocolVersion" to 7, "info" to queueInfo) }
            val controller = MobileController(storage, dispatcher = StandardTestDispatcher(testScheduler), dial = { _, _ -> wire })
            try {
                controller.start()
                runCurrent()
                if (launch == 0) {
                    val attach = wire.take("session.attach")
                    assertEquals("gone", attach.str("sessionId"))
                    wire.reply(attach, "request.failed", "error" to "Session not found")
                    runCurrent()
                }
                val expected = Endpoints(direct.id, listOf(portal, direct.copy(lastSession = "")))
                assertEquals(expected, controller.state.value.endpoints)
                assertEquals(expected, Endpoints.load(storage))
                assertTrue(controller.state.value.canCompose)
                assertEquals("", controller.state.value.connectionError)
                wire.assertNoRequest()
            } finally { controller.close() }
        }
    }

    @Test
    fun temporaryChatRestoresUntilItExpiresThenAllowsANewSendWithoutReplayingInput() = runTest {
        val storage = MemoryStorage()
        withController(connectionCount = 3, storage = storage) { controller, (first, live, expired) ->
            val temporary = obj("id" to "s1", "ephemeral" to true)
            val message = textRecord("m1", "user", "Old message")
            controller.task { controller.attach("s1") }
            runCurrent()
            first.history(first.take("session.attach"), temporary, listOf(message), info = obj("ephemeral" to true))
            runCurrent()
            first.finishBtwList()
            controller.editDraft("Only for this chat")
            first.drop()
            advanceTimeBy(1_000)
            live.history(live.take("session.attach"), temporary, listOf(message), info = obj("ephemeral" to true))
            runCurrent()
            live.finishBtwList()
            assertTrue(controller.state.value.info.flag("ephemeral"))
            assertEquals("Only for this chat", controller.state.value.draft.text)
            assertEquals(listOf(message), controller.state.value.records)
            controller.submit()
            runCurrent()
            live.take("message.send")
            controller.editDraft("Another draft")
            live.drop()
            advanceTimeBy(2_000)
            expired.reply(expired.take("session.attach"), "request.failed", "error" to "Session not found")
            runCurrent()
            with(controller.state.value) {
                assertTrue(canCompose)
                assertFalse(restoring || historyBusy || uncertainSend)
                assertEquals("", sessionId)
                assertEquals("", unavailableSession)
                assertEquals("", connectionError)
                assertEquals("", failure)
                assertEquals(queueInfo, info)
                assertTrue(records.isEmpty() && draft.blank)
                assertNull(unconfirmed)
                assertNull(pending)
            }
            assertEquals("", Endpoints.load(storage).saved.single().lastSession)
            expired.assertNoRequest()
            val sent = firstMessage(controller, expired)
            expired.reply(sent, "session.created", "session" to session("new"))
            runCurrent()
            assertEquals("new", Endpoints.load(storage).saved.single().lastSession)
            expired.assertNoRequest()
        }
    }

    @Test
    fun missingManualSelectionKeepsTheOpenChatAndItsDraft() = runTest {
        val storage = MemoryStorage()
        withController(storage = storage) { controller, (wire) ->
            val original = connectSession(controller, wire)
            controller.editDraft("Keep me")
            controller.task { controller.attach("gone") }
            runCurrent()
            wire.reply(wire.take("session.attach"), "request.failed", "error" to "Session not found")
            runCurrent()
            assertEquals("Session not found", controller.state.value.failure)
            assertEquals(listOf(original), controller.state.value.records)
            assertEquals("Keep me", controller.state.value.draft.text)
            assertEquals("s1", Endpoints.load(storage).saved.single().lastSession)
            wire.assertNoRequest()
        }
    }

    @Test
    fun missingRestoreReplyCannotClearANewerConfirmedSession() = runTest {
        val storage = MemoryStorage()
        withController(connectionCount = 2, storage = storage) { controller, (first, second) ->
            connectSession(controller, first)
            first.drop()
            advanceTimeBy(1_000)
            val stale = second.take("session.attach")
            second.emit("session.updated", "session" to session("newer"))
            second.reply(stale, "request.failed", "error" to "Session not found")
            runCurrent()
            assertEquals("newer", controller.state.value.sessionId)
            assertEquals("newer", Endpoints.load(storage).saved.single().lastSession)
            assertTrue(controller.state.value.canCompose)
            second.assertNoRequest()
        }
    }

    @Test
    fun savedSessionsAreLocalToEachProfileEvenWhenTheSameDaemonIsUsed() = runTest {
        val url = "wss://daemon.test/sos"
        val direct = Endpoint("Direct", url, lastSession = "direct-session")
        val portal = Endpoint("", url, portal = PortalAccount("https://portal.test", "alice"), lastSession = "portal-session")
        val storage = MemoryStorage()
        storage.savePreferences(Endpoints(direct.id, listOf(direct, portal)).encode())
        storage.saveToken(direct.id, "0".repeat(64))
        storage.saveToken(portal.id, "1".repeat(64))
        val wires = List(2) { TestWire().apply { emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord) } }
        var index = 0
        val controller = MobileController(storage, dispatcher = StandardTestDispatcher(testScheduler), dial = { _, _ -> wires[index++] })
        try {
            controller.start()
            runCurrent()
            val attach = wires[0].take("session.attach")
            assertEquals("direct-session", attach.str("sessionId"))
            wires[0].reply(attach, "request.failed", "error" to "Session unavailable")
            runCurrent()
            assertEquals("direct-session", controller.state.value.unavailableSession)
            assertFalse(controller.state.value.canCompose)
            controller.select(portal)
            runCurrent()
            val next = wires[1].take("session.attach")
            assertEquals("portal-session", next.str("sessionId"))
            wires[1].history(next, session("branch", "portal-session"), emptyList(), info = obj("implementation_view" to true))
            runCurrent()
            assertEquals(listOf(direct, portal.copy(lastSession = "branch")), Endpoints.load(storage).saved)
            wires[1].assertNoRequest()
        } finally { controller.close() }
    }

    @Test
    fun foregroundRetriesStoppedConnectionOnceAndRestoresDraft() = runTest {
        val first = TestWire()
        val resumed = TestWire()
        var attempts = 0
        val controller = MobileController(MemoryStorage(), dispatcher = StandardTestDispatcher(testScheduler), dial = { _, _ ->
            when (++attempts) {
                1 -> first
                2 -> throw ConnectionFailure("Offline", retryable = false)
                else -> resumed
            }
        })
        try {
            first.emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord)
            controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
            runCurrent()
            val message = connectSession(controller, first)
            controller.editDraft("Keep this draft")
            controller.foreground(false)
            controller.foreground(true)
            runCurrent()
            assertEquals(1, attempts)
            controller.foreground(false)
            first.drop()
            advanceTimeBy(1_000)
            assertFalse(controller.state.value.connected)
            assertEquals(2, attempts)
            controller.foreground(true)
            runCurrent()
            controller.foreground(false)
            controller.foreground(true)
            resumed.emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord)
            runCurrent()
            val attach = resumed.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            resumed.history(attach, session("s1"), listOf(message))
            runCurrent()
            resumed.finishBtwList()
            assertEquals(3, attempts)
            assertTrue(controller.state.value.connected)
            assertEquals("Keep this draft", controller.state.value.draft.text)
            assertEquals("", controller.state.value.connectionError)
            resumed.assertNoRequest()
        } finally {
            controller.disconnect().join()
            controller.close()
        }
    }

    @Test
    fun retryNowSkipsTheBackoffWithoutStartingAnotherWorker() = runTest {
        val first = TestWire()
        val next = TestWire()
        var attempts = 0
        val controller = MobileController(MemoryStorage(), dispatcher = StandardTestDispatcher(testScheduler), dial = { _, _ ->
            when (++attempts) {
                1 -> first
                2 -> throw ConnectionFailure("Temporary outage")
                else -> next
            }
        })
        try {
            first.emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord)
            controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
            runCurrent()
            first.drop()
            advanceTimeBy(1_000)
            assertTrue(controller.state.value.waitingToReconnect)
            assertEquals("Temporary outage", controller.state.value.connectionError)
            next.emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord)
            controller.foreground(false)
            controller.foreground(true)
            controller.retry()
            runCurrent()
            assertEquals(3, attempts)
            assertTrue(controller.state.value.connected)
            assertFalse(controller.state.value.waitingToReconnect)
        } finally {
            controller.disconnect().join()
            controller.close()
        }
    }

    @Test
    fun temporaryOutageRetriesPastTenAttemptsWithoutACounter() = runTest {
        val first = TestWire()
        val resumed = TestWire()
        val attempts = mutableListOf<Long>()
        val controller = MobileController(MemoryStorage(), dispatcher = StandardTestDispatcher(testScheduler), dial = { _, _ ->
            attempts += testScheduler.currentTime
            when (attempts.size) {
                1 -> first
                13 -> resumed
                else -> throw ConnectionFailure("Temporary outage")
            }
        })
        try {
            first.emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord)
            resumed.emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord)
            controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
            runCurrent()
            first.drop()
            runCurrent()
            assertEquals("Connecting to your daemon", controller.state.value.connectionLabel)
            advanceTimeBy(360_000)
            assertTrue(controller.state.value.connected)
            assertEquals("", controller.state.value.connectionError)
            assertEquals(13, attempts.size)
            attempts.zipWithNext().forEachIndexed { index, (previous, next) ->
                val ceiling = minOf(30_000L, 1_000L shl index)
                assertTrue(next - previous in ceiling / 2 until ceiling)
            }
        } finally { controller.close() }
    }

    @Test
    fun retryTargetsTheFailedCandidateWithoutReplacingTheActiveProfileEarly() = runTest {
        val storage = MemoryStorage()
        val attempts = mutableListOf<String>()
        val controller = MobileController(storage, dispatcher = StandardTestDispatcher(testScheduler), dial = { url, _ ->
            attempts += url
            if (attempts.size == 2) throw ConnectionFailure("Could not connect")
            TestWire().apply { emit("daemon.ready", "protocolVersion" to 7, "info" to emptyRecord) }
        })
        try {
            controller.connect("First", "wss://first.test", "0".repeat(64))
            runCurrent()
            controller.connect("Second", "wss://second.test", "1".repeat(64))
            runCurrent()
            with(controller.state.value) {
                assertEquals("Could not connect", connectionError)
                assertEquals("", failure)
                assertEquals("wss://first.test/sos", endpoint)
                assertTrue(connected)
                assertFalse(connecting)
            }
            controller.retry()
            runCurrent()
            assertEquals(3, attempts.size)
            assertEquals(attempts[1], attempts[2])
            assertEquals("wss://second.test/sos", controller.state.value.endpoint)
            assertEquals("", controller.state.value.connectionError)
        } finally {
            controller.disconnect().join()
            controller.close()
        }
    }

    @Test
    fun failedReconnectionUsesRecoveryInsteadOfTheErrorBanner() = runTest {
        withController { controller, (first) ->
            first.drop()
            advanceTimeBy(1_000)
            assertEquals("Test daemon unavailable", controller.state.value.connectionError)
            assertEquals("", controller.state.value.failure)
            controller.dismissConnectionError()
            assertEquals("", controller.state.value.connectionError)
        }
    }

    @Test
    fun deselectingKeepsTheProfileWithoutAutoConnecting() = runTest {
        withController(connectionCount = 2) { controller, (first, second) ->
            val profile = controller.state.value.endpoints.saved.single()
            controller.disconnect(deselect = true).join()
            controller.start()
            controller.foreground(false)
            controller.foreground(true)
            runCurrent()
            assertTrue(first.closed)
            with(controller.state.value) {
                assertFalse(connected)
                assertEquals("", endpoint)
                assertEquals("", endpoints.selected)
                assertEquals(listOf(profile), endpoints.saved)
            }
            controller.connect(profile.name, profile.url, "")
            runCurrent()
            assertTrue(controller.state.value.connected)
            assertFalse(second.closed)
        }
    }

    @Test
    fun moreOrdersAllProjectsByLastSendRegardlessOfPinsOrSearch() {
        val projects = listOf("A", "B", "C").mapIndexed { i, id ->
            obj("id" to id, "title" to "Projet $id", "pinned" to (id == "B"),
                "lastUserMessageAt" to (12 - i) * 3_600_000L, "updatedAt" to (13 + i) * 3_600_000L)
        }
        val index = ConversationIndex(projects.reversed() + projects)
        for (pins in listOf(index.pins, emptySet(), setOf("A", "B", "C"))) {
            for (query in listOf("", "Projet")) {
                val page = index.Selection(query, pins).page()
                assertEquals(projects, page.rows)
                assertTrue(page.pinned.isEmpty())
                assertFalse(page.hasMore)
            }
        }
        val compact = index.Selection("", index.pins).compact(emptyRecord, 0)
        assertEquals(listOf(projects[1]), compact.pinned)
        assertEquals(listOf(projects[0], projects[2]), compact.rows)
    }

    @Test
    fun drawerMatchesTitleAndWorkspaceAndOrdersByLastSend() {
        val sessions = listOf("a", "b", "c", "d").mapIndexed { i, id ->
            obj("id" to id, "title" to "Révision", "workspace" to "/repo/mobile", "updatedAt" to 100 - i, "lastUserMessageAt" to i)
        }
        val index = ConversationIndex(sessions)
        val selection = index.Selection("  rvsi  MBL ", setOf("a", "c"))
        assertEquals(sessions.reversed(), selection.page().rows)
        val compact = selection.compact(emptyRecord, 0)
        assertEquals(listOf("c", "a"), compact.pinned.map { it.str("id") })
        assertEquals(listOf("d", "b"), compact.rows.map { it.str("id") })
        assertTrue(index.Selection("missing", setOf("a")).page().rows.isEmpty())
    }

    @Test
    fun drawerSelectionFollowsThePendingAttachWithoutMovingTheDraftOrTheRestoreTarget() = runTest {
        val storage = MemoryStorage()
        withController(storage = storage) { controller, (wire) ->
            val original = connectSession(controller, wire)
            controller.editDraft("Draft for s1")
            controller.task { controller.attach("old") }
            runCurrent()
            val failed = wire.take("session.attach")
            with(controller.state.value) {
                assertEquals("old", selectedDiscussionId)
                assertEquals("s1", sessionId)
                assertFalse(sessionReady)
            }
            wire.reply(failed, "request.failed", "error" to "Session not found")
            runCurrent()
            with(controller.state.value) {
                assertEquals("Session not found", failure)
                assertEquals("s1", selectedDiscussionId)
                assertEquals(listOf(original), records)
                assertEquals("Draft for s1", draft.text)
                assertTrue(sessionReady)
            }
            controller.task { controller.attach("other") }
            runCurrent()
            val next = wire.take("session.attach")
            val message = textRecord("m1", "user", "Target history")
            wire.history(failed, session("old"), emptyList())
            wire.historyStart(next, session("other"), 1)
            wire.historyRecord(next, "other", 0, message)
            runCurrent()
            with(controller.state.value) {
                assertEquals("other", selectedDiscussionId)
                assertEquals("s1", sessionId)
                assertEquals("s1", Endpoints.load(storage).saved.single().lastSession)
                assertEquals("Draft for s1", draft.text)
                assertFalse(sessionReady)
            }
            wire.historyEnd(next, "other", 1)
            runCurrent()
            wire.finishBtwList()
            with(controller.state.value) {
                assertNull(pendingSessionId)
                assertEquals("other", selectedDiscussionId)
                assertEquals("other", Endpoints.load(storage).saved.single().lastSession)
                assertEquals(listOf(message), records)
                assertTrue(draft.blank && sessionReady)
            }
            connectSession(controller, wire)
            assertEquals("Draft for s1", controller.state.value.draft.text)
        }
    }

    @Test
    fun crewmateConversationsStayOutOfPinsRecentSessionsAndSearch() {
        val hidden = listOf(
            obj("id" to "direct", "title" to "Crewmate", "dive" to true, "voyage" to true, "pinned" to true, "tags" to listOf("private")),
            obj("id" to "dive", "title" to "Crewmate work", "dive" to true, "unseenCompletion" to true),
            obj("id" to "legacy", "title" to "Crewmate history", "voyage" to true, "pinned" to true)
        )
        val ordinary = obj("id" to "ordinary", "title" to "Ordinary")
        val index = ConversationIndex(hidden + ordinary)
        val selection = index.Selection("", index.pins)
        val compact = selection.compact(obj("dive" to obj("working" to true)), 0, selectedId = "dive")
        assertTrue(compact.pinned.isEmpty())
        assertEquals(listOf(ordinary), compact.rows)
        assertEquals(listOf(ordinary), selection.page().rows)
        assertTrue(index.Selection("Crewmate", index.pins).page().rows.isEmpty())
        assertTrue(index.availableTags.isEmpty())
        assertTrue(ConversationIndex(hidden).sessions.isEmpty())
    }

    @Test
    fun compactSelectionDoesNotChangeOrderPinsOrOtherVisibilityRules() {
        val sessions = List(25) { i -> obj("id" to "s$i", "updatedAt" to 100 - i, "pinned" to (i == 0)) }
        val index = ConversationIndex(sessions.reversed() + sessions.last())
        val selection = index.Selection("", index.pins)
        fun compact(id: String) = selection.compact(emptyRecord, 0, workingId = "s24", selectedId = id)
        val ordinary = sessions.slice(1..5) + sessions.last()
        assertEquals(ordinary, compact("s2").rows)
        assertEquals(ordinary, compact("s24").rows)
        assertEquals(ordinary, compact("s0").rows)
        assertEquals(listOf(sessions.first()), compact("s0").pinned)
        assertEquals(sessions.slice(1..5) + sessions.slice(23..24), compact("s23").rows)
        assertEquals(sessions, selection.page(100).rows)
        assertEquals(ordinary, compact("s1").rows)
    }

    @Test
    fun compactSessionsShowUpToFiveIdleRowsWithoutLimitingAllSessionsOrSearch() {
        val idle = List(6) { i -> obj("id" to "s$i", "title" to "Task $i", "lastUserMessageAt" to 6 - i) }
        for (count in 0..5) {
            val sessions = idle.take(count)
            val index = ConversationIndex(sessions.reversed())
            val page = index.Selection("", index.pins).compact(emptyRecord, 0L)
            assertEquals(sessions, page.rows)
            assertFalse(page.hasMore)
        }
        val pin = obj("id" to "P", "pinned" to true, "updatedAt" to 10)
        val index = ConversationIndex(idle.reversed() + pin)
        val selection = index.Selection("", index.pins)
        val page = selection.compact(emptyRecord, 0L)
        assertEquals(listOf(pin), page.pinned)
        assertEquals(idle.take(5), page.rows)
        assertTrue(page.hasMore)
        assertEquals(listOf(pin) + idle, selection.page().rows)
        assertEquals(listOf(idle.last()), index.Selection("Task 5", index.pins).page().rows)
    }

    @Test
    fun compactSessionsKeepTheSixthRowOnceUntilTenMinutesAfterItsLastSignal() {
        val now = 1_755_000_000_000L
        val pin = obj("id" to "P", "pinned" to true, "updatedAt" to 10)
        val recent = "ABCDE".mapIndexed { i, id -> obj("id" to "$id", "lastUserMessageAt" to 6 - i) }
        val working = obj("P" to obj("working" to true), "A" to obj("working" to true), "F" to obj("working" to true))
        fun compact(sixth: Record, activity: Record = emptyRecord, at: Long = now): ConversationPage {
            val index = ConversationIndex(listOf(sixth, pin) + recent.reversed() + sixth)
            return index.Selection("", index.pins).compact(activity, at)
        }
        val running = obj("id" to "F")
        val unseen = obj("id" to "F", "unseenCompletion" to true)
        val opened = obj("id" to "F", "lastActiveEndedAt" to now)
        assertEquals(listOf(pin), compact(running, working).pinned)
        assertEquals(recent + running, compact(running, working).rows)
        assertEquals(recent + unseen, compact(unseen, working).rows)
        assertEquals(recent + unseen, compact(unseen).rows)
        val grace = compact(opened)
        assertEquals(recent + opened, grace.rows)
        assertEquals(now + 600_000, grace.refreshAt)
        assertEquals(grace, compact(opened, at = now + 599_999))
        val expired = compact(opened, at = now + 600_000)
        assertEquals(recent, expired.rows)
        assertNull(expired.refreshAt)

        val unread = obj("id" to "G", "unseenCompletion" to true)
        val finishing = obj("id" to "H", "lastActiveEndedAt" to now - 599_000)
        val ended = obj("id" to "I", "lastActiveEndedAt" to now - 600_000)
        val index = ConversationIndex(recent + listOf(pin, running, unread, finishing, ended))
        val mixed = index.Selection("", index.pins)
        val page = mixed.compact(working, now)
        assertEquals(recent + listOf(running, unread, finishing), page.rows)
        assertEquals(now + 1000, page.refreshAt)
        assertEquals(recent + listOf(running, unread), mixed.compact(working, now + 1000).rows)
    }

    @Test
    fun compactSessionsUseDaemonTransitionsBeyondTheFirstPageAndDropDeletedRows() {
        val now = 1_755_000_000_000L
        val idle = List(45) { i -> obj("id" to "s$i", "updatedAt" to now - i) }
        val recent = idle.take(5)
        val working = obj("last" to obj("working" to true))
        fun compact(last: Record?, activity: Record = emptyRecord, at: Long = now): ConversationPage {
            val index = ConversationIndex(idle + listOfNotNull(last))
            return index.Selection("", index.pins).compact(activity, at)
        }
        val last = obj("id" to "last")
        val unseen = obj("id" to "last", "unseenCompletion" to true)
        val opened = obj("id" to "last", "lastActiveEndedAt" to now)
        assertEquals(recent + last, compact(last, working).rows)
        assertEquals(recent + last, compact(last, obj("last" to obj("waitingFor" to "permission"))).rows)
        assertEquals(recent + unseen, compact(unseen, at = now + 900_000).rows)
        assertEquals(recent + opened, compact(opened, at = now + 599_999).rows)
        assertEquals(recent, compact(opened, at = now + 600_000).rows)
        val resumed = compact(opened, working, now + 600_000)
        assertEquals(recent + opened, resumed.rows)
        assertNull(resumed.refreshAt)
        val finished = obj("id" to "last", "lastActiveEndedAt" to now + 700_000)
        assertEquals(now + 1_300_000, compact(finished, at = now + 800_000).refreshAt)
        assertEquals(recent, compact(null, working).rows)
    }

    @Test
    fun compactGraceUsesTheLaterDaemonOpeningOrEndWithoutReordering() {
        val now = 1_755_000_000_000L
        val idle = "XYABC".map { obj("id" to "$it", "lastUserMessageAt" to 10) }
        val older = listOf(
            obj("id" to "D", "lastUserMessageAt" to 3, "lastOpenedAt" to now - 599_000),
            obj("id" to "E", "lastUserMessageAt" to 2, "lastOpenedAt" to now, "lastActiveEndedAt" to now - 600_000),
            obj("id" to "F", "lastUserMessageAt" to 1, "lastOpenedAt" to now - 599_999, "lastActiveEndedAt" to now - 1),
            obj("id" to "G", "lastUserMessageAt" to 0, "lastOpenedAt" to 0, "updatedAt" to now))
        val selection = ConversationIndex(idle + older.reversed()).Selection("", emptySet())
        val initial = selection.compact(emptyRecord, now)
        assertEquals(idle + older.take(3), initial.rows)
        assertEquals(now + 1000, initial.refreshAt)
        val expired = selection.compact(emptyRecord, now + 1000, previous = initial.displayedRows)
        assertEquals(idle + older.slice(1..2), expired.rows)
        assertEquals(initial.rows, expired.displayedRows)
        assertEquals(listOf("D"), expired.exiting)
        assertEquals(now + 599_999, expired.refreshAt)
        assertEquals(idle, selection.compact(emptyRecord, now + 600_000).rows)
        assertEquals(idle + older, selection.page().rows)
    }

    @Test
    fun compactExitsKeepOnlyCurrentUnpinnedRowsAndCancelOnReturn() {
        fun rows(ids: String) = ids.map { obj("id" to "$it", "title" to "$it") }
        fun project(catalog: List<Record>, previous: ConversationPage? = null, activity: Record = emptyRecord): ConversationPage {
            val index = ConversationIndex(catalog)
            return index.Selection("", index.pins).compact(activity, 1_755_000_000_000, previous = previous?.displayedRows.orEmpty())
        }
        val first = project(rows("XYABC"))
        val displaced = project(rows("DXYABC"), first)
        assertEquals(rows("DXYAB"), displaced.rows)
        assertTrue(displaced.hasMore)
        assertEquals(rows("DXYABC"), displaced.displayedRows)
        assertEquals(listOf("C"), displaced.exiting)
        val renamed = obj("id" to "C", "title" to "Renamed")
        val updated = rows("EDXYAB") + renamed
        val overlapping = project(updated + updated, displaced)
        assertEquals(updated, overlapping.displayedRows)
        assertEquals(listOf("B", "C"), overlapping.exiting)
        val resumed = project(updated, overlapping, obj("C" to obj("working" to true)))
        assertEquals(updated, resumed.displayedRows)
        assertEquals(listOf("B"), resumed.exiting)
        assertEquals(first, project(rows("XYABC"), resumed))
        val pinned = obj("id" to "C", "pinned" to true)
        val moved = project(rows("EDXYA") + pinned, overlapping)
        assertEquals(listOf(pinned), moved.pinned)
        assertEquals(rows("EDXYA"), moved.rows)
        assertTrue(moved.exiting.isEmpty())
    }

    @Test
    fun pinsComeFromDaemonAndLegacyPinsAreClearedOnlyAfterAck() = runTest {
        val storage = MemoryStorage()
        val profile = Endpoint("Fixture", "wss://daemon.test/sos", pins = setOf("old"))
        storage.savePreferences(Endpoints(profile.id, listOf(profile)).encode())
        withController(storage = storage) { controller, (wire) ->
            val migrate = controller.task { controller.setPinned(profile.id, "old", true, ifUnset = true) }
            runCurrent()
            val request = wire.take("session.set_pinned")
            assertEquals("old", request.str("sessionId"))
            assertTrue(request.flag("pinned") && request.flag("ifUnset"))
            assertEquals(setOf("old"), Endpoints.load(storage).saved.single().pins)
            wire.reply(request, "session.pinned", "sessionId" to "old", "pinned" to false)
            migrate.join()
            val pin = controller.task { controller.setPinned(profile.id, "new", true) }
            runCurrent()
            val change = wire.take("session.set_pinned")
            assertTrue(change.flag("pinned") && !change.flag("ifUnset"))
            wire.reply(change, "session.pinned", "sessionId" to "new", "pinned" to true)
            pin.join()
            assertTrue(Endpoints.load(storage).saved.single().pins.isEmpty())
            val sessions = listOf(obj("id" to "old", "pinned" to false), obj("id" to "new", "pinned" to true))
            wire.emit("sessions.changed", "catalogChanged" to true, "sessions" to sessions)
            runCurrent()
            val index = ConversationIndex(controller.state.value.catalogUpdate!!.items("sessions"))
            assertEquals(listOf(sessions[1]), index.Selection("", index.pins).compact(emptyRecord, 0).pinned)
        }
    }

    @Test
    fun tagsAreSentToTheDaemonAndNotSavedInPreferences() = runTest {
        val storage = MemoryStorage()
        withController(storage = storage) { controller, (wire) ->
            val endpoint = controller.state.value.endpoint
            val save = controller.task { controller.setTags(endpoint, "s1", splitTags("Web  urgent WEB ")) }
            runCurrent()
            val request = wire.take("session.set_tags")
            assertEquals("s1", request.str("sessionId"))
            assertEquals(listOf("web", "urgent"), request.words("tags"))
            wire.reply(request, "session.tagged", "sessionId" to "s1", "tags" to request.words("tags"))
            save.join()
            assertTrue(Endpoints.load(storage).saved.single().legacyTags.isEmpty())
        }
    }

    @Test
    fun addingTagsSendsOnlyNewWordsAndKeepsLocalDrafts() = runTest {
        val storage = MemoryStorage()
        val profile = Endpoint("Fixture", "wss://daemon.test/sos", legacyTags = mapOf("s1" to setOf("private")))
        storage.savePreferences(Endpoints(profile.id, listOf(profile)).encode())
        withController(storage = storage) { controller, (wire) ->
            val added = splitTags("urgent Mobile urgent")
            val save = controller.task { controller.addTags(profile.id, "s1", added) }
            runCurrent()
            val request = wire.take("session.add_tags")
            assertEquals("s1", request.str("sessionId"))
            assertEquals(listOf("urgent", "mobile"), request.words("tags"))
            wire.reply(request, "session.tagged", "sessionId" to "s1", "tags" to listOf("web", "urgent", "mobile"))
            save.join()
            assertEquals(profile.legacyTags, Endpoints.load(storage).saved.single().legacyTags)
            assertFailsWith<IllegalStateException> { controller.addTags("other", "s1", added) }
            wire.assertNoRequest()
        }
    }

    @Test
    fun drawerRequiresAllTagsBeforePagingAndSearching() {
        val pins = setOf("s1", "s2")
        val filter = setOf("web", "urgent")
        val tags = mapOf("s1" to filter, "s2" to setOf("web"), "s3" to filter, "s29" to setOf("urgent"))
        val sessions = List(30) { i -> obj("id" to "s$i", "title" to "Chat $i", "updatedAt" to i, "tags" to tags["s$i"]) }
        val index = ConversationIndex(sessions)
        assertEquals(listOf("urgent", "web"), index.availableTags)
        val selection = index.Selection("", pins, filter)
        val compact = selection.compact(emptyRecord, 0)
        assertEquals(listOf(sessions[1]), compact.pinned)
        assertEquals(listOf(sessions[3]), compact.rows)
        val page = selection.page()
        assertEquals(listOf(sessions[3], sessions[1]), page.rows)
        assertEquals(page, index.Selection("Chat", pins, filter).page())
        assertFalse(page.hasMore)
        val searched = index.Selection("Chat 3", pins, filter).page()
        assertTrue(searched.pinned.isEmpty())
        assertEquals(listOf(sessions[3]), searched.rows)
    }

    @Test
    fun drawerPagesKeepStableOrderPinsAndSearchAcrossTheWholeCatalog() {
        val sessions = List(55) { i ->
            obj("id" to "s$i", "title" to if (i == 2) "Réunion" else "Task $i", "updatedAt" to 100 - i,
                "lastUserMessageAt" to i / 3)
        }
        val pins = setOf("s0", "s49", "removed")
        val expected = sessions.sortedByDescending { it.long("lastUserMessageAt") }
        val index = ConversationIndex(sessions)
        val selection = index.Selection("", pins)
        val first = selection.page()
        assertTrue(first.pinned.isEmpty())
        assertEquals(expected.take(20), first.rows)
        assertTrue(first.hasMore)
        assertSame(first, selection.page())
        assertEquals(expected.take(40), selection.page(40).rows)
        val all = selection.page(60)
        assertEquals(expected, all.rows)
        assertFalse(all.hasMore)
        assertEquals(listOf(sessions[2]), index.Selection("REUNION", pins).page().rows)
        val tasks = index.Selection("task", pins)
        assertEquals(20, tasks.page().rows.size)
        assertTrue(tasks.page().hasMore)
        assertEquals(tasks.page().rows, tasks.page(40).rows.take(20))
        assertEquals(first, index.Selection(" ", pins).page())
        assertFalse(ConversationIndex(sessions.take(20)).Selection("", emptySet()).page().hasMore)
    }

    @Test
    fun drawerPreservesTimestampFallbackAndTiesAcrossPageBoundary() {
        val sessions = List(70) { i ->
            val sent = 1_755_000_000_000L - (i * 13 % 25)
            if (i % 3 == 0) obj("id" to "s$i", "updatedAt" to sent)
            else obj("id" to "s$i", "lastUserMessageAt" to sent, "updatedAt" to sent + 50_000)
        } + obj("id" to "empty", "lastUserMessageAt" to 0L, "updatedAt" to Long.MAX_VALUE)
        val index = ConversationIndex(sessions)
        val ordered = sessions.sortedByDescending { it.long("lastUserMessageAt") ?: it.long("updatedAt") }
        for (pins in listOf(emptySet(), setOf("s1", "s13", "s51"), sessions.mapTo(mutableSetOf()) { it.str("id") })) {
            val selection = index.Selection("", pins)
            for (limit in listOf(20, 40, 80)) {
                val page = selection.page(limit)
                assertTrue(page.pinned.isEmpty())
                assertEquals(ordered.take(limit), page.rows)
                assertEquals(ordered.size > limit, page.hasMore)
            }
        }
    }

    @Test
    fun drawerReusesPushedCatalogUntilInvalidatedOrClosed() = runTest {
        withController { controller, (wire) ->
            val sessions = listOf(session("s1"))
            wire.emit("sessions.changed", "catalogChanged" to true, "sessions" to sessions)
            wire.emit("sessions.changed", "catalogChanged" to false, "activity" to obj("s1" to obj("working" to true)))
            runCurrent()
            assertEquals(sessions, controller.state.value.catalogUpdate?.items("sessions"))
            wire.emit("sessions.changed", "catalogChanged" to true)
            runCurrent()
            assertNull(controller.state.value.catalogUpdate)
            wire.emit("sessions.changed", "catalogChanged" to true, "sessions" to emptyList<Record>())
            runCurrent()
            assertNotNull(controller.state.value.catalogUpdate)
            controller.stopWatchingSessions()
            runCurrent()
            assertNull(controller.state.value.catalogUpdate)
            wire.take("session.unwatch")
            wire.assertNoRequest()
        }
    }

    @Test
    fun pinsSurviveReloadWithoutCrossingDaemons() {
        val storage = MemoryStorage()
        val a = Endpoint("First", normalizedEndpoint("wss://first.example"), setOf("s1"))
        val b = Endpoint("Second", normalizedEndpoint("wss://second.example"))
        val config = Endpoints(a.url, listOf(a, b))
        storage.savePreferences(config.encode())
        assertEquals(config, Endpoints.load(storage))
    }

    @Test
    fun portalAccountsAreDistinguishedByAddressAndOnlyDirectNamesMustBeUnique() = runTest {
        val storage = MemoryStorage()
        val first = Endpoint("", "wss://one.test/sos", portal = PortalAccount("https://one.test", "élise"))
        val second = first.copy(portal = PortalAccount("https://two.test:8443", "élise"))
        assertEquals("Élise", first.name)
        assertEquals("Élise", second.name)
        assertNotEquals(first.id, second.id)
        assertEquals("two.test:8443", second.portal?.address)
        storage.savePreferences(Endpoints(saved = listOf(first, second)).encode())
        val controller = MobileController(storage, dispatcher = StandardTestDispatcher(testScheduler)) { _, _ ->
            TestWire().apply { emit("daemon.ready", "protocolVersion" to ProtocolVersion, "info" to emptyRecord) }
        }
        try {
            controller.connect("Élise", first.url, "a".repeat(64))
            runCurrent()
            assertTrue(controller.state.value.connected)
            controller.connect("élise", "wss://other.test", "b".repeat(64))
            runCurrent()
            assertContains(controller.state.value.failure, "unique connection name")
            controller.connect("Office", first.url, "")
            runCurrent()
            assertEquals(listOf(first, second, Endpoint("Office", first.url)), Endpoints.load(storage).saved)
        } finally { controller.close() }
    }

    @Test
    fun temporaryCountdownIsReplacedByEveryActivitySnapshot() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            wire.emit("sessions.changed", "activity" to obj("temp" to obj("expiresInMs" to 5000)))
            runCurrent()
            assertTrue(controller.state.value.sessionExpiries.getValue("temp").hasNotPassedNow())
            wire.emit("sessions.changed", "activity" to obj("temp" to obj("openedBy" to "web")))
            runCurrent()
            assertTrue(controller.state.value.sessionExpiries.isEmpty())
        }
    }

    @Test
    fun otherSendersUpdateTheDrawerWithoutConsumingOurDraft() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            controller.editDraft("Keep me")
            wire.emit("sessions.changed", "catalogChanged" to true, "activity" to obj("s1" to obj("working" to true)))
            wire.emit("message.accepted", "turnRequestId" to "other", "info" to obj("send_wait_ms" to 10000))
            runCurrent()
            controller.submit()
            with(controller.state.value) {
                assertTrue(busy)
                assertTrue(sessionActivity.obj("s1").flag("working"))
                assertEquals(1L, catalogRevision)
                assertEquals("Keep me", draft.text)
                assertNull(queued)
            }
            wire.emit("session.updated", "info" to obj("send_wait_ms" to 0))
            runCurrent()
            assertNull(controller.state.value.sendDeadline)
        }
    }

    @Test
    fun codexRemainingFollowsRuntimeSnapshotsAndClearsWhenUnavailable() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            assertNull(controller.state.value.codexRemainingPercent)
            for (value in listOf(72, 0, 100)) {
                wire.emit("session.updated", "info" to obj("provider" to "openai", "model" to "gpt-5", "codex_remaining_percent" to value))
                runCurrent()
                assertEquals(value, controller.state.value.codexRemainingPercent)
            }
            wire.emit("reasoning.updated", "info" to obj("reasoning" to "medium"))
            runCurrent()
            assertEquals(100, controller.state.value.codexRemainingPercent)
            for (value in listOf(null, -1, 101, 2.5, "72")) {
                wire.emit("session.updated", "info" to obj("provider" to "openai", "model" to "gpt-5", "codex_remaining_percent" to value))
                runCurrent()
                assertNull(controller.state.value.codexRemainingPercent)
            }
            wire.emit("model.selected", "info" to obj("provider" to "fixture", "model" to "example-model", "codex_remaining_percent" to 72))
            runCurrent()
            assertNull(controller.state.value.codexRemainingPercent)
            wire.emit("model.selected", "info" to obj("provider" to "openai", "model" to "", "codex_remaining_percent" to 72))
            runCurrent()
            assertNull(controller.state.value.codexRemainingPercent)
        }
    }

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
    fun memoryModeUsesConfirmedSessionInfoAndLeavesTheDraftAlone() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            assertEquals(MemoryMode.OFF, controller.state.value.memoryMode)
            assertFailsWith<IllegalStateException> { controller.setMemoryMode(controller.state.value, MemoryMode.READ_WRITE) }
            wire.assertNoRequest()
            wire.emit("session.updated", "info" to obj("memoryMode" to "unknown"))
            runCurrent()
            controller.editDraft("Next question")
            val target = controller.state.value
            assertEquals(MemoryMode.OFF, target.memoryMode)
            val change = async { controller.setMemoryMode(target, MemoryMode.READ_ONLY) }
            runCurrent()
            val request = wire.take("memory.set")
            assertEquals("read_only", request.str("memoryMode"))
            assertEquals(MemoryMode.OFF, controller.state.value.memoryMode)
            wire.reply(request, "memory.updated", "info" to obj("memoryMode" to "read_only"))
            change.await()
            assertEquals(MemoryMode.READ_ONLY, controller.state.value.memoryMode)
            val failure = async { runCatching { controller.setMemoryMode(target, MemoryMode.OFF) } }
            runCurrent()
            val off = wire.take("memory.set")
            assertEquals("off", off.str("memoryMode"))
            wire.reply(off, "request.failed", "error" to "Not saved")
            assertEquals("Not saved", failure.await().exceptionOrNull()?.message)
            assertEquals(MemoryMode.READ_ONLY, controller.state.value.memoryMode)
            wire.emit("session.updated", "info" to obj("memoryMode" to "read_write"))
            runCurrent()
            assertEquals(MemoryMode.READ_WRITE, controller.state.value.memoryMode)
            assertEquals("Next question", controller.state.value.draft.text)
            assertEquals(target.records, controller.state.value.records)
            wire.assertNoRequest()
        }
    }

    @Test
    fun sharedMemoryManagementWorksWhileOffAndRejectsStaleWorkspaceActions() = runTest {
        withController(info = obj("memoryMode" to "off", "workspace" to "/fixture")) { controller, (wire) ->
            val target = controller.state.value
            val global = async { controller.listMemories(target, MemoryScope.GLOBAL) }
            runCurrent()
            val listing = wire.take("memory.list")
            assertEquals("global", listing.str("scope"))
            wire.reply(listing, "memory.listed", "scope" to "global", "memories" to emptyList<Record>())
            assertTrue(global.await().isEmpty())

            val scope = MemoryScope.REPOSITORY
            val summary = obj("id" to "m1", "title" to "Search", "description" to "Rank matches", "scope" to "repository",
                "date" to "2026-06-15", "sourceSession" to "s1")
            val list = async { controller.listMemories(target, scope) }
            runCurrent()
            val repository = wire.take("memory.list")
            assertEquals("repository", repository.str("scope"))
            wire.reply(repository, "memory.listed", "scope" to "repository", "memories" to listOf(summary))
            assertEquals(listOf(summary), list.await())
            val read = async { controller.readMemory(target, scope, "m1") }
            runCurrent()
            val detail = wire.take("memory.read")
            assertEquals("m1", detail.str("id"))
            val memory = Record(summary + obj("content" to "Sort by relevance."))
            wire.reply(detail, "memory.detail", "memory" to memory)
            assertEquals(memory, read.await())

            val draft = MemoryDraft("Ranking", "Order", "Rank first.\nLimit next.")
            val save = async { controller.updateMemory(target, scope, "m1", draft) }
            runCurrent()
            val update = wire.take("memory.update")
            assertEquals("m1", update.str("id"))
            assertEquals(draft, MemoryDraft(update))
            assertFalse("scope" in update || "date" in update || "sourceSession" in update)
            val saved = Record(memory + obj("title" to "Ranking", "description" to "Order", "content" to "Confirmed"))
            wire.reply(update, "memory.saved", "memory" to saved)
            assertEquals(saved, save.await())
            val remove = async { controller.deleteMemory(target, "m1") }
            runCurrent()
            val deletion = wire.take("memory.delete")
            assertEquals("m1", deletion.str("id"))
            wire.reply(deletion, "memory.deleted", "id" to "m1")
            remove.await()
            wire.emit("session.updated", "info" to obj("workspace" to "/elsewhere"))
            runCurrent()
            assertFailsWith<IllegalArgumentException> { controller.deleteMemory(target, "m1") }
            assertEquals(MemoryMode.OFF, controller.state.value.memoryMode)
            wire.assertNoRequest()
        }
    }

    @Test
    fun explicitReasoningWaitsForConfirmationAndDoesNotChangeTheRunningTurn() = runTest {
        withController { controller, (wire) ->
            val message = connectSession(controller, wire)
            val info = obj("provider" to "fixture", "model" to "model-a", "reasoning" to "low", "execution_reasoning" to "low",
                "reasoning_levels" to listOf("low", "high"), "context_limit" to 75_321)
            wire.emit("message.accepted", "turnRequestId" to "other", "info" to info)
            runCurrent()
            controller.editDraft("Next question")
            val target = controller.state.value
            val saving = async { controller.selectReasoning(target, "high") }
            runCurrent()
            val request = wire.take("reasoning.set")
            assertEquals("fixture", request.str("provider"))
            assertEquals("model-a", request.str("model"))
            assertEquals("high", request.str("reasoning"))
            assertEquals("low", controller.state.value.info.str("reasoning"))
            wire.reply(request, "reasoning.updated", "info" to obj("reasoning" to "high"))
            saving.await()
            with(controller.state.value) {
                assertEquals("high", this.info.str("reasoning"))
                assertEquals("low", this.info.str("execution_reasoning"))
                assertEquals(75_321L, this.info.long("context_limit"))
                assertEquals(listOf(message), records)
                assertEquals("Next question", draft.text)
            }
            wire.emit("session.updated", "info" to obj("model" to "model-b"))
            runCurrent()
            assertFailsWith<IllegalArgumentException> { controller.selectReasoning(target, "low") }
            wire.assertNoRequest()
        }
    }

    @Test
    fun providerRetryClearsOnRecoveryOrTerminalFailure() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            wire.emit("message.accepted", "turnRequestId" to "other")
            val retry = obj("attempt" to 1, "error" to "OpenAI HTTP error 503", "seconds" to 2)
            wire.emit("execution.retry", "retry" to retry)
            runCurrent()
            assertEquals(retry, controller.state.value.retry)
            wire.emit("execution.retry", "retry" to obj("attempt" to 0))
            runCurrent()
            assertTrue(controller.state.value.retry.isEmpty())
            assertTrue(controller.state.value.busy)
            wire.emit("execution.retry", "retry" to retry)
            wire.emit("execution.failed", "error" to "Generation failed")
            runCurrent()
            assertTrue(controller.state.value.retry.isEmpty())
            assertFalse(controller.state.value.busy)
            assertEquals("Generation failed", controller.state.value.failure)
        }
    }

    @Test
    fun compactionShowsOnlyCorrectionCountsAndResumesOnlyAnAutomaticTurn() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            controller.summarize(recap = false).join()
            val request = wire.take("session.compact")
            wire.reply(request, "compaction.started")
            runCurrent()
            assertTrue(controller.state.value.compacting)
            assertEquals("", controller.state.value.compactionAttempt)
            wire.reply(request, "compaction.cancelled")
            runCurrent()
            assertFalse(controller.state.value.busy)
            assertFalse(controller.state.value.compacting)

            wire.emit("message.accepted", "turnRequestId" to "other")
            wire.emit("compaction.started", "automatic" to true)
            for (attempt in listOf(1, 2, 3, 1)) {
                wire.emit("compaction.progress", "automatic" to true, "attempt" to attempt, "limit" to 3)
                runCurrent()
                assertTrue(controller.state.value.compacting)
                assertEquals(if (attempt == 1) "" else "$attempt / 3", controller.state.value.compactionAttempt)
            }
            val checkpoint = obj("id" to "summary", "role" to "assistant", "compaction" to obj("source" to 3),
                "content" to listOf(obj("type" to "text", "text" to "Saved context")))
            wire.emit("compaction.completed", "automatic" to true, "messages" to listOf(checkpoint))
            runCurrent()
            with(controller.state.value) {
                assertFalse(compacting)
                assertEquals(Work.RUNNING, work)
                assertEquals(checkpoint, records.last())
            }
            wire.assertNoRequest()
        }
    }

    @Test
    fun steeringStaysWithTheOriginalProfileEvenForTheSameSessionId() = runTest {
        val storage = MemoryStorage()
        val other = Endpoint("", "wss://daemon.test/sos", portal = PortalAccount("https://portal.test", "alice"), lastSession = "s1")
        storage.savePreferences(Endpoints(other.id, listOf(other)).encode())
        storage.saveToken(other.id, "0".repeat(64))
        withController(connectionCount = 3, storage = storage) { controller, (first, second, third) ->
            val sent = firstMessage(controller, first)
            first.reply(sent, "session.created", "session" to session("s1"), "steeringToken" to "d".repeat(64))
            runCurrent()
            val original = controller.state.value.endpoints.saved.single { it.id != other.id }
            controller.select(other)
            runCurrent()
            val attach = second.take("session.attach")
            assertFalse("steeringToken" in attach)
            second.history(attach, session("s1"), emptyList())
            runCurrent()
            second.finishBtwList()
            controller.select(original)
            runCurrent()
            assertEquals("d".repeat(64), third.take("session.attach").str("steeringToken"))
        }
    }

    @Test
    fun steeringSurvivesRepeatedDropsOnlyWhileTheAcceptedTurnIsLive() = runTest {
        val token = "a1".repeat(32)
        val storage = MemoryStorage()
        withController(connectionCount = 4, storage = storage) { controller, (first, second, third, fourth) ->
            connectSession(controller, first)
            val sent = firstMessage(controller, first)
            first.reply(sent, "message.accepted", "session" to session("s1"), "steeringToken" to token)
            runCurrent()
            assertFalse(token in storage.preferences().orEmpty())
            assertFalse(token in controller.state.value.toString())

            first.drop()
            advanceTimeBy(1_000)
            val resume = second.take("session.attach")
            assertEquals(token, resume.str("steeringToken"))
            second.history(resume, session("s1"), emptyList(), info = queueInfo,
                live = obj("executing" to true, "turnRequestId" to sent.str("requestId")))
            runCurrent()
            second.finishBtwList()
            controller.editDraft("Follow-up")
            controller.submit()
            runCurrent()
            val queue = second.take("message.queue")
            assertFalse("steeringToken" in queue)
            second.drop()
            advanceTimeBy(2_000)
            val retry = third.take("session.attach")
            assertEquals(token, retry.str("steeringToken"))
            third.history(retry, session("s1"), emptyList(), info = queueInfo,
                live = obj("executing" to true, "turnRequestId" to queue.str("requestId")))
            runCurrent()
            third.finishBtwList()
            third.drop()
            advanceTimeBy(4_000)
            assertFalse("steeringToken" in fourth.take("session.attach"))
        }
    }

    @Test
    fun manualNavigationAndReconnectKeepEachTurnPrivateUntilRestart() = runTest {
        val storage = MemoryStorage()
        withController(connectionCount = 2, storage = storage) { controller, (first, second) ->
            val sent = firstMessage(controller, first)
            first.reply(sent, "session.created", "session" to session("s1"), "steeringToken" to "b".repeat(64))
            runCurrent()
            controller.task { controller.freshSession() }
            runCurrent()
            first.reply(first.take("session.new"), "session.reset")
            runCurrent()
            val other = firstMessage(controller, first)
            first.reply(other, "session.created", "session" to session("s2"), "steeringToken" to "c".repeat(64))
            first.emit("sessions.changed", "activity" to obj("s1" to obj("working" to true), "s2" to obj("working" to true)))
            runCurrent()
            controller.task { controller.attach("s1") }
            runCurrent()
            val manual = first.take("session.attach")
            assertEquals("b".repeat(64), manual.str("steeringToken"))
            first.history(manual, session("s1"), emptyList(),
                live = obj("executing" to true, "turnRequestId" to sent.str("requestId")))
            runCurrent()
            first.finishBtwList()
            controller.disconnect().join()
            controller.start()
            runCurrent()
            val restored = second.take("session.attach")
            assertEquals("b".repeat(64), restored.str("steeringToken"))
            second.history(restored, session("s1"), emptyList())
            runCurrent()
            second.finishBtwList()
            controller.task { controller.attach("s2") }
            runCurrent()
            val back = second.take("session.attach")
            assertEquals("c".repeat(64), back.str("steeringToken"))
            second.history(back, session("s2"), emptyList(), live = obj("executing" to true, "turnRequestId" to other.str("requestId")))
            runCurrent()
            second.finishBtwList()
            second.assertNoRequest()
        }
        withController(storage = storage) { _, (wire) ->
            assertFalse("steeringToken" in wire.take("session.attach"))
        }
    }

    @Test
    fun detachedCompletionForgetsOnlyItsOwnTokenAndDoesNotInterruptTheOpenQueue() = runTest {
        withController { controller, (wire) ->
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "session.created", "session" to session("s1"), "steeringToken" to "a".repeat(64))
            runCurrent()
            controller.task { controller.attach("s2") }
            runCurrent()
            val open = wire.take("session.attach")
            assertFalse("steeringToken" in open)
            val live = obj("executing" to true, "turnRequestId" to "peer", "queued" to obj("requestId" to "q", "text" to "Next"))
            wire.history(open, session("s2"), emptyList(), live = live, info = queueInfo)
            runCurrent()
            wire.finishBtwList()
            wire.emit("sessions.changed", "activity" to obj("s2" to obj("working" to true)))
            wire.emit("execution.completed", "sessionId" to "s1")
            runCurrent()
            assertEquals("peer", controller.state.value.turnRequestId)
            assertEquals("Next", controller.state.value.pending?.text)
            controller.task { controller.attach("s1") }
            runCurrent()
            assertFalse("steeringToken" in wire.take("session.attach"))
        }
    }

    @Test
    fun onlyTheQueuedSenderCanResumeAContinuedTurn() = runTest {
        for (kind in listOf("execution.completed", "message.queued", "message.queue_changed")) {
            withController(connectionCount = 2) { controller, (first, second) ->
                val sent = firstMessage(controller, first)
                first.reply(sent, "session.created", "session" to session("s1"), "steeringToken" to "a".repeat(64))
                runCurrent()
                controller.editDraft("Next turn")
                controller.submit()
                runCurrent()
                val queue = first.take("message.queue")
                val turn = queue.str("requestId")
                val token = "f".repeat(64)
                if (kind == "execution.completed") first.reply(queue, "message.queued", "sessionId" to "s1")
                else first.emit("execution.completed")
                val fields = arrayOf("sessionId" to "s1", "continued" to turn, "steeringToken" to token)
                if (kind == "message.queued") first.reply(queue, kind, *fields) else first.emit(kind, *fields)
                runCurrent()
                assertNull(controller.state.value.pending)
                assertEquals(turn, controller.state.value.turnRequestId)
                assertFalse(token in controller.state.value.toString())
                first.assertNoRequest()
                first.drop()
                advanceTimeBy(1_000)
                val resume = second.take("session.attach")
                assertEquals(token, resume.str("steeringToken"), kind)
                second.history(resume, session("s1"), emptyList(), info = queueInfo, live = obj("executing" to true, "turnRequestId" to turn))
                runCurrent()
                second.finishBtwList()
                second.emit("execution.completed", "continued" to "another-client", "steeringToken" to "e".repeat(64))
                runCurrent()
                controller.task { controller.attach("s1") }
                runCurrent()
                assertFalse("steeringToken" in second.take("session.attach"))
            }
        }
    }

    @Test
    fun endedAndRetractedTurnsLeaveNoSteeringTokenForReconnect() = runTest {
        for (event in listOf("execution.completed", "execution.failed", "execution.cancelled", "message.retracted")) {
            withController(connectionCount = 2) { controller, (first, second) ->
                val sent = firstMessage(controller, first)
                first.reply(sent, "session.created", "session" to session("s1"), "steeringToken" to "c".repeat(64))
                first.emit("harness.message_arrived", "messages" to listOf(textRecord("u", "user", "First message")))
                if (event == "execution.completed") first.emit(event, "continued" to "queued-successor")
                else first.emit(event, "sessionId" to "s1", "messageId" to "u")
                runCurrent()
                first.drop()
                advanceTimeBy(1_000)
                assertFalse("steeringToken" in second.take("session.attach"), event)
            }
        }
    }

    @Test
    fun reattachesToLivePermissionWithoutResubmittingOrLosingDrafts() = runTest {
        withController(connectionCount = 2) { controller, (first, second) ->
            val sent = firstMessage(controller, first)
            val message = textRecord("m1", "user", sent.str("text"))
            val token = "a".repeat(64)
            first.reply(sent, "session.created", "session" to session("s1"), "info" to queueInfo, "steeringToken" to token)
            first.emit("harness.message_arrived", "messages" to listOf(message))
            val permission = obj("type" to "permission.requested", "permissionId" to "p1", "toolName" to "write", "sessionId" to "s1")
            first.emit(permission)
            runCurrent()
            assertEquals(permission, controller.state.value.permission)

            controller.editDraft("Queued follow-up")
            controller.submit()
            runCurrent()
            val queue = first.take("message.queue")
            assertEquals(sent.str("requestId"), queue.str("afterRequestId"))
            assertEquals("s1", queue.str("sessionId"))
            // Drop the socket before confirmation. The daemon snapshot settles the request.
            controller.editDraft("Next draft")
            first.drop()
            advanceTimeBy(1_000)
            val attach = second.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            assertEquals(token, attach.str("steeringToken"))
            assertFalse(controller.state.value.canCompose)
            assertTrue(controller.state.value.permission.isEmpty())
            controller.replyPermission("p1", "yes")
            runCurrent()
            second.assertNoRequest()

            second.history(attach, session("s1"), listOf(message), live = obj("executing" to true, "permission" to permission,
                "turnRequestId" to sent.str("requestId"), "queued" to queue), info = queueInfo)
            runCurrent()
            second.finishBtwList()
            assertEquals(Work.RUNNING, controller.state.value.work)
            assertEquals(permission, controller.state.value.permission)
            assertEquals("Next draft", controller.state.value.draft.text)
            assertEquals("Queued follow-up", controller.state.value.queued?.text)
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
            second.emit("execution.completed", "continued" to queue.str("requestId"), "messages" to listOf(textRecord("m2", "assistant", "Done")))
            runCurrent()
            assertEquals(Work.RUNNING, controller.state.value.work)
            assertEquals(queue.str("requestId"), controller.state.value.turnRequestId)
            assertNull(controller.state.value.queued)
            second.assertNoRequest()
            second.emit("execution.completed")
            runCurrent()
            assertEquals(Work.IDLE, controller.state.value.work)
            assertFalse(controller.state.value.answering)
            assertEquals(listOf("m1", "m2"), controller.state.value.records.map { it.str("id") })
            assertEquals("Next draft", controller.state.value.draft.text)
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
            advanceTimeBy(1_000)
            val attach = second.take("session.attach")
            assertEquals("s1", attach.str("sessionId"))
            assertFalse("steeringToken" in attach)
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
            advanceTimeBy(1_000)
            assertTrue(controller.state.value.connected)
            assertEquals("First message", controller.state.value.draft.text)
            assertTrue(controller.state.value.uncertainSend)
            second.assertNoRequest()
        }
    }

    @Test
    fun onlyTheFirstSendHasAPendingTitle() = runTest {
        withController { controller, (wire) ->
            assertFalse(controller.state.value.pendingTitle)
            val sent = firstMessage(controller, wire)
            assertTrue(controller.state.value.pendingTitle)
            wire.reply(sent, "session.created", "session" to session("s1"))
            runCurrent()
            assertFalse(controller.state.value.pendingTitle)
            wire.emit("execution.completed")
            runCurrent()
            firstMessage(controller, wire)
            assertFalse(controller.state.value.pendingTitle)
        }
    }

    @Test
    fun quotesStayPlainOnTheWireAndRenderIdenticallyAfterReopening() = runTest {
        withController { controller, (wire) ->
            val text = "Avant \"bonjour\" après 'c'est prêt' et \"ouvert"
            controller.editDraft(text)
            controller.submit()
            runCurrent()
            val sent = wire.take("message.send")
            assertEquals(text, sent.str("text"))
            val user = textRecord("u", "user", sent.str("text"))
            wire.reply(sent, "session.created", "session" to session("first"))
            wire.emit("harness.message_arrived", "messages" to listOf(user))
            wire.emit("execution.completed")
            runCurrent()
            fun displayed() = (project(controller.state.value.records).first() as MessageRow).userText()
            val live = displayed()
            assertEquals(text, live.text)
            assertEquals(listOf("\"bonjour\"", "'c'est prêt'"), live.spanStyles.filter { it.item.color == Sand }.map { text.substring(it.start, it.end) })

            connectSession(controller, wire)
            controller.task { controller.attach("first") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("first"), listOf(user))
            runCurrent()
            assertEquals(live, displayed())
        }
    }

    @Test
    fun attachmentsStayEditableUntilSentAsTextAndImages() = runTest {
        withController { controller, (wire) ->
            val image = ImageAsset("fixture.png", "image/png", "AAAA", 3)
            val notes = documentAsset("notes.txt", "application/octet-stream", "Café\n".encodeToByteArray())
            controller.editDraft("Read these")
            controller.addAttachment(image)
            controller.addAttachment(notes)
            val draft = Draft("Read these", listOf(image, notes))
            assertEquals(draft, controller.state.value.draft)
            controller.removeAttachment(0)
            assertEquals(Draft("Read these", listOf(notes)), controller.state.value.draft)
            controller.removeAttachment(0)
            assertEquals(Draft("Read these"), controller.state.value.draft)
            controller.addAttachment(image)
            controller.addAttachment(notes)
            runCurrent()
            wire.assertNoRequest()
            controller.submit()
            runCurrent()
            val sent = wire.take("message.send")
            assertEquals("Read these\n\nAttached document \"notes.txt\":\nCafé\n", sent.str("text"))
            assertEquals(listOf(image.payload()), sent.items("images"))
            assertTrue(controller.state.value.draft.blank)
            wire.reply(sent, "request.failed", "error" to "Rejected")
            runCurrent()
            assertEquals(draft, controller.state.value.draft)
        }
    }

    private val pixelPng = kotlin.io.encoding.Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=")

    @Test
    fun annotatingTheSecondOfTwoIdenticalImagesReplacesOnlyItsSlotAndSendsOnlyPixels() = runTest {
        withController { controller, (wire) ->
            val target = assertNotNull(controller.state.value.annotationTarget)
            val photo = imageAsset("photo.jpg", byteArrayOf(-1, -40, -1, 0), 1, 1)
            val notes = documentAsset("notes.txt", "text/plain", "Notes".encodeToByteArray())
            controller.editDraft("/literal", commands = false)
            controller.addAttachment(photo)
            controller.addAttachment(notes)
            controller.addAttachment(photo)
            val source = photo.annotationSource().copy(previous = ImageAnnotation())
            assertNull(controller.saveAnnotation(target, source, pixelPng, IndexedValue(2, photo)))
            val first = controller.state.value.draft.images.last()
            assertEquals("photo-annotated.png", first.name)
            assertSame(source, first.annotationSource())
            assertNull(controller.saveAnnotation(target, first.annotationSource(), pixelPng, IndexedValue(2, first)))
            val draft = Draft("/literal", listOf(photo, notes, first), commands = false)
            assertEquals(draft, controller.state.value.draft)
            runCurrent()
            wire.assertNoRequest()
            controller.submit()
            runCurrent()
            val sent = wire.take("message.send")
            assertEquals(listOf(photo.payload(), imageAsset(first.name, pixelPng, 1, 1).payload()), sent.items("images"))
            wire.reply(sent, "request.failed", "error" to "Rejected")
            runCurrent()
            assertEquals(draft, controller.state.value.draft)
            controller.removeAttachment(2)
            assertEquals(listOf(photo, notes), controller.state.value.draft.attachments)
        }
    }

    @Test
    fun viewerAddsAnEditableCopyWithoutSendingAndStaleOrOversizedSavesLeaveTheDraftUntouched() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            val target = assertNotNull(controller.state.value.annotationTarget)
            val source = AnnotationSource("Desktop screenshot.png", pixelPng, ImageAnnotation())
            controller.editDraft("Look here")
            assertNull(controller.saveAnnotation(target, source, pixelPng, null))
            val copy = controller.state.value.draft.images.single()
            assertEquals("Desktop screenshot-annotated.png", copy.name)
            assertEquals("Look here", controller.state.value.draft.text)
            assertSame(source, copy.annotation)
            controller.removeAttachment(0)
            val large = ImageAsset("large.png", "image/png", "AAAA", ImageLimit)
            repeat(2) { controller.addAttachment(large) }
            val before = controller.state.value.draft
            fun rejected(message: String, bytes: ByteArray = pixelPng, slot: IndexedValue<ImageAsset>? = null,
                         context: WorkspaceTarget = target) {
                assertContains(assertNotNull(controller.saveAnnotation(context, source, bytes, slot)), message)
                assertSame(before, controller.state.value.draft)
            }
            rejected("attachment changed", slot = IndexedValue(0, copy))
            rejected("no longer available", context = target.copy(session = "s2"))
            rejected("no longer available", context = target.copy(epoch = target.epoch + 1))
            rejected("10 MiB")
            rejected("5 MiB", pixelPng.copyOf(ImageLimit + 1))
            rejected("dimensions", pixelPng.copyOf().apply { this[16] = 1 })
            rejected("PNG", byteArrayOf())
            repeat(6) { controller.addAttachment(DocumentAsset("a.txt", "", 0)) }
            assertContains(assertNotNull(controller.saveAnnotation(target, source, pixelPng, null)), "8 files")
            assertNull(controller.saveAnnotation(target, source, pixelPng, IndexedValue(0, large)))
            assertEquals(8, controller.state.value.draft.attachments.size)
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun annotationRequiresAnEditableAndAvailableComposer() {
        val state = MobileState(Endpoints(), connected = true, session = session("s1"))
        assertNotNull(state.annotationTarget)
        assertNull(state.copy(connected = false).annotationTarget)
        assertNull(state.copy(historyBusy = true).annotationTarget)
        assertNull(state.copy(restoring = true).annotationTarget)
        assertNull(state.copy(info = obj("implementation_archive" to true)).annotationTarget)
        assertNull(state.copy(session = obj("id" to "s1", "frozen" to true)).annotationTarget)
        assertNull(state.copy(question = obj("type" to "bash_prompt.requested")).annotationTarget)
    }

    @Test
    fun textDocumentsMatchWebEncodingAndFormatRules() {
        val notes = documentAsset("a\"b.MD", "", "\uFEFFHello\r\n".encodeToByteArray())
        val draft = Draft(attachments = listOf(notes))
        assertFalse(draft.blank)
        assertEquals("Attached document \"a\\\"b.MD\":\nHello\r\n", draft.checkedMessageText())
        assertEquals("", documentAsset("empty", "text/plain", byteArrayOf()).text)
        assertFailsWith<IllegalArgumentException> { documentAsset("report.pdf", "application/pdf", "PDF".encodeToByteArray()) }
        assertFailsWith<IllegalArgumentException> { documentAsset("notes.txt", "", byteArrayOf(-1)) }
        assertFailsWith<IllegalArgumentException> { documentAsset("notes.txt", "", byteArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> { documentAsset("notes.txt", "", ByteArray(80_001)) }
    }

    @Test
    fun attachmentBudgetsRejectAdditionsAndOversizedSendsWithoutClearingInput() = runTest {
        withController { controller, (wire) ->
            val notes = documentAsset("notes.txt", "text/plain", "é".repeat(40_000).encodeToByteArray())
            controller.editDraft("Keep this")
            controller.addAttachment(notes)
            val original = Draft("Keep this", listOf(notes))
            controller.addAttachment(documentAsset("one.md", "", byteArrayOf(65)))
            assertContains(controller.state.value.failure, "80 kB")
            assertEquals(original, controller.state.value.draft)
            val tooLong = "é".repeat(10_000)
            controller.editDraft(tooLong)
            controller.submit()
            runCurrent()
            assertContains(controller.state.value.failure, "100 kB")
            assertEquals(original.copy(text = tooLong), controller.state.value.draft)
            wire.assertNoRequest()
            controller.editDraft("")
            val image = ImageAsset("large.png", "image/png", "AAAA", ImageLimit)
            repeat(3) { controller.addAttachment(image) }
            assertContains(controller.state.value.failure, "10 MiB")
            assertEquals(listOf(image, image), controller.state.value.draft.images)
            repeat(6) { controller.addAttachment(documentAsset("empty.txt", "", byteArrayOf())) }
            assertContains(controller.state.value.failure, "8 files")
            assertEquals(8, controller.state.value.draft.attachments.size)
        }
    }

    @Test
    fun acknowledgedRejectionRestoresAttachmentsAndQueueInOrder() = runTest {
        withController { controller, (wire) ->
            val image = ImageAsset("fixture.png", "image/png", "AAAA", 3)
            controller.addAttachment(image)
            val sent = firstMessage(controller, wire)
            assertEquals(listOf(image.payload()), sent.items("images"))
            controller.editDraft("Queued")
            controller.submit()
            runCurrent()
            val queue = wire.take("message.queue")
            assertEquals(sent.str("requestId"), queue.str("afterRequestId"))
            assertEquals("", queue.str("sessionId"))
            controller.editDraft("Unsent")
            wire.reply(sent, "request.failed", "error" to "The provider is not configured.")
            wire.reply(queue, "request.failed", "error" to "The execution has ended")
            runCurrent()
            val state = controller.state.value
            assertEquals(Draft("First message\n\nQueued\n\nUnsent", listOf(image)), state.draft)
            assertEquals(Work.IDLE, state.work)
            assertFalse(state.uncertainSend)
            assertNull(state.queued)
            assertNull(state.unconfirmed)
            assertFalse(state.pendingTitle)
            wire.assertNoRequest()
        }
    }

    @Test
    fun switchingFromAnActiveTurnOnlyAsksAboutPendingInput() {
        val running = MobileState(Endpoints(), connected = true, work = Work.RUNNING)
        assertFalse(running.needsSwitchConfirmation)
        assertFalse(running.copy(draft = Draft("  \n")).needsSwitchConfirmation)
        assertTrue(running.copy(draft = Draft("Next message")).needsSwitchConfirmation)
        val image = ImageAsset("draft.png", "image/png", "AAAA", 3)
        assertTrue(running.copy(draft = Draft(attachments = listOf(image))).needsSwitchConfirmation)
        assertFalse(running.copy(queueId = "q", queued = Draft("Queued")).needsSwitchConfirmation)
        assertTrue(running.copy(queueEdit = QueueEdit("q", Draft("Sending"))).needsSwitchConfirmation)
        assertTrue(running.copy(work = Work.SENDING, unconfirmed = Draft("Sending")).needsSwitchConfirmation)
        assertFalse(running.copy(work = Work.IDLE, draft = Draft("Keep me")).needsSwitchConfirmation)
    }

    @Test
    fun daemonDefaultControlsTheFirstSendOnConnectAndAfterProviderSelection() = runTest {
        withController(info = obj("mode" to "slop")) { controller, (wire) ->
            assertEquals("slop", controller.state.value.mode)
            assertEquals("slop", firstMessage(controller, wire).str("mode"))
        }
        withController { controller, (wire) ->
            assertEquals("sane", controller.state.value.mode)
            controller.task { controller.ask("provider.select", "provider" to "fixture") }
            runCurrent()
            wire.reply(wire.take("provider.select"), "provider.selected", "info" to obj("mode" to "slop"))
            runCurrent()
            assertEquals("slop", controller.state.value.mode)
            assertEquals("slop", firstMessage(controller, wire).str("mode"))
        }
    }

    @Test
    fun confirmedModeAppliesBeforeAnySendAndNewChatUsesTheDaemonDefault() = runTest {
        withController { controller, (wire) ->
            controller.setMode("slop")
            runCurrent()
            val switch = wire.take("mode.set")
            assertEquals("slop", switch.str("mode"))
            assertFalse("remember" in switch)
            assertEquals("sane", controller.state.value.mode)
            wire.reply(switch, "mode.updated", "mode" to "slop")
            runCurrent()
            assertEquals("slop", controller.state.value.mode)
            controller.task { controller.freshSession() }
            runCurrent()
            val reset = wire.take("session.new")
            assertFalse("mode" in reset)
            wire.reply(reset, "session.reset", "info" to obj("mode" to "slop"))
            runCurrent()
            assertEquals("slop", controller.state.value.mode)
            assertEquals("slop", firstMessage(controller, wire).str("mode"))
        }
    }

    @Test
    fun attachedSlopNeverOverridesNewChatOrLegacySaneFallback() = runTest {
        for (reset in listOf(obj("mode" to "sane"), emptyRecord, obj("mode" to "invalid"))) {
            withController { controller, (wire) ->
                controller.task { controller.attach("old") }
                runCurrent()
                wire.history(wire.take("session.attach"), obj("id" to "old", "mode" to "slop"), emptyList(),
                    info = obj("mode" to "slop"))
                runCurrent()
                wire.finishBtwList()
                assertEquals("slop", controller.state.value.mode)
                controller.task { controller.freshSession() }
                runCurrent()
                wire.reply(wire.take("session.new"), "session.reset", "info" to reset)
                runCurrent()
                assertEquals("sane", controller.state.value.mode)
                assertEquals("sane", firstMessage(controller, wire).str("mode"))
                wire.assertNoRequest()
            }
        }
    }

    @Test
    fun pendingModeBlocksStaleSendsAndRejectionPreservesTheConfirmedModeAndDraft() = runTest {
        withController(info = obj("mode" to "slop")) { controller, (wire) ->
            controller.editDraft("Keep this")
            controller.setMode("sane")
            runCurrent()
            val switch = wire.take("mode.set")
            controller.submit()
            runCurrent()
            wire.assertNoRequest()
            wire.reply(switch, "request.failed", "error" to "Mode unavailable")
            runCurrent()
            assertEquals("Mode unavailable", controller.state.value.failure)
            assertEquals("Keep this", controller.state.value.draft.text)
            assertEquals("slop", controller.state.value.mode)
            wire.assertNoRequest()
            controller.submit()
            runCurrent()
            assertEquals("slop", wire.take("message.send").str("mode"))
        }
    }

    @Test
    fun temporaryChatOnlyAppliesToTheSelectedConversation() = runTest {
        withController { controller, (wire) ->
            wire.emit("execution.completed", "info" to obj("temporary_chats" to true))
            runCurrent()
            controller.task { controller.freshSession(temporary = true) }
            runCurrent()
            val temporary = wire.take("session.new")
            assertTrue(temporary.flag("ephemeral"))
            wire.reply(temporary, "session.reset", "info" to obj("ephemeral" to true))
            runCurrent()
            assertTrue(controller.state.value.info.flag("ephemeral"))
            controller.task { controller.freshSession() }
            runCurrent()
            val ordinary = wire.take("session.new")
            assertFalse(ordinary.containsKey("ephemeral"))
            wire.reply(ordinary, "session.reset", "info" to obj("ephemeral" to false))
            runCurrent()
            assertFalse(controller.state.value.info.flag("ephemeral"))
            wire.assertNoRequest()
        }
    }

    @Test
    fun newChatDetachesWithoutCancellingTheRunningTurn() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "message.accepted", "session" to session("s1"))
            runCurrent()
            assertTrue(controller.state.value.busy)
            assertTrue(controller.state.value.canStartNew)
            controller.task { controller.freshSession() }
            runCurrent()
            assertFalse(controller.state.value.canStartNew)
            wire.reply(wire.take("session.new"), "session.reset")
            runCurrent()
            assertEquals("", controller.state.value.sessionId)
            assertFalse(controller.state.value.busy)
            assertTrue(controller.state.value.canCompose)
            wire.assertNoRequest()
        }
    }

    @Test
    fun switchingSessionsKeepsPendingSeparateFromDraftUntilRecallIsConfirmed() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            val sent = firstMessage(controller, wire)
            wire.reply(sent, "message.accepted", "session" to session("s1"), "info" to queueInfo)
            val permission = obj("type" to "permission.requested", "sessionId" to "s1", "permissionId" to "p1", "tool" to "write")
            wire.emit(permission)
            runCurrent()
            val image = ImageAsset("queued.png", "image/png", "AAAA", 3)
            controller.editDraft("Queued follow-up")
            controller.addAttachment(image)
            controller.submit()
            runCurrent()
            val queue = wire.take("message.queue")
            assertEquals(listOf(image.payload()), queue.items("images"))
            assertFalse("mode" in queue)
            wire.reply(queue, "message.queued", "sessionId" to "s1")
            runCurrent()
            assertFalse(controller.state.value.needsSwitchConfirmation)
            controller.editDraft("New draft", commands = false)
            controller.task { controller.attach("s2") }
            runCurrent()
            val switch = wire.take("session.attach")
            controller.replyPermission("p1", "yes")
            runCurrent()
            wire.assertNoRequest()
            wire.history(switch, session("s2"), emptyList())
            runCurrent()
            wire.finishBtwList()
            assertTrue(controller.state.value.draft.blank)
            assertNull(controller.state.value.queued)
            assertTrue(controller.state.value.permission.isEmpty())

            controller.editDraft("Only for session two")
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList(), live = obj("executing" to true,
                "turnRequestId" to sent.str("requestId"), "queued" to queue), info = queueInfo)
            runCurrent()
            wire.finishBtwList()
            assertEquals(Draft("New draft", commands = false), controller.state.value.draft)
            assertEquals(Draft("Queued follow-up", listOf(image)), controller.state.value.queued)
            controller.unqueue(queue.str("requestId"))
            runCurrent()
            val recall = wire.take("message.unqueue")
            assertEquals(queue.str("requestId"), recall.str("previousQueueId"))
            assertEquals(sent.str("requestId"), recall.str("afterRequestId"))
            assertEquals("New draft", controller.state.value.draft.text)
            wire.reply(recall, "message.unqueued", "sessionId" to "s1")
            runCurrent()
            val state = controller.state.value
            assertEquals(Draft("Queued follow-up\n\nNew draft", listOf(image), commands = false), state.draft)
            assertNull(state.queued)
            wire.assertNoRequest()
        }
    }

    @Test
    fun queueRevisionsFollowTheDaemonAndRejectOnlyTheLocalAddition() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            wire.emit("message.accepted", "turnRequestId" to "peer", "info" to queueInfo)
            wire.emit("message.queue_changed", "sessionId" to "s1", "queued" to obj("requestId" to "q1",
                "text" to "/literal", "interpretCommands" to false))
            runCurrent()
            controller.editDraft("more")
            controller.submit()
            runCurrent()
            val append = wire.take("message.queue")
            assertEquals("peer", append.str("afterRequestId"))
            assertEquals("q1", append.str("previousQueueId"))
            assertEquals("/literal\n\nmore", append.str("text"))
            assertFalse(append.flag("interpretCommands"))
            controller.editDraft("still typing")
            wire.emit("message.queue_changed", "sessionId" to "s1", "queued" to obj("requestId" to "q2", "text" to "Replacement"))
            wire.reply(append, "request.failed", "error" to "Stale revision")
            runCurrent()
            assertEquals("q2", controller.state.value.queueId)
            assertEquals(Draft("Replacement"), controller.state.value.queued)
            assertEquals(Draft("more\n\nstill typing"), controller.state.value.draft)
            controller.unqueue("q1")
            runCurrent()
            wire.assertNoRequest()
            controller.unqueue("q2")
            runCurrent()
            val recall = wire.take("message.unqueue")
            assertEquals("q2", recall.str("previousQueueId"))
            wire.emit("message.queue_changed", "sessionId" to "s1")
            wire.reply(recall, "request.failed", "error" to "Already recalled")
            runCurrent()
            assertNull(controller.state.value.queued)
            assertEquals(Draft("more\n\nstill typing"), controller.state.value.draft)
            assertTrue(controller.state.value.canQueue)
            wire.assertNoRequest()
        }
    }

    @Test
    fun lateQueueAcceptanceContinuesWithoutSendingTwiceAndRetainsSkillArguments() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            wire.emit("message.accepted", "turnRequestId" to "turn", "info" to obj("message_queue" to true,
                "skills" to listOf(obj("name" to "audit"))))
            runCurrent()
            controller.editDraft("/audit layout")
            controller.submit()
            runCurrent()
            val queue = wire.take("message.queue")
            assertEquals(listOf(obj("name" to "audit", "input" to "layout")), queue.items("skills"))
            wire.emit("execution.completed")
            wire.reply(queue, "message.queued", "sessionId" to "s1", "continued" to queue.str("requestId"))
            runCurrent()
            assertEquals(queue.str("requestId"), controller.state.value.turnRequestId)
            assertTrue(controller.state.value.canQueue)
            assertNull(controller.state.value.queued)
            assertTrue(controller.state.value.draft.blank)
            wire.assertNoRequest()
        }
    }

    @Test
    fun failedDispatchAndDetachedRecoveryRemainDrafts() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            wire.emit("message.accepted", "turnRequestId" to "turn", "info" to queueInfo)
            runCurrent()
            controller.editDraft("Next")
            controller.submit()
            runCurrent()
            wire.reply(wire.take("message.queue"), "message.queued", "sessionId" to "s1")
            controller.editDraft("Draft")
            wire.emit("execution.completed", "queueError" to "Unable to start")
            runCurrent()
            assertEquals("Next\n\nDraft", controller.state.value.draft.text)
            assertEquals("Unable to start", controller.state.value.failure)
            controller.task { controller.attach("s2") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s2"), emptyList(), live = obj("draft" to obj("text" to "/new",
                "interpretCommands" to false, "error" to "Not dispatched")))
            runCurrent()
            wire.finishBtwList()
            assertEquals(Draft("/new", commands = false), controller.state.value.draft)
            assertEquals("Not dispatched", controller.state.value.failure)
            assertNull(controller.state.value.queued)
            wire.assertNoRequest()
        }
    }

    @Test
    fun refusedReattachNeverTransfersDraftToNewOrDifferentConversation() = runTest {
        withController(connectionCount = 2) { controller, (first, second) ->
            connectSession(controller, first)
            controller.editDraft("Only for the original workspace")
            first.drop()
            advanceTimeBy(1_000)
            assertTrue(controller.state.value.restoring)
            second.reply(second.take("session.attach"), "request.failed", "error" to "Session is attached elsewhere.")
            runCurrent()
            val lost = controller.state.value
            assertFalse(lost.restoring)
            assertTrue(lost.connectionError.isNotEmpty())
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
    fun deleteStopsOnlyTheSelectedConversationAfterDetachingIfCurrent() = runTest {
        withController { controller, (wire) ->
            val cleanup = WorktreeCleanup(controller)
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList(), live = obj("executing" to true))
            runCurrent()
            wire.finishBtwList()
            val endpoint = controller.state.value.endpoint
            for (id in listOf("other", "s1")) {
                assertTrue(controller.state.value.busy)
                controller.task { cleanup.deleteSession(endpoint, id) }
                runCurrent()
                if (id == "s1") {
                    val reset = wire.take("session.new")
                    wire.assertNoRequest()
                    wire.reply(reset, "session.reset")
                    runCurrent()
                }
                val delete = wire.take("session.delete")
                assertEquals(id, delete.str("sessionId"))
                assertTrue(delete.flag("stopRunning"))
                if (id == "s1") wire.reply(delete, "session.deleted", "sessionId" to id, "requiresSlop" to true,
                    "createdWorktrees" to listOf(obj("paths" to listOf("/a/one"), "cleanup" to "keep")))
                else wire.reply(delete, "session.deleted", "sessionId" to id)
                runCurrent()
                if (id == "s1") {
                    assertTrue(cleanup.requiresSlop)
                    cleanup.keepAll()
                }
                assertNull(cleanup.current)
                wire.assertNoRequest()
            }
            assertEquals("", controller.state.value.sessionId)
            assertFalse(controller.state.value.busy)
        }
    }

    @Test
    fun cleanupWaitsForExplicitSlopApprovalAndAcknowledgementOncePerBatch() = runTest {
        withController { controller, (wire) ->
            val cleanup = WorktreeCleanup(controller)
            for (id in listOf("first", "second")) {
                controller.task { cleanup.deleteSession(controller.state.value.endpoint, id) }
                runCurrent()
                wire.reply(wire.take("session.delete"), "session.deleted", "sessionId" to id, "requiresSlop" to true,
                    "createdWorktrees" to listOf(obj("paths" to listOf("/repo/$id"), "cleanup" to id)))
                runCurrent()
            }
            assertTrue(cleanup.requiresSlop)
            cleanup.preview()
            wire.assertNoRequest()
            controller.task { cleanup.switchToSlop() }
            runCurrent()
            val switch = wire.take("mode.set")
            assertEquals("slop", switch.str("mode"))
            assertTrue(cleanup.switching)
            cleanup.preview()
            wire.assertNoRequest()
            wire.reply(switch, "mode.updated", "mode" to "slop")
            runCurrent()
            assertFalse(cleanup.requiresSlop)
            for (id in listOf("first", "second")) {
                controller.task { cleanup.preview() }
                runCurrent()
                val preview = wire.take("worktree.preview")
                assertEquals(id, preview.str("cleanup"))
                wire.reply(preview, "worktree.previewed", "confirmation" to id)
                runCurrent()
                cleanup.next()
            }
            assertNull(cleanup.current)
            wire.assertNoRequest()
        }
    }

    @Test
    fun refusedModeChangeLeavesWorktreesAlone() = runTest {
        withController { controller, (wire) ->
            val cleanup = WorktreeCleanup(controller)
            controller.task { cleanup.deleteSession(controller.state.value.endpoint, "other") }
            runCurrent()
            wire.reply(wire.take("session.delete"), "session.deleted", "sessionId" to "other", "requiresSlop" to true,
                "createdWorktrees" to listOf(obj("paths" to listOf("/repo/tree"), "cleanup" to "keep")))
            runCurrent()
            controller.task { cleanup.switchToSlop() }
            runCurrent()
            wire.reply(wire.take("mode.set"), "request.failed", "error" to "Mode unavailable")
            runCurrent()
            assertEquals("Mode unavailable", controller.state.value.failure)
            assertEquals("sane", controller.state.value.mode)
            assertNull(cleanup.current)
            wire.assertNoRequest()
        }
    }

    @Test
    fun deletedConversationsOfferCleanupOneRepositoryAtATimeEvenIfALaterDeleteFails() = runTest {
        withController(info = obj("mode" to "slop")) { controller, (wire) ->
            val cleanup = WorktreeCleanup(controller)
            val first = obj("paths" to listOf("/a/one"), "cleanup" to "keep")
            val second = obj("paths" to listOf("/b/two", "/b/three"), "cleanup" to "remove")
            val third = obj("paths" to listOf("/c/four"), "cleanup" to "locked")
            controller.task {
                for (id in listOf("one", "two", "busy")) cleanup.deleteSession(controller.state.value.endpoint, id)
            }
            runCurrent()
            wire.reply(wire.take("session.delete"), "session.deleted", "sessionId" to "one", "createdWorktrees" to listOf(first, second))
            runCurrent()
            wire.reply(wire.take("session.delete"), "session.deleted", "sessionId" to "two", "createdWorktrees" to listOf(third))
            runCurrent()
            wire.reply(wire.take("session.delete"), "request.failed", "error" to "Still open")
            runCurrent()
            assertEquals("Still open", controller.state.value.failure)
            wire.assertNoRequest()

            fun preview(group: Record) {
                assertEquals(group, cleanup.current)
                controller.task { cleanup.preview() }
                runCurrent()
                val request = wire.take("worktree.preview")
                assertEquals(group.words("paths"), request.words("paths"))
                assertEquals(group.str("cleanup"), request.str("cleanup"))
                wire.reply(request, "worktree.previewed", "confirmation" to "1")
                runCurrent()
                assertEquals("1", cleanup.plan?.str("confirmation"))
                wire.assertNoRequest()
            }
            preview(first)
            cleanup.next() // Cancel keeps this repository's worktrees.
            assertNull(cleanup.plan)
            preview(second)
            controller.task { cleanup.confirm(loss = false, deleteSessions = false) }
            runCurrent()
            val remove = wire.take("worktree.remove")
            assertEquals(second.words("paths"), remove.words("paths"))
            assertEquals("remove", remove.str("cleanup"))
            assertEquals("1", remove.str("confirmation"))
            assertFalse(remove.flag("acceptLoss"))
            assertFalse(remove.flag("deleteSessions"))
            wire.reply(remove, "worktree.previewed", "changed" to true, "confirmation" to "2", "requiresLoss" to true)
            runCurrent()
            assertTrue(assertNotNull(cleanup.plan).flag("changed"))
            assertEquals(second, cleanup.current)
            wire.assertNoRequest()
            controller.task { cleanup.confirm(loss = true, deleteSessions = true) }
            runCurrent()
            val confirmed = wire.take("worktree.remove")
            assertEquals("2", confirmed.str("confirmation"))
            assertEquals("remove", confirmed.str("cleanup"))
            assertTrue(confirmed.flag("acceptLoss"))
            assertTrue(confirmed.flag("deleteSessions"))
            wire.reply(confirmed, "worktree.deleted", "deleted" to 2)
            runCurrent()
            assertEquals(third, cleanup.current)
            controller.task { cleanup.preview() }
            runCurrent()
            wire.reply(wire.take("worktree.preview"), "request.failed", "error" to "Git locked")
            runCurrent()
            assertEquals("Git locked", controller.state.value.failure)
            assertNull(cleanup.current)
            assertNull(cleanup.plan)
            wire.assertNoRequest()
        }
    }

    @Test
    fun progressiveWorktreeMeasurementsKeepTheCleanupTokenOnlyForCleanup() = runTest {
        withController { controller, (wire) ->
            for (token in listOf(null, "cleanup-id")) {
                val sizes = LoadState<Record>()
                controller.task { sizes.measureWorktrees(controller, token) }
                runCurrent()
                val request = wire.take("worktree.sizes")
                assertTrue(request.flag("progressive"))
                if (token == null) assertFalse("cleanup" in request) else assertEquals(token, request.str("cleanup"))
                wire.reply(request, "worktree.sizes", "scan" to "more")
                runCurrent()
                val next = wire.take("worktree.sizes")
                assertEquals(request["cleanup"], next["cleanup"])
                assertEquals("more", next.str("scan"))
                wire.reply(next, "worktree.sizes", "sizes" to obj("/a/one" to 1_000_000))
                runCurrent()
                assertEquals("1 MB", worktreeSize(listOf("/a/one"), assertNotNull(sizes.value)))
                wire.assertNoRequest()
            }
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
    fun forkWaitsForCompleteHistoryAndKeepsDraftInSource() = runTest {
        withController { controller, (wire) ->
            val message = connectSession(controller, wire)
            controller.editDraft("source draft")
            controller.task { controller.forkTurn("m21") }
            runCurrent()
            val fork = wire.take("session.fork")
            assertEquals("s1", fork.str("sessionId"))
            assertEquals("m21", fork.str("anchor"))
            wire.historyStart(fork, session("copy"), 1)
            wire.historyRecord(fork, "copy", 0, message)
            runCurrent()
            assertEquals("s1", controller.state.value.sessionId)
            wire.historyEnd(fork, "copy", 1)
            runCurrent()
            assertEquals("copy", controller.state.value.sessionId)
            assertTrue(controller.state.value.draft.blank)
            wire.finishBtwList()
            connectSession(controller, wire)
            assertEquals("source draft", controller.state.value.draft.text)
        }
    }

    @Test
    fun anchoredUndoAndRedoSeparateDraftFromDisplayHistory() = runTest {
        withController { controller, (wire) ->
            val message = connectSession(controller, wire)
            for (redo in listOf(false, true)) {
                controller.task { controller.navigateTurn(redo, if (redo) null else "m21") }
                runCurrent()
                val request = wire.take(if (redo) "session.redo" else "session.undo")
                assertEquals(if (redo) "" else "m21", request.str("anchor"))
                val count = if (redo) 2 else 1
                wire.reply(request, "session.attach_started", "sessionId" to "s1", "session" to session("s1"),
                    "messageCount" to count, "purpose" to "navigation", "page" to emptyRecord)
                wire.historyRecord(request, "s1", 0, message)
                if (redo) wire.historyRecord(request, "s1", 1, message)
                wire.historyEnd(request, "s1", count, info = obj("can_redo" to !redo))
                runCurrent()
                with(controller.state.value) {
                    assertEquals(if (redo) "" else "Existing message", draft.text)
                    assertEquals(if (redo) listOf(message) else emptyList(), records)
                    assertEquals(!redo, info.flag("can_redo"))
                }
                wire.finishBtwList()
            }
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
    fun slopExplanationUsesOnlyTheSavedTurnWithoutChangingChatOrDraft() = runTest {
        withController { controller, (wire) ->
            val reply = obj("id" to "m1", "role" to "assistant", "content" to listOf(obj("type" to "text", "text" to "Done")),
                "metadata" to obj("model" to "fixture", "explain_changes" to "saved"))
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), listOf(reply))
            runCurrent()
            wire.finishBtwList()
            controller.editDraft("Keep this")
            val state = controller.state.value
            val row = project(state.records).single() as MessageRow
            assertNull(state.changeExplanation(row.copy(mode = "sane")) {})
            assertNull(state.changeExplanation(row.copy(lastPart = false)) {})
            assertNull(state.changeExplanation(row.copy(record = textRecord("m1", "assistant", "No changes"))) {})
            assertNull(state.copy(info = obj("implementation_view" to true)).changeExplanation(row) {})
            assertTrue(state.changeExplanation(row.copy(mode = "slop")) {}!!.enabled)
            // A paginated answer may have no preceding user row and the composer may already be in Sane.
            val action = assertNotNull(state.changeExplanation(row) { controller.explainChanges(it) })
            action.request()
            action.request()
            runCurrent()
            val request = wire.take("changes.explain")
            assertEquals("s1", request.str("sessionId"))
            assertEquals("saved", request.str("turnId"))
            assertTrue(controller.state.value.changeExplanation(row) {}!!.loading)
            assertEquals(Work.IDLE, controller.state.value.work)
            wire.assertNoRequest()
            wire.reply(request, "changes.explained", "sessionId" to "s1", "turnId" to "wrong", "text" to "stale")
            runCurrent()
            assertEquals("", controller.state.value.explainingTurn)
            assertTrue(controller.state.value.changeExplanations.isEmpty())
            assertTrue(controller.state.value.failure.isNotEmpty())
            controller.clearError()
            action.request()
            runCurrent()
            wire.reply(wire.take("changes.explain"), "changes.explained", "sessionId" to "s1", "turnId" to "saved", "text" to "**Why**")
            runCurrent()
            val result = controller.state.value
            assertEquals("**Why**", result.changeExplanation(row) {}!!.text)
            assertEquals(state.records, result.records)
            assertEquals(state.draft, result.draft)
            action.request()
            runCurrent()
            wire.assertNoRequest()
            controller.task { controller.attach("s2") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s2"), emptyList())
            runCurrent()
            wire.finishBtwList()
            assertTrue(controller.state.value.changeExplanations.isEmpty())
        }
    }

    @Test
    fun implementationSettingsPersistOnDeviceAndReviewWaitsForExplicitAcceptance() = runTest {
        val storage = MemoryStorage().apply { savePreferences("""{"saved":[]}""") }
        val defaults = ImplementationDefaults(reviewFirst = true, stepByStep = true)
        withController(storage = storage) { controller, (wire) ->
            assertEquals(ImplementationDefaults(), controller.state.value.endpoints.implementation)
            controller.saveImplementationDefaults(defaults)
            wire.assertNoRequest()
        }
        withController(storage = storage) { controller, (wire) ->
            connectSession(controller, wire)
            assertEquals(defaults, Endpoints.load(storage).implementation)
            controller.openImplementation("older")
            runCurrent()
            val open = wire.take("implementation.open")
            assertEquals("older", open.str("objectiveId"))
            val branch = session("impl", "s1")
            wire.history(open, branch, emptyList(), info = obj("implementation_view" to true))
            runCurrent()
            val plan = wire.take("message.send")
            assertTrue(plan.flag("implementation_request"))
            assertFalse("retractable" in plan)
            assertEquals("sane", plan.str("mode"))
            wire.reply(plan, "message.accepted", "session" to branch)
            wire.emit("execution.completed", "info" to obj("implementation_plan_ready" to true))
            runCurrent()
            wire.assertNoRequest()
            controller.task { controller.acceptPlan() }
            runCurrent()
            val start = wire.take("implementation.start")
            assertEquals("impl", start.str("sessionId"))
            assertEquals("step_by_step", start.str("pace"))
            wire.reply(start, "implementation.updated", "sessionId" to "impl")
            runCurrent()
            wire.assertNoRequest()
        }
    }

    @Test
    fun autoPlanDoesNotTreatPreparingAsAcceptance() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            controller.openImplementation("objective-1")
            runCurrent()
            val open = wire.take("implementation.open")
            assertEquals("objective-1", open.str("objectiveId"))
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
    fun workspaceVideoRejectsLateChunksAfterAWorktreeSwitch() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            val files = controller.workspaceFiles(assertNotNull(controller.state.value.workspaceTarget))
            val open = async { files.video("out/demo.mp4") }
            runCurrent()
            fun reply(offset: Int) {
                val request = wire.take("workspace.file")
                assertEquals("s1", request.str("sessionId"))
                assertEquals("out/demo.mp4", request.str("path"))
                assertEquals(offset, request.int("offset"))
                wire.reply(request, "workspace.file_chunk", "size" to 20, "data" to "YWI=", "device" to 1, "inode" to 3, "mtime" to 8)
            }
            reply(0)
            val video = open.await()
            val read = async { assertFailsWith<IllegalStateException> { video.read(18, 2) } }
            runCurrent()
            wire.emit("worktree.switched", "sessionId" to "s1", "workspace" to "/another")
            reply(18)
            read.await()
            assertFailsWith<IllegalStateException> { video.download() }
            wire.assertNoRequest()
        }
    }

    @Test
    fun desktopIsOnlyAvailableOnTheCurrentLivePageWithExplicitSupport() {
        val info = obj("desktop_view" to true)
        val state = MobileState(Endpoints(), connected = true, session = session("s1"), info = info)
        assertNotNull(state.desktopTarget(null))
        for (hidden in listOf(state.copy(info = emptyRecord), state.copy(info = obj("desktop_view" to "true")),
            state.copy(session = emptyRecord), state.copy(connected = false), state.copy(restoring = true),
            state.copy(page = bounds("older", newer = true)), state.copy(historyBusy = true),
            state.copy(info = Record(info + obj("implementation_archive" to true))),
            state.copy(session = obj("id" to "s1", "frozen" to true)))) assertNull(hidden.desktopTarget(null))
    }

    @Test
    fun desktopPollsSequentiallyAndRejectsLateOrReplacedFrames() = runTest {
        withController { controller, (wire) ->
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), listOf(textRecord("u", "user", "Request")),
                info = obj("desktop_view" to true))
            runCurrent()
            wire.finishBtwList()
            controller.editDraft("Keep this")
            val viewer = DesktopViewer()
            val target = assertNotNull(controller.state.value.desktopTarget(null))
            val watch = controller.task { viewer.watch(controller, target) }
            fun status(): Record = wire.take("desktop.view").also {
                assertEquals("status", it.str("action"))
                assertEquals("s1", it.str("sessionId"))
                assertFalse("desktopId" in it || "anchor" in it || "groupId" in it)
            }
            fun active(request: Record, id: String = "desk") {
                wire.reply(request, "desktop.view", "sessionId" to "s1", "active" to true, "desktopId" to id)
                runCurrent()
            }
            runCurrent()
            active(status())
            assertTrue(viewer.active)
            assertFalse(viewer.expanded)
            advanceTimeBy(1500)
            wire.assertNoRequest()
            runCurrent()
            active(status())
            viewer.toggle()
            runCurrent()
            val frame = wire.take("desktop.view")
            assertEquals("frame", frame.str("action"))
            assertEquals("desk", frame.str("desktopId"))
            advanceTimeBy(2_000)
            viewer.toggle()
            runCurrent()
            wire.assertNoRequest()
            active(frame, "stale")
            active(status())
            assertFalse(viewer.expanded)
            viewer.toggle()
            runCurrent()
            active(wire.take("desktop.view"), "replacement")
            assertFalse(viewer.active)
            assertNull(viewer.frame)
            advanceTimeBy(1501)
            active(status(), "replacement")
            assertTrue(viewer.active)
            assertFalse(viewer.expanded)
            controller.foreground(false)
            advanceTimeBy(1600)
            wire.assertNoRequest()
            assertFalse(viewer.active)
            assertEquals("Keep this", controller.state.value.draft.text)
            assertEquals(1, controller.state.value.records.size)
            watch.cancel()
        }
    }

    @Test
    fun desktopMapsPixelCentersThroughLetterboxingZoomAndPan() {
        val portrait = Size(400f, 700f).desktopBounds(800, 600, 1f, Offset.Zero)
        assertEquals(Rect(0f, 200f, 400f, 500f), portrait)
        assertEquals(Offset(.25f, 200.25f), portrait.desktopPoint(Offset(.5f / 800, .5f / 600)))
        assertEquals(Offset(399.75f, 499.75f), portrait.desktopPoint(Offset(799.5f / 800, 599.5f / 600)))
        val landscape = Size(1000f, 600f).desktopBounds(800, 600, 1f, Offset.Zero)
        assertEquals(Rect(100f, 0f, 900f, 600f), landscape)
        val zoom = Size(1000f, 600f).desktopBounds(800, 600, 2f, Offset(150f, -50f))
        assertEquals(Rect(-150f, -350f, 1450f, 850f), zoom)
        assertEquals(Offset(51f, -49f), zoom.desktopPoint(Offset(100.5f / 800, 150.5f / 600)))
    }

    @Test
    fun desktopClicksStayAtTheirPixelAndExpireAcrossFramesAndFullScreen() = runTest {
        withController { controller, (wire) ->
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), emptyList(), info = obj("desktop_view" to true))
            runCurrent()
            wire.finishBtwList()
            val viewer = DesktopViewer(testScheduler.timeSource) { DesktopImage }
            val target = assertNotNull(controller.state.value.desktopTarget(null))
            val watch = controller.task { viewer.watch(controller, target) }
            fun request(action: String, previous: Record? = null) = wire.take("desktop.view").also {
                assertEquals(action, it.str("action"))
                if (previous == null) assertFalse("afterFrame" in it)
                else assertEquals(previous["requestId"], it["afterFrame"])
            }
            fun reply(request: Record, vararg fields: Pair<String, Any?>) {
                wire.reply(request, "desktop.view", "sessionId" to "s1", "active" to true, "desktopId" to "desk",
                    "width" to 800, "height" to 600, *fields)
                runCurrent()
            }
            fun rings(reduced: Boolean = false) = assertNotNull(viewer.frame).pulses.mapNotNull { it.ring(reduced) }
            runCurrent()
            reply(request("status"))
            viewer.toggle()
            runCurrent()
            val first = request("frame")
            reply(first)
            assertNull(viewer.frame?.pointer)
            assertTrue(rings().isEmpty())
            advanceTimeBy(250); runCurrent()
            val second = request("frame", first)
            val click = obj("x" to 100, "y" to 150)
            val center = Offset(100.5f / 800, 150.5f / 600)
            reply(second, "pointer" to obj("x" to 799, "y" to 599), "clicks" to listOf(click, click,
                obj("x" to -1, "y" to 2), obj("x" to 800, "y" to 0), obj("x" to 1, "y" to 600),
                obj("x" to "100", "y" to 0), obj("x" to 0, "y" to .5), obj("x" to 1), null, false))
            assertEquals(Offset(799.5f / 800, 599.5f / 600), viewer.frame?.pointer)
            assertEquals(DesktopRing(center, 8f, 1f), rings().single())
            val still = rings(reduced = true).single()
            viewer.fullScreen = true
            advanceTimeBy(140)
            assertEquals(still, rings(reduced = true).single())
            assertEquals(2, rings().size)
            advanceTimeBy(60)
            assertTrue(rings(reduced = true).isEmpty())
            assertTrue(rings().first().radius in 8f..24f)
            assertTrue(rings().first().alpha < rings().last().alpha)
            advanceTimeBy(50); runCurrent()
            val third = request("frame", second)
            reply(third, "pointer" to obj("x" to 0, "y" to 0))
            assertEquals(Offset(.5f / 800, .5f / 600), viewer.frame?.pointer)
            assertEquals(listOf(center, center), rings().map { it.center })
            assertEquals(still, rings(reduced = true).single())
            advanceTimeBy(150)
            assertTrue(rings(reduced = true).isEmpty())
            assertEquals(center, rings().single().center)
            advanceTimeBy(140)
            viewer.fullScreen = false
            assertTrue(rings().isEmpty())
            val fourth = request("frame", third)
            reply(fourth, "pointer" to obj("x" to 800, "y" to 10), "clicks" to click)
            assertNull(viewer.frame?.pointer)
            assertTrue(assertNotNull(viewer.frame).pulses.isEmpty())
            advanceTimeBy(250); runCurrent()
            val stale = request("frame", fourth)
            viewer.toggle()
            viewer.toggle()
            reply(stale, "pointer" to click, "clicks" to listOf(click))
            assertNull(viewer.frame)
            val other = obj("x" to 10, "y" to 15)
            reply(request("frame"), "clicks" to List(64) { click } + listOf(other, other))
            assertEquals(2, rings().size)
            advanceTimeBy(125)
            assertEquals(32, rings().count { it.center == center })
            assertEquals(1, rings().count { it.center != center })
            advanceTimeBy(125); runCurrent()
            assertEquals(66, rings().size)
            advanceTimeBy(150)
            assertTrue(rings(reduced = true).isEmpty())
            advanceTimeBy(250)
            assertTrue(rings().isEmpty())
            val pending = wire.take("desktop.view")
            viewer.toggle()
            reply(pending)
            assertNull(viewer.frame)
            runCurrent()
            reply(request("status"))
            watch.cancel()
        }
    }

    @Test
    fun desktopReaderRequiresBothEchoesAndDropsHistoryAfterFollowUp() = runTest {
        withController { controller, (wire) ->
            val summary = obj("turn" to "u", "items" to listOf(obj("id" to "child")))
            val user = Record(textRecord("u", "user", "Request") + obj("subsessions" to summary))
            controller.task { controller.attach("s1") }
            runCurrent()
            wire.history(wire.take("session.attach"), session("s1"), listOf(user), info = obj("desktop_view" to true))
            runCurrent()
            wire.finishBtwList()
            val target = assertNotNull(controller.state.value.desktopTarget("u" to "child"))
            for (desktop in listOf(null, "screen")) {
                val read = async { controller.desktopView(target, desktop) }
                runCurrent()
                val request = wire.take("desktop.view")
                assertEquals("u", request.str("anchor"))
                assertEquals("child", request.str("groupId"))
                assertEquals(if (desktop == null) "status" else "frame", request.str("action"))
                wire.reply(request, "desktop.view", "sessionId" to "s1", "anchor" to "u", "groupId" to "other",
                    "desktopId" to "screen", "active" to true)
                assertNull(read.await())
            }
            val pending = async { controller.desktopView(target, null) }
            runCurrent()
            val request = wire.take("desktop.view")
            wire.emit("harness.message_arrived", "messages" to listOf(textRecord("next", "user", "Follow up")))
            wire.reply(request, "desktop.view", "sessionId" to "s1", "anchor" to "u", "groupId" to "child",
                "desktopId" to "screen", "active" to true)
            assertNull(pending.await())
            assertNull(controller.desktopView(target, null))
            wire.assertNoRequest()
        }
    }

    @Test
    fun savedScreenshotLoadsTheRequestedPngWithoutAnActiveDesktop() = runTest {
        withController { controller, (wire) ->
            connectSession(controller, wire)
            val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a6a0AAAAASUVORK5CYII="
            for (id in listOf("shared", "other")) {
                val lookup = async { runCatching { controller.desktopImage("s1", "shared") } }
                runCurrent()
                val request = wire.take("desktop.image")
                assertEquals("s1", request.str("sessionId"))
                assertEquals("shared", request.str("id"))
                wire.reply(request, "desktop.image", "image" to obj("id" to id, "mime" to "image/png", "data" to pixel,
                    "width" to 1, "height" to 1))
                val result = lookup.await()
                if (id == "shared") assertEquals(ImageAsset("Desktop screenshot.png", "image/png", pixel, 68), result.getOrThrow())
                else assertIs<IllegalArgumentException>(result.exceptionOrNull())
                wire.assertNoRequest()
            }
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

private object DesktopImage : ImageBitmap {
    override val width = 800
    override val height = 600
    override val colorSpace = ColorSpaces.Srgb
    override val hasAlpha = false
    override val config = ImageBitmapConfig.Argb8888
    override fun prepareToDraw() = Unit
    override fun readPixels(buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int, bufferOffset: Int, stride: Int) =
        error("Desktop cues must not inspect image pixels")
}

private val queueInfo = obj("message_queue" to true, "workspace" to "/fixture")
private val flowInfo = obj("agent_flows" to true, "session_watch" to true)
private val flowSnapshot = obj("flows" to emptyList<Record>(),
    "tasks" to listOf(obj("id" to "1", "flowId" to "f", "request" to "Implement", "status" to "running")),
    "runs" to listOf(obj("id" to "run", "sessionId" to "s1", "anchor" to "work", "status" to "running", "flowId" to "f",
        "taskId" to "1", "parents" to listOf("first"))),
    "queues" to listOf(obj("flowId" to "f", "agentId" to "b", "sourceId" to "a", "runIds" to listOf("run"))))

internal suspend fun TestScope.withController(connectionCount: Int = 1, storage: MemoryStorage = MemoryStorage(), info: Record = queueInfo,
                                              test: suspend (MobileController, List<TestWire>) -> Unit) {
    val wires = List(connectionCount) { TestWire().apply { emit("daemon.ready", "protocolVersion" to 7, "info" to info) } }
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

internal class MemoryStorage : MobileStorage {
    override var push: ReplyPush? = null
    private var preferences: String? = null
    private val tokens = mutableMapOf<String, String>()
    override fun preferences() = preferences
    override fun savePreferences(value: String) { preferences = value }
    override fun token(endpoint: String) = tokens[endpoint]
    override fun saveToken(endpoint: String, token: String?) { if (token == null) tokens.remove(endpoint) else tokens[endpoint] = token }
}

internal class TestWire : WireConnection {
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
