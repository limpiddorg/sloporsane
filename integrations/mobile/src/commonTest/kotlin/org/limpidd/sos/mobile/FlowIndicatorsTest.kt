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
    fun historyStacksConsecutiveSiblingsByTheTriggeringResult() {
        val parallel = success.copy(id = "parallel", agentId = "b")
        val review = running.copy(agentId = "review", parents = listOf("parallel"))
        val join = queued.copy(agentId = "tests", parents = listOf("ok", "parallel"))
        val retry = failure.copy(agentId = "review", parents = review.parents)
        val manual = join.copy(id = "manual", manual = true)
        val revised = review.copy(id = "v2", flowVersion = 2L)
        val orphan = parallel.copy(id = "orphan", previousContext = listOf("deleted"))
        val jobs = listOf(success, parallel, review, join, retry, manual, revised, orphan, running)
        assertEquals(listOf(listOf(success, parallel), listOf(review, join), listOf(retry), listOf(manual),
            listOf(revised), listOf(orphan), listOf(running)), taskTriggerGroups(jobs))
        assertEquals(emptyList(), taskTriggerGroups(emptyList()))
    }

    @Test
    fun inboxGroupsOnlyUnreadResultsByFlowNewestFirstWithinEachGroup() {
        val review = FlowAgent(id = "review")
        val delivery = flow.copy(stages = listOf(listOf(agent, review)))
        val error = failure.copy(id = "error", agentId = review.id, status = "error")
        val other = flow.copy(id = "other", name = "Other")
        val elsewhere = failure.copy(id = "elsewhere", flowId = other.id)
        val quiet = flow.copy(id = "quiet")
        val jobs = listOf(success, queued, running, failure.copy(unread = false), error, elsewhere,
            queued.copy(id = "queued", flowId = quiet.id), failure.copy(id = "unknown", flowId = "missing"))
        val state = FlowState(flows = listOf(delivery, quiet, other), runs = jobs)
        assertEquals(listOf(delivery to listOf(error, success), other to listOf(elsewhere)), state.inbox)
        fun FlowState.clear(flow: Flow) = copy(runs = runs.map { if (it.flowId == flow.id) it.copy(unread = false) else it })
        val cleared = state.clear(delivery)
        assertEquals(listOf(other to listOf(elsewhere)), cleared.inbox)
        assertEquals(emptyList(), cleared.clear(other).inbox)
    }

    @Test
    fun readingResultsDoesNotChangeActivity() {
        val jobs = listOf(running, queued, success, failure, success.copy(id = "old", unread = false))
        fun afterReading(vararg ids: String) = flowIndicators(jobs.map { if (it.id in ids) it.copy(unread = false) else it }, listOf(flow))
        assertEquals(FlowIndicators(1, false), afterReading())
        assertEquals(FlowIndicators(1, false), afterReading(success.id))
        assertEquals(FlowIndicators(1, false), afterReading(success.id, failure.id))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(success, failure)))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(failure.copy(status = "error"))))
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
        val state = FlowState(flows = listOf(delivery), runs = jobs)
        val index = FlowActivityIndex(state, delivery)
        assertEquals(listOf(chat, waiting), index.byAgent[validation.id])
        assertEquals(listOf(delivery to listOf(failure, chat, waiting)), state.inbox)
        assertEquals(listOf(failure), state.clearableNotifications)
        val pendingOnly = state.copy(runs = listOf(read))
        assertEquals(listOf(delivery to listOf(read)), pendingOnly.inbox)
        assertEquals(emptyList(), pendingOnly.clearableNotifications)
        assertEquals(FlowIndicators(0, true), flowIndicators(index.byAgent.getValue(validation.id)))
        assertEquals(FlowIndicators(0, true), flowIndicators(listOf(waiting.copy(awaitingDecision = false)), listOf(delivery)))
        assertEquals(FlowIndicators(1, true), flowIndicators(jobs, listOf(delivery)))
        assertEquals(FlowIndicators(0, true), flowIndicators(listOf(read), listOf(delivery)))
        assertEquals(FlowIndicators(0, true), flowIndicators(listOf(decided, chat), listOf(delivery)))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(decided, failure), listOf(delivery)))
        assertEquals(FlowIndicators(0, false), flowIndicators(jobs, listOf(flow.copy(id = "other"))))
    }

    @Test
    fun onlyMatchingNotifiedAgentsPropagateActivity() {
        val quiet = flow.copy(id = "other", stages = listOf(listOf(agent.copy(notify = false))))
        val quietJobs = listOf(running.copy(flowId = quiet.id), failure.copy(flowId = quiet.id))
        assertEquals(FlowIndicators(1, false), flowIndicators(quietJobs))
        assertEquals(FlowIndicators(0, false), flowIndicators(quietJobs, listOf(flow)))
        assertEquals(FlowIndicators(0, false), flowIndicators(quietJobs, listOf(flow, quiet)))
        assertEquals(FlowIndicators(1, false), flowIndicators(quietJobs + running, listOf(flow, quiet)))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(running.copy(agentId = "other")), listOf(flow)))
        val input = flow.copy(stages = listOf(listOf(agent.copy(input = true))))
        assertEquals(FlowIndicators(0, false), flowIndicators(listOf(running), listOf(input)))
    }
}
