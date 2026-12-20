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
    private val failure = mapOf("answer:0" to FlowResult("failure", "Blocked."))

    private fun tagged(id: String, success: Any, text: String) = Record(textRecord(id, "assistant", text) +
        obj("metadata" to obj("flow_success" to success)))

    @Test
    fun taggedResultsKeepTheirOwnMarkdownAndStatusAcrossResume() {
        val running = state.copy(flowState = FlowState(runs = listOf(handoff.copy(status = "running", output = ""))))
        val blocked = tagged("answer", false, "Blocked.")
        val followUp = textRecord("followup", "user", "Try again.")
        val retry = tagged("retry", true, "**Done.**")
        val projection = TimelineProjection()
        val messages = listOf(work, blocked, followUp)
        assertEquals(failure, running.runDiscussion(projection.update(messages))?.results)
        val expected = failure + ("retry:0" to FlowResult("success", "**Done.**"))
        assertEquals(expected, running.runDiscussion(projection.update(messages + retry))?.results)
        assertEquals(expected, state.runDiscussion(project(messages + retry))?.results)
        assertEquals(failure, running.runDiscussion(project(listOf(blocked)))?.results)
        val fork = state.copy(session = obj("id" to "fork"))
        assertEquals(failure, fork.runDiscussion(project(messages + retry))?.results)
        assertNull(fork.runDiscussion(project(listOf(followUp, retry))))
    }

    @Test
    fun attachedRunUsesConsumedInputsInOrderAndInverseLinks() {
        val discussion = assertNotNull(state.runDiscussion(project(listOf(work, reply))))
        assertTrue(discussion.attached)
        assertFalse(state.canCompose)
        assertEquals("Deliver the fixture.", discussion.request)
        assertEquals(listOf(review, tests), discussion.inputs)
        assertEquals(listOf(child), discussion.outputs)
        assertEquals(failure, discussion.results)
        // The last page of a run can arrive without its anchor.
        assertEquals(failure, state.runDiscussion(project(listOf(reply)))?.results)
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
        val success = mapOf("retry:0" to FlowResult("success", "Done."))
        assertEquals(success, discussion.results)
        assertEquals(success, resumed.runDiscussion(project(listOf(followUp, result)))?.results)
        assertTrue(assertNotNull(state.runDiscussion(project(listOf(work, reply, followUp)))).results.isEmpty())
        assertTrue(assertNotNull(resumed.copy(session = obj("id" to "fork")).runDiscussion(rows)).results.isEmpty())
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
        assertEquals(failure, complete.results)
        val early = assertNotNull(fork.runDiscussion(project(listOf(work, followUp, reply))))
        assertTrue(early.results.isEmpty())
        assertNull(fork.runDiscussion(project(listOf(followUp, reply))))
        assertNull(state.copy(session = emptyRecord).runDiscussion(emptyList()))
    }

    @Test
    fun onlyTheRecordedBooleanAndOutputCanBecomeAVerdict() {
        for (text in listOf("Malformed", """{"success":"false","output":"Blocked."}""",
            """{"success":true,"output":"Blocked."}""", """{"success":false,"output":"Other"}""")) {
            val rows = project(listOf(work, textRecord("answer", "assistant", text)))
            assertTrue(assertNotNull(state.runDiscussion(rows)).results.isEmpty())
        }
        val malformed = tagged("answer", "false", reply.text())
        assertTrue(assertNotNull(state.runDiscussion(project(listOf(work, malformed)))).results.isEmpty())
        val failed = state.copy(flowState = FlowState(runs = listOf(handoff.copy(status = "error"))))
        assertTrue(assertNotNull(failed.runDiscussion(project(listOf(work, reply)))).results.isEmpty())
    }
}
