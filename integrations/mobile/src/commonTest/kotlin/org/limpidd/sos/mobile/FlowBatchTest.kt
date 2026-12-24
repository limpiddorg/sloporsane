package org.limpidd.sos.mobile

import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class FlowBatchTest {
    private val flow = Flow(id = "f", stages = listOf(listOf(FlowAgent(id = "review"), FlowAgent(id = "audit"))))
    private val batch = FlowBatch("f", "review", "Review", 1, "codex", "", listOf("r2", "r1"), TriggerGroup(), "Need Build.", true)
    private val queue = FlowQueue("f", "review", "build", batch.runIds)

    @Test
    fun timerUsesDaemonIntervalAtReceiptNotTheTimeJobsOpensOrTheDeviceClock() {
        val clock = TestTimeSource()
        val server = 1_800_000_000_000L
        val timer = obj("timerId" to "delay", "durationSeconds" to 300, "serverNowMs" to server,
            "deadlineMs" to server + 300_000, "satisfied" to false)
        val trigger = obj("op" to "and", "children" to listOf(TriggerCondition("Build", "success").payload(), timer))
        val pending = obj("version" to 1, "trigger" to trigger, "runIds" to listOf("run"), "canTrigger" to true)
        val state = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(), "runs" to emptyList<Record>(),
            "queues" to emptyList<Record>(), "batches" to listOf(pending)).flowState(clock.markNow())
        val batch = state.batches.single()
        val parsed = batch.trigger.children.last() as TriggerTimer
        assertEquals("5 min", parsed.label)
        assertEquals("05:00", countdownLabel(parsed.remainingMs()))
        clock += 2_500.milliseconds
        assertEquals("04:58", countdownLabel(parsed.remainingMs()))
        assertEquals("00:00", countdownLabel(parsed.copy(satisfied = true).remainingMs()))
        clock += 300_000.milliseconds
        assertEquals("00:00", countdownLabel(parsed.remainingMs()))
        assertFalse(parsed.satisfied)
        assertTrue(batch.canTrigger)
        assertEquals(listOf("run"), batch.runIds)
        assertEquals(TriggerTimer("delay", 300).payload(), parsed.payload())
    }

    @Test
    fun keepsBatchesSeparateAndCountsResultsOncePerReceiver() {
        val next = batch.copy(version = 2, provider = "openai", taskId = "3", runIds = listOf("r3"))
        val state = FlowState(
            batches = listOf(batch, next, batch.copy(flowId = "other")),
            queues = listOf(queue.copy(runIds = listOf("old", "r2", "r1", "r3", "older")),
                queue.copy(agentId = "audit"), queue.copy(flowId = "other")),
        )
        val index = FlowActivityIndex(state, flow)
        assertEquals(listOf(batch, next), index.batches.getValue("review"))
        assertEquals(listOf("old", "older"), index.queues.getValue("review").single().runIds)
        assertEquals(listOf("r2", "r1"), index.queues.getValue("audit").single().runIds)
        assertEquals(mapOf("review" to 5, "audit" to 2), index.pendingCounts)
    }

    @Test
    fun pendingSwitchResultsKeepTheirOwnOutputAndOpenTheSameJob() {
        val first = SwitchEvaluation("r1", "success", "First", listOf(SwitchResult("ui", "UI", true, "New form")))
        val job = FlowRun("r1", "f", switchNode = true, status = "success", output = "Second",
            switchActivation = "r2", switchHistory = listOf(first))
        val index = FlowActivityIndex(FlowState(runs = listOf(job), batches = listOf(batch)), flow)
        assertEquals(job, index.byId.getValue("r1"))
        val pending = batch.runIds.map { index.pendingById.getValue(it) }
        assertEquals(listOf("Second", "First"), pending.map { it.output })
        assertEquals(first.results, pending.last().results)
        assertTrue(pending.all { it.id == job.id })
    }

    @Test
    fun removesMirroredQueuesAndClearsPendingCountsOnRefresh() {
        val state = FlowState(batches = listOf(batch), queues = listOf(queue))
        val index = FlowActivityIndex(state, flow)
        assertTrue(index.queues.isEmpty())
        assertEquals(2, index.pendingCounts["review"])
        val refreshed = FlowActivityIndex(FlowState(), flow)
        assertTrue(refreshed.batches.isEmpty())
        assertTrue(refreshed.pendingCounts.isEmpty())
    }

    @Test
    fun keepsFrozenBatchesAccessibleWhenTheirReceiverIsNoLongerAnAgent() {
        val retired = batch.copy(agentId = "removed")
        val state = FlowState(batches = listOf(batch, retired, batch.copy(flowId = "other")))
        assertEquals(listOf(retired), FlowActivityIndex(state, flow).previousBatches)
        val changed = flow.copy(stages = listOf(listOf(FlowAgent(id = "review", input = true))))
        assertEquals(listOf(batch, retired), FlowActivityIndex(state, changed).previousBatches)
    }

    @Test
    fun keepsLegacyQueuesWhenTriggerCapabilityIsAbsent() {
        val state = FlowState(batches = listOf(batch), queues = listOf(queue))
        val index = FlowActivityIndex(state, flow, flowTriggers = false)
        assertTrue(index.batches.isEmpty())
        assertEquals(mapOf("review" to 2), index.pendingCounts)
        assertEquals(listOf(queue), index.queues.getValue("review"))
    }
}
