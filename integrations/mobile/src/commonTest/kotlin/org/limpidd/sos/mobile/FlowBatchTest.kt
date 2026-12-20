package org.limpidd.sos.mobile

import kotlin.test.*

class FlowBatchTest {
    private val flow = Flow(id = "f", stages = listOf(listOf(FlowAgent(id = "review"), FlowAgent(id = "audit"))))
    private val batch = FlowBatch("f", "review", "Review", 1, "codex", "", listOf("r2", "r1"), TriggerGroup(), "Need Build.", true)
    private val queue = FlowQueue("f", "review", "build", batch.runIds)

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
