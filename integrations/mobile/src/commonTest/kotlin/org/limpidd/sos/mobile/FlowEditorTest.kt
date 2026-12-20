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
    fun groupingKeepsBothNeighborsWithinTheDaemonDepthLimit() {
        var root = TriggerGroup(children = List(33) { TriggerCondition("agent$it", "success") })
        repeat(31) {
            assertTrue(root.canGroup(0, 0))
            root = root.group(0)
        }
        assertFalse(root.canGroup(0, 0))
        assertTrue(root.ungroup(0).canGroup(0, 0))
    }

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
        val (input, agent) = draft.flow.stages.single()
        assertTrue(input.input)
        assertEquals("Input", input.name)
        assertEquals(listOf(FlowRule(input.id, "input")), agent.rules)
        assertNull(draft.prepareSave())
        assertEquals("Flow name", draft.focus?.field)
        draft.rename("  Browser delivery  ")
        draft.select(agent.id)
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
        val agents = flow.stages.single().filterNot { it.input }
        assertEquals(listOf("Implement", "Tests", "Review", "Handoff"), agents.map { it.name })
        assertEquals(listOf("slop", "slop", "sane", "slop"), agents.map { it.mode })
        assertEquals(5, flow.stages.single().map { it.id }.distinct().size)
        assertTrue(agents.drop(1).all { it.rules.isEmpty() && it.policy == "any" })
        assertTrue(flow.payload().flag("graph"))
    }

    @Test
    fun renamingAnAgentKeepsItsIdAndReusingItsNameCreatesADistinctNode() {
        val draft = FlowDraft(Flow(id = "delivery", name = "Delivery", stages = listOf(listOf(agent("Build")))))
        draft.select("Build")
        draft.update(draft.agent.copy(name = "Compile"))
        draft.insert()
        draft.update(draft.agent.copy(name = "Build", instructions = "Build the app."))
        val (_, renamed, added) = assertNotNull(draft.prepareSave()).stages.single()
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
        draft.select("Build")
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
    fun requiresAConnectedInputAndAllowsOneOutputToFeedSeveralAgents() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Test"), agent("Review")))))
        val input = draft.flow.stages.single().first()
        val output = FlowOutput(input.id, "input")
        assertEquals(listOf("input"), input.outputs)
        assertEquals(listOf("success", "failure"), draft.flow.stages.single().last().outputs)
        val graph = FlowGraphLayout(draft.flow.stages.single())
        assertEquals(setOf(output), graph.outputs)
        assertEquals(listOf(FlowLink(output, "Test"), FlowLink(output, "Review")), graph.links)
        draft.toggle(output, "Test")
        draft.toggle(output, "Review")
        assertNull(draft.prepareSave())
        assertEquals("Graph", draft.focus?.field)
        draft.toggle(output, "Review")
        draft.toggle(FlowOutput("Test", "success"), input.id)
        draft.toggle(FlowOutput(input.id, "failure"), "Test")
        draft.toggle(FlowOutput("Review", "input"), "Test")
        draft.toggle(output, input.id)
        val (saved, test, review) = assertNotNull(draft.prepareSave()).stages.single()
        assertTrue(saved.rules.isEmpty())
        assertTrue(test.rules.isEmpty())
        assertEquals(listOf(FlowRule(input.id, "input")), review.rules)
        draft.select(input.id)
        draft.remove()
        assertNull(draft.prepareSave())
        draft.remove()
        assertFalse(draft.canRemove)
    }

    @Test
    fun changingTypeRequiresDisconnectedNodesAndKeepsCustomSettings() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Review")))))
        draft.insert()
        assertFalse(draft.connected)
        draft.changeType()
        val input = draft.agent
        assertTrue(input.input)
        assertEquals("Input", input.name)
        draft.toggle(FlowOutput(input.id, "input"), "Review")
        val saved = assertNotNull(draft.prepareSave())
        assertEquals(2, saved.stages.single()[1].rules.size)
        assertEquals(saved, FlowDraft(saved).prepareSave())
        draft.select(input.id)
        assertTrue(draft.connected)
        draft.changeType()
        assertTrue(draft.agent.input)
        draft.toggle(FlowOutput(input.id, "input"), "Review")
        draft.changeType()
        assertFalse(draft.agent.input)
        draft.select(input.id)
        draft.changeType()
        assertFalse(draft.agent.input)
        assertEquals("New agent", draft.agent.name)
        assertNull(draft.prepareSave())
        assertEquals("Instructions", draft.focus?.field)
        draft.update(draft.agent.copy(name = "Tests", instructions = "Run tests", notify = true))
        val tests = draft.agent
        draft.changeType()
        assertEquals("Tests", draft.agent.name)
        draft.changeType()
        assertEquals(tests, draft.agent)
    }

    @Test
    fun inputLinksDoNotChangeLegacyMinimumScopeMatchesOrNotifications() {
        val sources = listOf(agent("Build"), agent("Tests"), agent("Review"))
        val join = agent("Join").copy(policy = "minimum", minimum = 2, scope = "flow", notify = true, notifyFailure = true,
            rules = listOf(FlowRule("Build"), FlowRule("Tests", "finished", 2), FlowRule("Review", "contains", 1, "approved", true)))
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(sources, listOf(join))))
        val output = FlowOutput(draft.flow.stages.single().first().id, "input")
        draft.toggle(output, join.id)
        assertEquals(join.copy(rules = join.rules + FlowRule(output.source, "input")), assertNotNull(draft.prepareSave()).stages.single().last())
        draft.toggle(output, join.id)
        assertEquals(join, assertNotNull(draft.prepareSave()).stages.single().last())
    }

    @Test
    fun togglesEitherVerdictAndSelfLinksWithoutAddingRulesForOtherSources() {
        val input = FlowAgent(id = "start", input = true, name = "Input", policy = "any")
        val build = agent("Build").copy(rules = listOf(FlowRule(input.id, "input")))
        val draft = FlowDraft(Flow(name = "Delivery", graph = true, stages = listOf(listOf(input, build, agent("Review"), agent("Fix")))))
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
        val index = FlowActivityIndex(state, saved)
        assertEquals(input, index.firstInput)
        assertEquals(setOf("Build", "Review", "Fix"), index.agents.keys)
    }

    @Test
    fun nestsAdjacentConditionsAndKeepsEachOperatorThroughSavingAndUngrouping() {
        val sources = listOf("Build", "Review", "Tests", "Audit")
        val draft = FlowDraft(Flow(name = "Release", stages = listOf((sources + "Ship").map(::agent))))
        for (id in sources) draft.toggle(FlowOutput(id, "success"), "Ship")
        val flat = assertNotNull(draft.agent.trigger)
        val leaves = sources.map { TriggerCondition(it, "success") }
        assertEquals(TriggerGroup("or", leaves), flat)
        val paired = flat.group(2)
        val both = (paired.children[2] as TriggerGroup).copy(op = "and")
        val tree = paired.replace(2, both).group(1).copy(op = "and")
        val branch = TriggerGroup("or", listOf(leaves[1], TriggerGroup("and", leaves.takeLast(2))))
        assertEquals(TriggerGroup("and", listOf(leaves[0], branch)), tree)
        draft.update(draft.agent.copy(trigger = tree, scope = "flow"))
        val saved = assertNotNull(draft.prepareSave())
        val state = obj("flows" to listOf(saved.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        val reopened = FlowDraft(state.flows.single())
        reopened.select("Ship")
        assertEquals(draft.agent, reopened.agent)
        assertEquals(TriggerGroup("and", leaves), assertNotNull(reopened.agent.trigger).ungroup(1).ungroup(2))

        reopened.select("Audit")
        reopened.update(reopened.agent.copy(name = "Security"))
        reopened.select("Ship")
        assertEquals(tree, reopened.agent.trigger)
        reopened.toggle(FlowOutput("Tests", "success"), "Ship")
        assertEquals(TriggerGroup("and", listOf(leaves[0], TriggerGroup("or", listOf(leaves[1], leaves[3])))), reopened.agent.trigger)
        reopened.select("Audit")
        reopened.remove()
        reopened.select("Ship")
        assertEquals(TriggerGroup("and", leaves.take(2)), reopened.agent.trigger)
    }

    @Test
    fun verdictPortsForceEventsButNeverResetCountsOrAddInputConditions() {
        val draft = FlowDraft(Flow(name = "Check", stages = listOf(listOf(agent("Review")))))
        val success = FlowOutput("Review", "success")
        val failure = FlowOutput("Review", "failure")
        draft.toggle(success, "Review")
        val condition = TriggerCondition("Review", "success", 3)
        val group = TriggerGroup(children = listOf(condition))
        draft.update(draft.agent.copy(trigger = group))
        draft.toggle(failure, "Review")
        assertEquals(listOf(condition.copy(event = "finished")), draft.agent.trigger?.children)
        draft.update(draft.agent.copy(trigger = group))
        assertEquals(listOf(FlowRule("Review", "finished")), draft.agent.verdictRules)
        draft.toggle(success, "Review")
        assertEquals(listOf(condition.copy(event = "failure")), draft.agent.trigger?.children)
        draft.toggle(failure, "Review")
        assertEquals(TriggerGroup(), draft.agent.trigger)
        draft.toggle(FlowOutput(draft.flow.stages.single().first().id, "input"), "Review")
        draft.changeType()
        assertTrue(draft.agent.input)
        assertNull(draft.agent.trigger)
    }

    @Test
    fun emptyAndSingleChildRootsRoundTripButInvalidSubgroupsNeverFallbackToLegacy() {
        val one = TriggerGroup(children = listOf(TriggerCondition("A", "success")))
        assertEquals(TriggerGroup(), TriggerGroup().payload().triggerGroup())
        assertEquals(one, one.payload().triggerGroup())
        assertFailsWith<IllegalArgumentException> { TriggerGroup(children = listOf(one)).payload().triggerGroup() }
        assertFailsWith<IllegalArgumentException> { one.copy(op = "minimum").payload().triggerGroup() }
        assertFailsWith<IllegalArgumentException> { one.replace(0, TriggerCondition("A", "success", 0)).payload().triggerGroup() }
    }

    @Test
    fun replacingHistoricalPoliciesIsExplicitAndOldDaemonsKeepPlainRules() {
        val rules = listOf(FlowRule("Build", "contains", 2, "ok", true), FlowRule("Audit", "failure"))
        val review = agent("Review").copy(scope = "flow", policy = "minimum", minimum = 2, rules = rules)
        val draft = FlowDraft(Flow(name = "Release", stages = listOf(listOf(agent("Build"), agent("Audit"), review))))
        draft.toggle(FlowOutput("Build", "success"), "Audit", flowTriggers = false)
        assertFalse("trigger" in draft.agent.payload())
        assertEquals(review, assertNotNull(draft.prepareSave()).stages.single().last())
        draft.toggle(FlowOutput("Review", "failure"), "Review")
        assertNull(draft.agent.trigger)
        assertEquals(rules, draft.agent.rules.take(2))
        val replaced = draft.agent.replacePolicy()
        assertEquals("flow", replaced.scope)
        assertEquals("any", replaced.policy)
        assertEquals(1, replaced.minimum)
        assertEquals(listOf(FlowRule("Build", "finished"), rules[1], FlowRule("Review", "failure")), replaced.rules)
        assertEquals(TriggerGroup("or", listOf(TriggerCondition("Build", "finished", 2), TriggerCondition("Audit", "failure"),
            TriggerCondition("Review", "failure"))), replaced.trigger)
        assertFalse("trigger" in review.payload())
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
        val legacy = Flow(name = "Cycle", graph = true, stages = listOf(listOf(sink, first, second, solo)))
        val nodes = assertNotNull(FlowDraft(legacy).prepareSave()).stages.single()
        val rule = FlowRule(nodes.first().id, "input")
        assertEquals(listOf(sink, first.copy(rules = first.rules + rule), second, solo.copy(rules = solo.rules + rule)), nodes.drop(1))
    }
}
