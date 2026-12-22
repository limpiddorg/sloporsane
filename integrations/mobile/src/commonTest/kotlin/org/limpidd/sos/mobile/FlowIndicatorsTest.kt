package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals

class FlowIndicatorsTest {
    private val agent = FlowAgent(id = "a", notify = true)
    private val flow = Flow(id = "f", stages = listOf(listOf(agent)))
    private val running = FlowRun(id = "active", flowId = flow.id, agentId = agent.id, status = "running")
    private val queued = running.copy(id = "next", status = "queued", unread = true)
    private val success = running.copy(id = "ok", status = "success", unread = true)
    private val failure = running.copy(id = "failed", status = "failure", unread = true)

    @Test
    fun inboxShowsOnlyUnreadResultsAcrossAgentsNewestFirst() {
        val review = FlowAgent(id = "review")
        val delivery = flow.copy(stages = listOf(listOf(agent, review)))
        val error = failure.copy(id = "error", agentId = review.id, status = "error")
        val jobs = listOf(success, queued, running, failure.copy(unread = false), error, failure.copy(id = "elsewhere", flowId = "other"))
        assertEquals(listOf(error, success), FlowActivityIndex(FlowState(runs = jobs), delivery).unread)
    }

    @Test
    fun activityAndUnreadClearIndependently() {
        val jobs = listOf(running, queued, success, failure, success.copy(id = "old", unread = false))
        fun afterReading(vararg ids: String) = flowIndicators(jobs.map { if (it.id in ids) it.copy(unread = false) else it }, listOf(flow))
        assertEquals(FlowIndicators(1, true), afterReading())
        assertEquals(FlowIndicators(1, true), afterReading(success.id))
        assertEquals(FlowIndicators(1, false), afterReading(success.id, failure.id))
        assertEquals(FlowIndicators(0, true), flowIndicators(listOf(success, failure)))
        assertEquals(FlowIndicators(0, true), flowIndicators(listOf(failure.copy(status = "error"))))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(queued, failure.copy(unread = false))))
        assertEquals(FlowIndicators(0, false), flowIndicators(emptyList()))
    }

    @Test
    fun validationKeepsItsHandThroughReadingChatAndOtherDecisions() {
        val validation = FlowAgent(id = "validation", humanValidation = true)
        val delivery = flow.copy(stages = listOf(listOf(agent, validation)))
        val waiting = running.copy(id = "first", agentId = validation.id, humanValidation = true,
            status = "waiting", awaitingDecision = true, unread = true)
        val read = waiting.copy(unread = false)
        val chat = read.copy(id = "second", status = "running")
        val decided = read.copy(status = "success", awaitingDecision = false)
        val jobs = listOf(waiting, chat, running, failure)
        val index = FlowActivityIndex(FlowState(runs = jobs), delivery)
        assertEquals(listOf(chat, waiting), index.byAgent[validation.id])
        assertEquals(listOf(failure, waiting), index.unread)
        assertEquals(FlowIndicators(0, true, true), flowIndicators(index.byAgent.getValue(validation.id)))
        assertEquals(FlowIndicators(0, true, true), flowIndicators(listOf(waiting.copy(awaitingDecision = false)), listOf(delivery)))
        assertEquals(FlowIndicators(1, true, true), flowIndicators(jobs, listOf(delivery)))
        assertEquals(FlowIndicators(0, false, true), flowIndicators(listOf(read), listOf(delivery)))
        assertEquals(FlowIndicators(0, false, true), flowIndicators(listOf(decided, chat), listOf(delivery)))
        assertEquals(FlowIndicators(0, true, false), flowIndicators(listOf(decided, failure), listOf(delivery)))
        assertEquals(FlowIndicators(0, false, false), flowIndicators(jobs, listOf(flow.copy(id = "other"))))
    }

    @Test
    fun onlyMatchingNotifiedAgentsPropagateActivity() {
        val quiet = flow.copy(id = "other", stages = listOf(listOf(agent.copy(notify = false))))
        val quietJobs = listOf(running.copy(flowId = quiet.id), failure.copy(flowId = quiet.id))
        assertEquals(FlowIndicators(1, true), flowIndicators(quietJobs))
        assertEquals(FlowIndicators(0, false), flowIndicators(quietJobs, listOf(flow)))
        assertEquals(FlowIndicators(0, true), flowIndicators(quietJobs, listOf(flow, quiet)))
        assertEquals(FlowIndicators(1, true), flowIndicators(quietJobs + running, listOf(flow, quiet)))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(running.copy(agentId = "other")), listOf(flow)))
        val input = flow.copy(stages = listOf(listOf(agent.copy(input = true))))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(running), listOf(input)))
    }
}
