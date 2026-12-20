package org.limpidd.sos.mobile

import kotlin.test.*

class FlowRunDiscussionTest {
    private val tests = FlowRun(id = "tests", taskId = "1", sessionId = "s1", status = "failure", output = "Tests failed.")
    private val review = FlowRun(id = "review", taskId = "2", sessionId = "s2", status = "success", output = "Review passed.")
    private val handoff = FlowRun(id = "handoff", taskId = "2", sessionId = "s3", parents = listOf("review", "tests"),
        anchor = "work", status = "failure", output = "Blocked.")
    private val child = FlowRun(id = "next", parents = listOf("handoff"), status = "queued")
    private val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s3"), agentFlows = true,
        flowState = FlowState(tasks = listOf(FlowTask(id = "2", request = "Deliver the fixture.")),
            runs = listOf(tests, tests.copy(id = "unrelated", sessionId = "other"), review, handoff, child)))
    private val work = textRecord("work", "user", "Deliver the fixture.")
    private val reply = textRecord("answer", "assistant", """{"success":false,"output":"Blocked."}""")

    @Test
    fun runNumbersLabelEachAgentWithoutChangingTaskOrTriggerLinks() {
        val snapshot = obj("flows" to emptyList<Record>(), "queues" to emptyList<Record>(),
            "tasks" to listOf(obj("id" to "9", "request" to "Deliver the fixture.")),
            "runs" to listOf(
                obj("id" to "a", "taskId" to "8", "agentId" to "build", "agentName" to "Build", "runNumber" to 1),
                obj("id" to "b", "taskId" to "9", "agentId" to "build", "agentName" to "Compile", "runNumber" to 2),
                obj("id" to "c", "taskId" to "9", "agentId" to "review", "agentName" to "Review", "runNumber" to 1,
                    "sessionId" to "s3", "parents" to listOf("b")))).flowState()
        val discussion = assertNotNull(state.copy(flowState = snapshot).runDiscussion(emptyList()))
        assertEquals("Review #1", discussion.source.label)
        assertEquals("Compile #2", discussion.inputs.single().label)
        assertEquals("Deliver the fixture.", discussion.request)
        val index = FlowActivityIndex(snapshot, Flow())
        assertEquals(listOf("Compile #2", "Build #1"), index.byAgent.getValue("build").map { it.label })
        assertEquals(listOf("c", "b"), index.byTask.getValue("9").map { it.id })
    }

    @Test
    fun olderDaemonsKeepTaskNumbersAsRunLabels() {
        val snapshot = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(), "queues" to emptyList<Record>(),
            "runs" to listOf(obj("agentName" to "Build", "taskId" to "9"))).flowState()
        assertEquals("Build #9", snapshot.runs.single().label)
    }

    @Test
    fun attachedRunUsesConsumedInputsInOrderAndInverseLinks() {
        val discussion = assertNotNull(state.runDiscussion(project(listOf(work, reply))))
        assertTrue(discussion.attached)
        assertFalse(state.canCompose)
        assertEquals("Deliver the fixture.", discussion.request)
        assertEquals(listOf(review, tests), discussion.inputs)
        assertEquals(listOf(child), discussion.outputs)
        assertEquals("answer:0", discussion.resultKey)
        // The last page of a run can arrive without its anchor.
        assertEquals("answer:0", state.runDiscussion(project(listOf(reply)))?.resultKey)
    }

    @Test
    fun resumedVerdictFollowsTheLatestUserMessageOnlyInTheRun() {
        val followUp = textRecord("followup", "user", "Try again.")
        val result = textRecord("retry", "assistant", """{"success":true,"output":"Done."}""")
        val resumed = state.copy(flowState = state.flowState.copy(runs = listOf(review, tests,
            handoff.copy(status = "success", output = "Done."))))
        val rows = project(listOf(work, reply, followUp, result))
        val discussion = assertNotNull(resumed.runDiscussion(rows))
        assertEquals("work", discussion.source.anchor)
        assertEquals(listOf(review, tests), discussion.inputs)
        assertEquals("retry:0", discussion.resultKey)
        assertEquals("retry:0", resumed.runDiscussion(project(listOf(followUp, result)))?.resultKey)
        assertNull(state.runDiscussion(project(listOf(work, reply, followUp)))?.resultKey)
        assertNull(resumed.copy(session = obj("id" to "fork")).runDiscussion(rows)?.resultKey)
    }

    @Test
    fun forksRetainEvidenceButNeverControlsOrRepliesAfterTheFork() {
        val fork = state.copy(session = obj("id" to "fork"))
        assertNull(fork.flowRun)
        assertTrue(fork.canCompose)
        val followUp = textRecord("followup", "user", "Continue in chat.")
        val complete = assertNotNull(fork.runDiscussion(project(listOf(work, reply, followUp))))
        assertFalse(complete.attached)
        assertEquals(listOf(review, tests), complete.inputs)
        assertTrue(complete.outputs.isEmpty())
        assertEquals("answer:0", complete.resultKey)
        val early = assertNotNull(fork.runDiscussion(project(listOf(work, followUp, reply))))
        assertNull(early.resultKey)
        assertNull(fork.runDiscussion(project(listOf(followUp, reply))))
        assertNull(state.copy(session = emptyRecord).runDiscussion(emptyList()))
    }

    @Test
    fun onlyTheRecordedBooleanAndOutputCanBecomeAVerdict() {
        for (text in listOf("Malformed", """{"success":"false","output":"Blocked."}""",
            """{"success":true,"output":"Blocked."}""", """{"success":false,"output":"Other"}""")) {
            val rows = project(listOf(work, textRecord("answer", "assistant", text)))
            assertNull(assertNotNull(state.runDiscussion(rows)).resultKey)
        }
        val failed = state.copy(flowState = FlowState(runs = listOf(handoff.copy(status = "error"))))
        assertNull(assertNotNull(failed.runDiscussion(project(listOf(work, reply)))).resultKey)
    }
}
