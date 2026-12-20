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
    fun createsDisconnectedAgentsAndValidatesUnselectedFields() {
        val draft = FlowDraft(Flow())
        draft.remove()
        assertFalse(draft.canRemove)
        assertNull(draft.prepareSave())
        assertEquals("Flow name", draft.focus?.field)
        draft.rename("  Browser delivery  ")
        draft.update(draft.agent.copy(name = " Implement ", instructions = "Implement the task."))
        draft.insert()
        draft.update(draft.agent.copy(name = "Tests"))
        draft.insert()
        draft.update(draft.agent.copy(name = "Review", instructions = "Review the changes.", mode = "sane"))
        draft.insert()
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
        assertTrue(flow.stages.single().all { it.rules.isEmpty() && it.policy == "any" })
        assertTrue(flow.payload().flag("graph"))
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
        assertEquals(join, saved.stages.single().last())
        draft.insert()
        assertEquals(join, draft.flow.stages.single().first { it.id == join.id })
        draft.remove()
        draft.select("Tests")
        draft.remove()
        val result = assertNotNull(draft.prepareSave()).stages.single().first { it.id == join.id }
        assertEquals("any", result.policy)
        assertEquals(1, result.minimum)
        assertEquals(listOf(review.copy(required = false)), result.rules)
        assertEquals(join, initial.stages.last().single())
    }

    @Test
    fun rejectsInvalidCountsAndMissingMatchesAndResetsRuleOptions() {
        val source = agent("Test")
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(source), listOf(agent("Join")))))
        draft.select("Join")
        draft.update(draft.agent.copy(rules = listOf(FlowRule(source.id, count = 0))))
        assertNull(draft.prepareSave())
        assertEquals("count-0", draft.focus?.field)
        draft.update(draft.agent.copy(rules = listOf(FlowRule(source.id, "contains", 2, "  "))))
        draft.select("Test")
        assertNull(draft.prepareSave())
        assertEquals("Join", draft.agent.name)
        assertTrue(draft.expanded)
        assertTrue(draft.focus!!.message.contains("Across tasks"))
        draft.update(draft.agent.copy(scope = "flow"))
        assertNull(draft.prepareSave())
        assertEquals("match-0", draft.focus?.field)
        draft.update(draft.agent.copy(rules = listOf(FlowRule(source.id, "finished", 2, "ignored"))))
        assertEquals("", assertNotNull(draft.prepareSave()).stages.single().last().rules.single().match)
        draft.resetRules()
        assertEquals("task", draft.agent.scope)
        assertEquals(listOf(FlowRule(source.id)), draft.agent.rules)
    }

    @Test
    fun validatesMinimumAndPreservesMandatoryRulesAndNotificationFlags() {
        val sources = listOf(agent("Build"), agent("Tests"), agent("Review"))
        val join = agent("Join").copy(rules = sources.map { FlowRule(it.id) })
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(sources, listOf(join))))
        draft.select("Join")
        draft.update(draft.agent.copy(policy = "minimum", minimum = 4))
        assertNull(draft.prepareSave())
        assertEquals("Minimum rules", draft.focus?.field)
        val node = draft.agent.copy(minimum = 2, notify = true, notifyFailure = true,
            rules = draft.agent.rules.map { it.copy(required = it.agentId == "Review") })
        draft.update(node)
        assertEquals(node, assertNotNull(draft.prepareSave()).stages.single().last())
    }

    @Test
    fun togglesEitherVerdictAndSelfLinksWithoutAddingRulesForOtherSources() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Build"), agent("Review"), agent("Fix")))))
        val success = FlowOutput("Review", "success")
        val failure = FlowOutput("Review", "failure")
        draft.toggle(failure, "Fix")
        assertEquals(listOf(FlowRule("Review", "failure")), draft.agent.rules)
        draft.toggle(success, "Fix")
        assertEquals(listOf(FlowRule("Review", "finished")), draft.agent.rules)
        draft.toggle(failure, "Fix")
        assertEquals(listOf(FlowRule("Review")), draft.agent.rules)
        draft.toggle(success, "Fix")
        assertTrue(draft.agent.rules.isEmpty())
        draft.toggle(success, "Review")
        assertEquals(listOf(FlowRule("Review")), draft.agent.rules)
        draft.toggle(FlowOutput("Build", "success"), "Review")
        assertEquals("any", draft.agent.policy)
        assertEquals(listOf(FlowRule("Review"), FlowRule("Build")), draft.agent.rules)
        val saved = assertNotNull(draft.prepareSave())
        val state = obj("flows" to listOf(saved.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        assertEquals(saved, state.flows.single())
    }

    @Test
    fun layoutRanksLongestPathsAndRetainsFeedbackAndSkippedEdges() {
        val build = agent("Build")
        val review = agent("Review").copy(rules = listOf(FlowRule("Build"), FlowRule("Fix")))
        val fix = agent("Fix").copy(rules = listOf(FlowRule("Review", "failure")))
        val handoff = agent("Handoff").copy(rules = listOf(FlowRule("Build"), FlowRule("Review")))
        val graph = FlowGraphLayout(listOf(fix, handoff, review, build))
        assertEquals(listOf(listOf(build), listOf(review), listOf(handoff, fix)), graph.rows)
        assertEquals(setOf(FlowLink(FlowOutput("Fix", "success"), "Review"),
            FlowLink(FlowOutput("Build", "success"), "Handoff")), graph.indirect.keys)
        assertEquals(5, graph.links.size)
    }

    @Test
    fun cyclesWithoutRootsStartAtFirstMemberNotAtDownstreamNodes() {
        val sink = agent("Sink").copy(rules = listOf(FlowRule("First")))
        val first = agent("First").copy(rules = listOf(FlowRule("Second")))
        val second = agent("Second").copy(rules = listOf(FlowRule("First", "failure")))
        val solo = agent("Solo").copy(rules = listOf(FlowRule("Solo", "finished")))
        val graph = FlowGraphLayout(listOf(sink, first, second, solo))
        assertEquals(listOf(listOf(first, solo), listOf(sink, second)), graph.rows)
        assertEquals(2, graph.indirect.keys.count { it.target == "Solo" })
    }
}
