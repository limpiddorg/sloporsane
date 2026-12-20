package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowEditorTest {
    private fun agent(name: String) = FlowAgent(id = name, name = name, instructions = "Report the $name verdict.")

    @Test
    fun unknownModesNeverDefaultToSlopWhenLoadingAFlow() {
        val flow = Flow(name = "Delivery", stages = listOf(listOf(agent("Review").copy(mode = "unknown"))))
        val snapshot = obj("flows" to listOf(flow.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
        val error = assertFailsWith<IllegalArgumentException> { snapshot.flowState() }
        assertEquals("Invalid flow agent mode.", error.message)
    }

    @Test
    fun createsSequentialAndParallelAgentsAndValidatesUnselectedFields() {
        val draft = FlowDraft(Flow())
        draft.remove()
        assertFalse(draft.canRemove)
        assertNull(draft.prepareSave())
        assertEquals("Flow name", draft.focus?.field)
        draft.rename("  Browser delivery  ")
        draft.update(draft.agent.copy(name = " Implement ", instructions = "Implement the task."))
        draft.insert(1)
        draft.update(draft.agent.copy(name = "Tests"))
        draft.insert()
        draft.update(draft.agent.copy(name = "Review", instructions = "Review the changes.", mode = "sane"))
        draft.insert(2)
        draft.update(draft.agent.copy(name = "Handoff", instructions = "Report the result."))
        assertNull(draft.prepareSave())
        assertEquals("Tests", draft.agent.name)
        assertEquals("Instructions", draft.focus?.field)
        draft.update(draft.agent.copy(instructions = "Run tests."))
        val flow = assertNotNull(draft.prepareSave())
        assertEquals("Browser delivery", flow.name)
        assertEquals(listOf("Implement", "Tests", "Review", "Handoff"), flow.stages.flatten().map { it.name })
        assertEquals(listOf("slop", "slop", "sane", "slop"), flow.stages.flatten().map { it.mode })
        assertEquals(4, flow.stages.flatten().map { it.id }.distinct().size)
        assertEquals(flow.stages[1].map { FlowRule(it.id) }, flow.stages[2].single().rules)
    }

    @Test
    fun renamingAnAgentKeepsItsIdAndReusingItsNameCreatesADistinctNode() {
        val draft = FlowDraft(Flow(id = "delivery", name = "Delivery", stages = listOf(listOf(agent("Build")))))
        draft.update(draft.agent.copy(name = "Compile"))
        draft.insert()
        draft.update(draft.agent.copy(name = "Build", instructions = "Build the app."))
        val (renamed, added) = assertNotNull(draft.prepareSave()).stages.single()
        assertEquals("Build", renamed.id)
        assertTrue(added.id.isNotBlank() && added.id != renamed.id)
    }

    @Test
    fun keepsRulesWithTheirSourceAndDropsObsoleteEdgesWithoutChangingOriginal() {
        val review = FlowRule("Review", "contains", match = "approved", required = true)
        val join = agent("Join").copy(policy = "minimum", minimum = 2, rules = listOf(review, FlowRule("Tests")))
        val initial = Flow(id = "delivery", name = "Delivery", paused = true,
            stages = listOf(listOf(agent("Build"), agent("Tests"), agent("Review")), listOf(join)))
        val draft = FlowDraft(initial)
        draft.remove()
        val saved = assertNotNull(draft.prepareSave())
        assertTrue(saved.paused)
        assertEquals("delivery", saved.id)
        val result = saved.stages.last().single()
        assertEquals("all", result.policy)
        assertEquals(1, result.minimum)
        assertEquals(listOf(FlowRule("Tests"), review.copy(required = false)), result.rules)
        draft.insert(1)
        assertEquals(listOf(FlowRule(draft.agent.id)), draft.flow.stages.last().single().rules)
        draft.remove()
        assertEquals(listOf(FlowRule("Tests"), FlowRule("Review")), draft.agent.rules)
        assertEquals(join, initial.stages.last().single())
    }

    @Test
    fun rejectsInvalidCountsAndMissingMatchesAndResetsRuleOptions() {
        val source = agent("Test")
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(source), listOf(agent("Join")))))
        draft.select(1, 0)
        draft.update(draft.agent.copy(rules = listOf(FlowRule(source.id, count = 0))))
        assertNull(draft.prepareSave())
        assertEquals("count-0", draft.focus?.field)
        draft.update(draft.agent.copy(rules = listOf(FlowRule(source.id, "contains", 2, "  "))))
        draft.select(0, 0)
        assertNull(draft.prepareSave())
        assertEquals("Join", draft.agent.name)
        assertTrue(draft.expanded)
        assertTrue(draft.focus!!.message.contains("Across tasks"))
        draft.update(draft.agent.copy(scope = "flow"))
        assertNull(draft.prepareSave())
        assertEquals("match-0", draft.focus?.field)
        draft.update(draft.agent.copy(rules = listOf(FlowRule(source.id, "finished", 2, "ignored"))))
        assertEquals("", assertNotNull(draft.prepareSave()).stages.last().single().rules.single().match)
        draft.resetRules()
        assertEquals("task", draft.agent.scope)
        assertEquals(listOf(FlowRule(source.id)), draft.agent.rules)
    }

    @Test
    fun validatesMinimumAndPreservesMandatoryRulesAndNotificationFlags() {
        val sources = listOf(agent("Build"), agent("Tests"), agent("Review"))
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(sources, listOf(agent("Join")))))
        draft.select(1, 0)
        draft.update(draft.agent.copy(policy = "minimum", minimum = 4))
        assertNull(draft.prepareSave())
        assertEquals("Minimum rules", draft.focus?.field)
        val node = draft.agent.copy(minimum = 2, notify = true, notifyFailure = true,
            rules = draft.agent.rules.map { it.copy(required = it.agentId == "Review") })
        draft.update(node)
        assertEquals(node, assertNotNull(draft.prepareSave()).stages.last().single())
    }
}
