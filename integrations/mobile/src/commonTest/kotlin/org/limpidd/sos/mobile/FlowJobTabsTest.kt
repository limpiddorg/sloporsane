package org.limpidd.sos.mobile

import kotlin.test.*

class FlowJobTabsTest {
    private val input = FlowAgent(id = "input", input = true)
    private val agent = FlowAgent(id = "build")
    private val validation = FlowAgent(id = "review", humanValidation = true)
    private val ui = SwitchCondition("ui", "Frontend")
    private val api = SwitchCondition("all", "Backend")
    private val router = FlowAgent(id = "switch", switchNode = true, conditions = listOf(ui, api))
    private val flow = Flow(id = "f", stages = listOf(listOf(input, agent, validation, router)), version = 2)
    private val running = FlowRun(id = "a", flowId = flow.id, taskId = "1", agentId = agent.id, status = "running")

    private fun tabs(node: FlowAgent, vararg jobs: FlowRun) = FlowActivityIndex(FlowState(runs = jobs.toList()), flow).jobTabs(node)

    @Test
    fun agentTabsFollowBothVerdictsAndKeepAnEmptyActiveTab() {
        val first = tabs(agent, running)
        assertEquals(listOf("Running", "Success", "Failure", "All"), first.map { it.label })
        val selection = FlowJobSelection().forTab(first.first())
        assertEquals(listOf(running), selection.active(first)?.runs)
        for (verdict in listOf("success", "failure")) {
            val result = running.copy(status = verdict)
            val next = tabs(agent, result)
            assertEquals(emptyList(), selection.active(next)?.runs)
            assertEquals(listOf(result), next.single { it.key.filter == verdict }.runs)
            assertEquals(listOf(result), next.last().runs)
        }
    }

    @Test
    fun pausedChecksOpenOnlyTheirOriginalDiveAndNeverRequestAJobDecision() {
        val check = FlowAgent(id = "check", crewmateCheck = true)
        val job = obj("flowId" to flow.id, "agentId" to check.id, "status" to "waiting", "crewmateCheck" to true,
            "diveId" to "original", "checkState" to "validation")
        val state = obj("flows" to listOf(flow.payload()), "tasks" to emptyList<Record>(),
            "runs" to listOf(job), "queues" to emptyList<Record>()).flowState()
        val run = state.runs.single()
        assertTrue(run.sessionId.isEmpty())
        assertEquals("original", run.conversationId)
        assertTrue(run.canOpenOrRead)
        assertFalse(run.copy(diveId = "").canOpenOrRead)
        assertFalse(run.waitingForDecision)
        assertEquals("Task paused", run.statusLabel)
        assertEquals("Waiting for your approval", run.checkDetail)
        assertEquals(Sand, run.verdictColor)
        assertTrue(state.inbox.isEmpty())
        assertFalse(flowIndicators(state.runs).awaitingDecision)
        assertNull(MobileState(Endpoints(), session = obj("id" to "original"), flowState = state).flowRun)
        val continued = run.copy(id = "old", status = "success", checkState = "continued")
        val stopped = run.copy(id = "halt", status = "cancelled", checkState = "stopped")
        val tabs = tabs(check, run, continued, stopped)
        assertEquals(listOf("Running", "Success", "Failure", "All"), tabs.map { it.label })
        assertEquals(listOf(run, stopped, continued), FlowJobSelection().active(tabs)?.runs)
        assertEquals("Continued", continued.statusLabel)
        assertEquals("Stopped", stopped.statusLabel)
    }

    @Test
    fun validationStaysPendingThroughoutChatThenMovesToTheDecision() {
        val waiting = running.copy(agentId = validation.id, humanValidation = true, awaitingDecision = true, status = "waiting")
        val chat = waiting.copy(status = "running")
        val first = tabs(validation, waiting)
        assertEquals(listOf("Awaiting decision", "Approved", "Rejected", "All"), first.map { it.label })
        val selected = FlowJobSelection(first.first().key)
        assertEquals(listOf(waiting), selected.active(first)?.runs)
        assertEquals(listOf(chat), selected.active(tabs(validation, chat))?.runs)
        for ((status, label) in listOf("success" to "Approved", "failure" to "Rejected")) {
            val decided = waiting.copy(status = status, awaitingDecision = false)
            val tabs = tabs(validation, decided)
            assertEquals(emptyList(), selected.active(tabs)?.runs)
            assertEquals(listOf(label, "All"), tabs.filter { decided in it.runs }.map { it.label })
        }
    }

    @Test
    fun switchUsesCurrentConditionIdsForAllMatchesAndKeepsUnmatchedJobsInAll() {
        val active = running.copy(switchNode = true, agentId = router.id)
        fun result(id: String, frontend: Boolean, backend: Boolean) = active.copy(id = id, status = "success", flowVersion = 1,
            results = listOf(SwitchResult(api.id, "Frontend", backend, ""), SwitchResult(ui.id, "Old name", frontend, "")))
        val single = result("single", false, true)
        val both = result("both", true, true)
        val none = result("none", false, false)
        val first = tabs(router, active, single, both, none)
        assertEquals(listOf("Running", "Frontend", "Backend", "All"), first.map { it.label })
        assertEquals(listOf(listOf(active), listOf(both), listOf(both, single), listOf(active, none, both, single)), first.map { it.runs })
        val selected = FlowJobSelection(first[2].key)
        val renamed = router.copy(conditions = listOf(api.copy(name = "Server"), ui))
        val refreshed = tabs(renamed, single)
        assertEquals("Server", selected.active(refreshed)?.label)
        assertEquals(listOf(single), selected.active(refreshed)?.runs)
        val removed = tabs(router.copy(conditions = listOf(ui)), single)
        assertEquals(removed.first(), selected.active(removed))
        assertEquals(listOf("Running", "Frontend", "All"), removed.map { it.label })
        assertEquals(listOf(0, 0, 1), removed.map { it.runs.size })
    }

    @Test
    fun inputKeepsTasksAndEveryJobWhileAllIsScopedToTheNodeAcrossVersions() {
        val history = listOf("queued", "error", "cancelled").map { running.copy(id = it, status = it, flowVersion = 1) }
        val otherNode = running.copy(id = "other", agentId = router.id)
        val task = FlowTask(id = "1", flowId = flow.id)
        val index = FlowActivityIndex(FlowState(tasks = listOf(task), runs = history + otherNode + running.copy(flowId = "other")), flow)
        assertTrue(index.jobTabs(input).isEmpty())
        assertEquals(listOf(task), index.tasks)
        assertEquals(history + otherNode, index.byTask[task.id])
        assertEquals(listOf(0, 0, 0, 3), index.jobTabs(agent).map { it.runs.size })
        assertEquals(history.reversed(), index.jobTabs(agent).last().runs)
        assertEquals(listOf(0, 0, 0, 0), tabs(agent).map { it.runs.size })
    }

    @Test
    fun selectionAndDeletionNeverCrossTabNodeOrFlowBoundaries() {
        val done = running.copy(status = "success", canDelete = true)
        val locked = done.copy(id = "locked", canDelete = false)
        val hidden = done.copy(id = "hidden", status = "failure")
        val first = tabs(agent, done, locked, hidden)
        val success = first[1]
        val selection = FlowJobSelection(success.key, setOf(done.id, locked.id, hidden.id), confirming = true).forTab(success)
        assertEquals(setOf(done.id), selection.ids)
        assertTrue(selection.confirming)
        val resumed = selection.forTab(tabs(agent, running)[1])
        assertEquals(emptySet(), resumed.ids)
        assertFalse(resumed.confirming)
        assertEquals(FlowJobSelection(first.last().key), selection.forTab(first.last()))
        val other = FlowActivityIndex(FlowState(), flow.copy(id = "other")).jobTabs(agent)
        for (next in listOf(other, tabs(agent.copy(id = "second")))) {
            assertEquals(next.first(), selection.active(next))
            assertEquals(FlowJobSelection(next.first().key), selection.forTab(selection.active(next)))
        }
        assertEquals(FlowJobSelection(), selection.forTab(null))
    }
}
