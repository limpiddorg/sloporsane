package org.limpidd.sos.mobile

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowEditorTest {
    private val model = ModelSelection("openai", "same")
    private fun agent(name: String) = FlowAgent(id = name, name = name, instructions = "Report the $name verdict.", selection = model)

    @Test
    fun notificationChannelsMigrateOnceAndRoundTripIndependently() {
        fun decode(agent: Record) = obj("flows" to listOf(obj("stages" to listOf(listOf(agent)))),
            "tasks" to emptyList<Record>(), "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
            .flowState().flows.single().stages.single().single()
        val legacy = obj("mode" to "sane", "notify" to true, "notifySuccess" to true, "notifyFailure" to true)
        val migrated = decode(legacy)
        assertTrue(migrated.notify && migrated.inboxSuccess && migrated.inboxFailure)
        assertFalse(migrated.notifyRunning || migrated.inboxRunning)
        assertFalse(decode(Record(legacy - "notifySuccess")).inboxSuccess)
        assertFalse(decode(Record(legacy - "notifyFailure")).inboxFailure)
        val edited = migrated.copy(notifyRunning = true, inboxSuccess = false, notifyFailure = false)
        assertEquals(edited, decode(edited.payload()))
        val inverse = edited.copy(notifyRunning = false, inboxRunning = true, notifySuccess = false,
            inboxSuccess = true, notifyFailure = true, inboxFailure = false, notify = false)
        assertEquals(inverse, decode(inverse.payload()))
    }

    @Test
    fun newAgentsKeepIndependentFailureOptOutsAfterSaveAndReopen() {
        val draft = FlowDraft(Flow(name = "Delivery"))
        val (input, first) = draft.flow.stages.single()
        draft.toggle(FlowOutput(input.id, "input"), first.id)
        draft.update(draft.agent.copy(name = "Build", instructions = "Build the app.", selection = model, notifyFailure = false))
        draft.insert(FlowNodeKind.AGENT)
        draft.update(draft.agent.copy(name = "Test", instructions = "Run tests.", selection = model, inboxFailure = false))
        val saved = assertNotNull(draft.prepareSave())
        val snapshot = obj("flows" to listOf(saved.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
        val reopened = FlowDraft(snapshot.flowState().flows.single())
        val (_, build, test) = reopened.flow.stages.single()
        assertFalse(build.notifyFailure)
        assertTrue(build.inboxFailure)
        assertTrue(test.notifyFailure)
        assertFalse(test.inboxFailure)
    }

    @Test
    fun onlyOrdinaryAgentsCanPinMemoryAndUntouchedNodesStayImplicit() {
        val draft = FlowDraft(Flow(name = "Delivery"))
        val (input, agent) = draft.flow.stages.single()
        assertTrue(agent.canSetMemory)
        assertFalse("memoryMode" in agent.payload())
        for (special in listOf(input, agent.copy(humanValidation = true), agent.copy(switchNode = true), agent.copy(crewmateCheck = true))) {
            assertFalse(special.canSetMemory)
            assertFalse("memoryMode" in special.copy(memoryMode = MemoryMode.READ_WRITE).payload())
        }
        draft.toggle(input.outputs.single(), agent.id)
        draft.update(draft.agent.copy(instructions = "Build it.", selection = model))
        draft.insert(FlowNodeKind.AGENT)
        assertNull(draft.agent.memoryMode)
        draft.remove()
        draft.select(agent.id)
        for (mode in MemoryMode.entries) {
            draft.update(draft.agent.copy(memoryMode = mode))
            val saved = assertNotNull(draft.prepareSave())
            val reopened = obj("flows" to listOf(saved.payload()), "defaultMemoryMode" to "read_only",
                "tasks" to emptyList<Record>(), "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
            assertEquals(mode, reopened.flows.single().stages.single().last().memoryMode)
        }
    }

    @Test
    fun agentSelectionRoundTripsIndependentlyOfModeAndResetsToInputInheritance() {
        val review = agent("Review").copy(rules = listOf(FlowRule("Build")), selection = null)
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Build"), review))))
        val input = draft.agent
        val selection = ModelSelection("custom-provider", "same", 65_536, "none")
        assertFalse("selection" in input.copy(selection = selection).payload())
        draft.select("Review")
        assertTrue(draft.canInheritModel)
        assertFalse("selection" in draft.agent.payload())
        draft.update(draft.agent.copy(selection = selection))
        draft.update(draft.agent.copy(mode = "sane"))
        val flow = assertNotNull(draft.prepareSave())
        assertEquals(obj("provider" to "custom-provider", "model" to "same", "contextLimit" to 65_536, "reasoning" to "none"),
            draft.agent.payload().obj("selection"))
        val snapshot = obj("flows" to listOf(flow.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
        val reopened = FlowDraft(snapshot.flowState().flows.single())
        assertEquals(flow, reopened.prepareSave())
        reopened.select("Build")
        assertEquals(model, reopened.agent.selection)
        assertFalse(reopened.canInheritModel)
        reopened.select("Review")
        assertTrue(reopened.canInheritModel)
        reopened.update(reopened.agent.copy(selection = ModelSelection("openai", "same")))
        assertEquals(obj("provider" to "openai", "model" to "same"), reopened.agent.payload().obj("selection"))
        reopened.update(reopened.agent.copy(selection = null))
        assertEquals("sane", reopened.agent.mode)
        assertFalse("selection" in reopened.agent.payload())
        val saved = assertNotNull(reopened.prepareSave())
        val reset = FlowDraft(saved)
        reset.select("Review")
        assertTrue(reset.canInheritModel)
        assertNull(reset.agent.selection)
        assertEquals(selection, draft.agent.selection)
    }

    @Test
    fun mixedInputsRequireAnExplicitModelAndPreserveItAfterDisconnectingTheInput() {
        val review = agent("Review").copy(rules = listOf(FlowRule("Build")), selection = null)
        val draft = FlowDraft(Flow("delivery", "Delivery", listOf(listOf(agent("Build"), review))))
        val input = FlowOutput(draft.agent.id, "input")
        draft.toggle(input, review.id)
        assertFalse(draft.canInheritModel)
        assertNull(draft.prepareSave())
        assertEquals("Select a model for Review.", draft.focus?.message)
        draft.toggle(input, review.id)
        assertTrue(draft.canInheritModel)
        assertNotNull(draft.prepareSave())
        draft.toggle(input, review.id)
        val choice = model.copy(model = "other", reasoning = "high")
        draft.update(draft.agent.copy(selection = choice))
        assertFalse(draft.canInheritModel)
        assertNotNull(draft.prepareSave())
        draft.toggle(input, review.id)
        assertTrue(draft.canInheritModel)
        assertEquals(choice, assertNotNull(draft.prepareSave()).stages.single().last().selection)
    }

    @Test
    fun joinsCompareEffectiveProviderAndModelAfterEveryEdit() {
        val build = agent("Build")
        val tests = agent("Tests").copy(selection = null, rules = listOf(FlowRule(build.id)))
        val review = agent("Review").copy(selection = model.copy(contextLimit = 65_536, reasoning = "high"))
        val join = agent("Join").copy(selection = null, rules = listOf(FlowRule(tests.id, "failure"), FlowRule(review.id, "finished")))
        val draft = FlowDraft(Flow("delivery", "Delivery", listOf(listOf(build, tests, review, join))))
        draft.select(join.id)
        assertTrue(draft.canInheritModel)
        assertNotNull(draft.prepareSave())
        for (different in listOf(model.copy(provider = "custom-provider"), model.copy(model = "other"))) {
            draft.select(build.id)
            val original = draft.agent
            draft.update(original.copy(selection = different))
            assertNull(draft.prepareSave())
            assertEquals(join.id, draft.agent.id)
            assertEquals("Model", draft.focus?.field)
            assertFalse(draft.canInheritModel)
            draft.update(original)
            assertTrue(draft.canInheritModel)
            assertNotNull(draft.prepareSave())
        }
        draft.select(review.id)
        draft.update(draft.agent.copy(selection = model.copy(model = "other")))
        assertNull(draft.prepareSave())
        draft.select(review.id)
        draft.remove()
        draft.select(join.id)
        assertTrue(draft.canInheritModel)
        assertNotNull(draft.prepareSave())
    }

    @Test
    fun feedbackCanInheritFromAnotherExplicitChoiceButNotItself() {
        val review = agent("Review").copy(selection = null, rules = listOf(FlowRule("Build"), FlowRule("Fix")))
        val fix = agent("Fix").copy(selection = null, rules = listOf(FlowRule("Review", "failure")))
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Build"), review, fix))))
        draft.select(review.id)
        assertTrue(draft.canInheritModel)
        assertNotNull(draft.prepareSave())
        draft.toggle(FlowOutput("Build", "success"), review.id)
        assertFalse(draft.canInheritModel)
        assertNull(draft.prepareSave())
        draft.update(draft.agent.copy(selection = model))
        assertFalse(draft.canInheritModel)
        assertNotNull(draft.prepareSave())
        draft.select(fix.id)
        assertTrue(draft.canInheritModel)
    }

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
    fun newFlowNeedsAManualInputLinkAndValidatesUnselectedFields() {
        val draft = FlowDraft(Flow())
        val (input, agent) = draft.flow.stages.single()
        assertEquals(listOf(FlowAgent(input.id, "Input", "list-checks", policy = "any", input = true),
            FlowAgent(agent.id, policy = "any", notifyFailure = true, inboxFailure = true)), draft.flow.stages.single())
        assertNull(draft.prepareSave())
        assertEquals("Flow name", draft.focus?.field)
        draft.rename("  Browser delivery  ")
        draft.select(agent.id)
        draft.update(draft.agent.copy(name = " Implement ", instructions = "Implement the task."))
        assertNull(draft.prepareSave())
        assertEquals("Graph", draft.focus?.field)
        draft.toggle(FlowOutput(input.id, "input"), agent.id)
        assertNull(draft.prepareSave())
        assertEquals("Model", draft.focus?.field)
        assertFalse(draft.canInheritModel)
        assertNotNull(draft.prepareSave(modelSelection = false))
        draft.update(draft.agent.copy(selection = model))
        draft.insert(FlowNodeKind.AGENT)
        draft.update(draft.agent.copy(name = "Tests", selection = model))
        draft.insert(FlowNodeKind.AGENT)
        draft.update(draft.agent.copy(name = "Review", instructions = "Review the changes.", mode = "sane", selection = model))
        draft.insert(FlowNodeKind.AGENT)
        draft.update(draft.agent.copy(name = "Handoff", instructions = "Report the result.", selection = model))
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
        assertEquals(listOf(FlowRule(input.id, "input")), agents.first().rules)
        assertTrue(agents.drop(1).all { it.rules.isEmpty() && it.policy == "any" })
        assertTrue(flow.payload().flag("graph"))
        assertEquals(flow, FlowDraft(flow).prepareSave())
    }

    @Test
    fun renamingAnAgentKeepsItsIdAndReusingItsNameCreatesADistinctNode() {
        val draft = FlowDraft(Flow(id = "delivery", name = "Delivery", stages = listOf(listOf(agent("Build")))))
        draft.select("Build")
        draft.update(draft.agent.copy(name = "Compile"))
        draft.insert(FlowNodeKind.AGENT)
        draft.update(draft.agent.copy(name = "Build", instructions = "Build the app.", selection = model))
        val (_, renamed, added) = assertNotNull(draft.prepareSave()).stages.single()
        assertEquals("Build", renamed.id)
        assertTrue(added.id.isNotBlank() && added.id != renamed.id)
    }

    @Test
    fun keepsRulesWithTheirSourceAndDropsObsoleteEdgesWithoutChangingOriginal() {
        val review = FlowRule("Review", "contains", match = "approved", required = true)
        val join = agent("Join").copy(policy = "minimum", minimum = 2, rules = listOf(review, FlowRule("Tests")))
        val initial = Flow(id = "delivery", name = "Delivery",
            stages = listOf(listOf(agent("Build"), agent("Tests"), agent("Review")), listOf(join)))
        val draft = FlowDraft(initial)
        draft.select("Build")
        draft.remove()
        val saved = assertNotNull(draft.prepareSave())
        assertEquals("delivery", saved.id)
        assertEquals(join, saved.stages.single().last())
        draft.insert(FlowNodeKind.AGENT)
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
        assertEquals(listOf(output), input.outputs)
        assertEquals(listOf("success", "failure"), draft.flow.stages.single().last().outputs.map { it.event })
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
    fun insertsOnlyTheChosenNodeAndPreservesExistingLinksAndTypes() {
        val existing = listOf(FlowAgent(id = "start", input = true, name = "Requests"),
            agent("Build").copy(rules = listOf(FlowRule("start", "input"))),
            agent("Review").copy(rules = listOf(FlowRule("Build", "failure"))))
        val draft = FlowDraft(Flow("delivery", "Delivery", listOf(existing), graph = true))
        draft.insert(FlowNodeKind.INPUT)
        val input = draft.agent
        assertEquals(FlowAgent(input.id, "Input", "list-checks", policy = "any", input = true), input)
        assertEquals(existing + input, draft.flow.stages.single())
        assertEquals("Name", draft.focus?.field)
        draft.insert(FlowNodeKind.AGENT)
        val agent = draft.agent
        assertEquals(FlowAgent(agent.id, policy = "any", notifyFailure = true, inboxFailure = true), agent)
        assertEquals(existing + input + agent, draft.flow.stages.single())
        assertEquals("Name", draft.focus?.field)
        draft.update(agent.copy(name = "Tests", instructions = "Run tests", notify = true, selection = model))
        val tests = draft.agent
        val output = FlowOutput(input.id, "input")
        draft.update(input.copy(input = false))
        draft.toggle(output, tests.id)
        draft.update(draft.agent.copy(input = true))
        val saved = assertNotNull(draft.prepareSave())
        assertEquals(existing + input + tests.copy(rules = listOf(FlowRule(input.id, "input"))), saved.stages.single())
        val reopened = FlowDraft(saved)
        assertEquals(saved, reopened.prepareSave())
        reopened.toggle(output, tests.id)
        reopened.update(tests.copy(input = true))
        assertEquals(existing + input + tests, assertNotNull(reopened.prepareSave()).stages.single())
        reopened.toggle(output, "Build")
        assertEquals(listOf(FlowRule("start", "input"), FlowRule(input.id, "input")), reopened.agent.rules)
    }

    @Test
    fun switchRequiresOneToFourNamedCriteriaAndTheUsualModelSelection() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Build")))))
        assertFalse("switchSupport" in draft.flow.payload())
        val input = draft.agent.outputs.single()
        draft.insert(FlowNodeKind.SWITCH)
        val node = draft.agent
        assertTrue(node.switchNode)
        assertFalse(node.notifyFailure || node.inboxFailure)
        assertEquals("sane", node.mode)
        assertEquals("Switch", node.name)
        val first = node.conditions.single()
        draft.removeCondition(first.id)
        assertEquals(node, draft.agent)
        assertNull(draft.prepareSave())
        assertEquals("Name:${first.id}", draft.focus?.field)
        draft.update(node.copy(conditions = listOf(first.copy(name = "Review"))))
        assertNull(draft.prepareSave())
        assertEquals("Satisfied when:${first.id}", draft.focus?.field)
        draft.update(node.copy(conditions = listOf(first.copy(name = " Review ", criterion = " Needs review. "))))
        draft.toggle(FlowOutput("Build", "success"), node.id)
        assertTrue(draft.canInheritModel)
        assertNull(draft.agent.trigger)
        draft.toggle(input, node.id)
        assertFalse(draft.canInheritModel)
        assertNull(draft.prepareSave())
        assertEquals("Model", draft.focus?.field)
        draft.update(draft.agent.copy(selection = model))
        val saved = assertNotNull(draft.prepareSave()).stages.single().last()
        assertEquals(listOf(SwitchCondition(first.id, "Review", "Needs review.")), saved.conditions)
        assertEquals(model.payload(), saved.payload().obj("selection"))
        assertFalse("trigger" in saved.payload())
        val choice = model.copy(reasoning = "high")
        draft.update(draft.agent.copy(selection = choice))
        val flow = assertNotNull(draft.prepareSave())
        val state = obj("flows" to listOf(flow.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        val reopened = FlowDraft(state.flows.single())
        reopened.select(node.id)
        assertEquals(saved.copy(selection = choice), reopened.agent)
        reopened.update(reopened.agent.copy(selection = model))
        assertFalse("reasoning" in reopened.agent.payload().obj("selection"))
        repeat(5) { draft.addCondition() }
        assertEquals(4, draft.agent.conditions.size)
        assertEquals(4, draft.agent.conditions.map { it.id }.distinct().size)
        assertEquals(listOf(-.375f, -.125f, .125f, .375f),
            draft.agent.outputs.map { FlowGraphLayout(draft.flow.stages.single()).offsets.getValue(it) })
    }

    @Test
    fun switchPortsRemainIndependentAcrossFanOutRenameUnlinkRemovalAndReload() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Build"), agent("Review"), agent("Ship")))))
        draft.insert(FlowNodeKind.SWITCH)
        draft.addCondition()
        val rows = draft.agent.conditions.mapIndexed { i, row -> row.copy(name = "Route $i", criterion = "Matches $i.") }
        draft.update(draft.agent.copy(conditions = rows))
        val node = draft.agent
        val (left, right) = node.outputs
        draft.toggle(FlowOutput("Build", "success"), node.id)
        draft.toggle(FlowOutput(node.id, "success"), "Review")
        draft.toggle(left.copy(conditionId = "missing"), "Review")
        draft.toggle(left, "Review")
        draft.toggle(right, "Review")
        val trigger = assertNotNull(draft.agent.trigger)
        val first = TriggerCondition(node.id, "condition", conditionId = rows[0].id)
        val second = first.copy(conditionId = rows[1].id)
        assertEquals(listOf(first, second), trigger.children)
        draft.update(draft.agent.copy(trigger = trigger.replace(1, second.copy(count = 3)).group(0).addTimer()))
        draft.toggle(left, "Ship")
        val flow = assertNotNull(draft.prepareSave())
        assertTrue(flow.payload().flag("switchSupport"))
        val state = obj("flows" to listOf(flow.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        val reopened = FlowDraft(state.flows.single())
        assertEquals(flow, reopened.prepareSave())
        val links = FlowGraphLayout(reopened.flow.stages.single()).links
        assertEquals(setOf("Review", "Ship"), links.filter { it.output == left }.map { it.target }.toSet())
        reopened.toggle(left, "Review")
        assertEquals(rows[1].id, reopened.agent.verdictRules.single().conditionId)
        assertEquals(second.copy(count = 3), reopened.agent.trigger?.children?.first())
        reopened.toggle(left, "Review")
        reopened.select(node.id)
        reopened.update(reopened.agent.copy(conditions = listOf(rows[0], rows[1].copy(name = "Renamed"))))
        reopened.removeCondition(rows[0].id)
        assertEquals(right, reopened.agent.outputs.single())
        assertEquals("Renamed", reopened.agent.outputLabel(right))
        reopened.select("Ship")
        assertTrue(reopened.agent.verdictRules.isEmpty())
        reopened.select("Review")
        assertEquals(rows[1].id, reopened.agent.verdictRules.single().conditionId)
        assertEquals(second.copy(count = 3), reopened.agent.trigger?.children?.first())
        reopened.select(node.id)
        reopened.remove()
        reopened.select("Review")
        assertTrue(reopened.agent.verdictRules.isEmpty())
        assertTrue(reopened.agent.trigger?.children?.single() is TriggerTimer)
        assertTrue(assertNotNull(reopened.prepareSave()).payload().flag("switchSupport"))
    }

    @Test
    fun ownershipLimitsNewGatesWithoutReplacingLegacyValidation() {
        val user = Flow(name = "Delivery", stages = listOf(listOf(agent("Build"))))
        val draft = FlowDraft(user)
        assertTrue(FlowNodeKind.HUMAN_VALIDATION.availableFor(user))
        assertFalse(FlowNodeKind.CREWMATE_CHECK.availableFor(user))
        draft.insert(FlowNodeKind.CREWMATE_CHECK)
        assertFalse(draft.flow.crewmateCheckSupport)
        draft.insert(FlowNodeKind.HUMAN_VALIDATION)
        draft.toggle(FlowOutput("Build", "success"), draft.agent.id)
        val legacy = assertNotNull(draft.prepareSave())
        for (ownerKey in listOf("crewmateId", "navigatorId")) {
            val stored = Record(legacy.payload() + obj(ownerKey to "crew"))
            val state = obj("flows" to listOf(stored), "tasks" to emptyList<Record>(),
                "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
            val owned = state.flows.single()
            assertEquals("crew", owned.crewmateId)
            assertFalse(FlowNodeKind.HUMAN_VALIDATION.availableFor(owned))
            assertTrue(FlowNodeKind.CREWMATE_CHECK.availableFor(owned))
            val reopened = FlowDraft(owned)
            reopened.insert(FlowNodeKind.HUMAN_VALIDATION)
            assertEquals(legacy.payload(), assertNotNull(reopened.prepareSave()).payload())
        }
    }

    @Test
    fun crewmateCheckReviewsIndividualAgentOutputsAndOnlyContinuesOnSuccess() {
        val draft = FlowDraft(Flow(name = "Delivery", crewmateId = "crew", stages = listOf(listOf(agent("Build"), agent("Ship")))))
        val input = draft.agent
        draft.insert(FlowNodeKind.CREWMATE_CHECK)
        val check = draft.agent
        assertTrue(check.crewmateCheck)
        assertFalse(check.accepts(input))
        assertFalse(check.accepts(check))
        assertFalse(check.accepts(FlowAgent(switchNode = true)))
        assertFalse(check.accepts(FlowAgent(humanValidation = true)))
        assertFalse(FlowAgent(humanValidation = true).accepts(check))
        draft.update(check.copy(crewmateCheck = false))
        assertEquals(check, draft.agent)
        assertNull(draft.prepareSave())
        assertEquals("When to trigger", draft.focus?.field)
        draft.toggle(FlowOutput("Build", "success"), check.id)
        draft.toggle(FlowOutput("Build", "failure"), check.id)
        assertEquals(listOf(FlowRule("Build", "finished")), draft.agent.rules)
        assertNull(draft.agent.trigger)
        assertNull(draft.prepareSave())
        assertEquals("Review instructions", draft.focus?.field)
        draft.update(draft.agent.copy(instructions = "Review performance."))
        val port = check.outputs.single()
        assertEquals(FlowOutput(check.id, "success"), port)
        assertEquals("Continue", check.outputLabel(port))
        draft.toggle(port, "Ship")
        draft.toggle(FlowOutput(check.id, "failure"), "Ship")
        assertEquals(listOf(FlowRule(check.id)), draft.agent.verdictRules)
        val saved = assertNotNull(draft.prepareSave())
        assertTrue(saved.payload().flag("crewmateCheckSupport"))
        val node = saved.stages.single().last().payload()
        assertTrue(node.flag("crewmateCheck"))
        assertEquals("Review performance.", node.str("instructions"))
        for (field in listOf("selection", "trigger", "memoryMode", "notifyArrival", "humanValidationEnabled")) assertFalse(field in node)
        val state = obj("flows" to listOf(Record(saved.payload() + obj("crewmateId" to "crew"))), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        val reopened = FlowDraft(state.flows.single())
        assertEquals(saved, reopened.prepareSave())
        reopened.select(check.id)
        reopened.remove()
        assertTrue(assertNotNull(reopened.prepareSave()).payload().flag("crewmateCheckSupport"))
    }

    @Test
    fun humanValidationAcceptsIndividualAgentResultsWithoutBatchingOrModelSettings() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Implement"), agent("Test")))))
        val input = draft.agent
        draft.insert(FlowNodeKind.HUMAN_VALIDATION)
        val validation = draft.agent
        assertTrue(validation.humanValidation)
        assertTrue(validation.humanValidationEnabled)
        assertEquals("Human validation", validation.name)
        assertEquals("user-round-check", validation.icon)
        assertFalse(validation.notifyArrival)
        assertFalse(validation.notifyFailure || validation.inboxFailure)
        assertNull(validation.selection)
        assertTrue(validation.rules.isEmpty())
        draft.update(validation.copy(humanValidation = false))
        draft.toggle(FlowOutput(input.id, "input"), validation.id)
        draft.toggle(FlowOutput(validation.id, "success"), validation.id)
        assertEquals(validation, draft.agent)
        assertNull(draft.prepareSave())
        assertEquals("When to trigger", draft.focus?.field)

        draft.toggle(FlowOutput("Implement", "success"), validation.id)
        assertEquals(listOf(FlowRule("Implement")), draft.agent.rules)
        draft.toggle(FlowOutput("Implement", "failure"), validation.id)
        draft.toggle(FlowOutput("Test", "failure"), validation.id)
        draft.update(draft.agent.copy(name = "Sign-off", notifyArrival = true))
        val saved = assertNotNull(draft.prepareSave())
        val node = saved.stages.single().last()
        assertEquals("any", node.policy)
        assertNull(node.trigger)
        assertEquals(listOf(FlowRule("Implement", "finished"), FlowRule("Test", "failure")), node.rules)
        assertTrue(node.payload().flag("humanValidation"))
        assertTrue(node.payload().flag("humanValidationEnabled"))
        assertTrue(node.payload().flag("notifyArrival"))
        assertFalse("inboxRunning" in node.payload())
        assertFalse("notifyRunning" in node.payload())
        assertFalse("trigger" in node.payload())
        assertFalse("selection" in node.payload())
        val state = obj("flows" to listOf(saved.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        assertEquals(saved, FlowDraft(state.flows.single()).prepareSave())

        draft.toggle(FlowOutput("Implement", "success"), validation.id)
        assertEquals(FlowRule("Implement", "failure"), draft.agent.rules.first())
        draft.toggle(FlowOutput("Implement", "failure"), validation.id)
        draft.toggle(FlowOutput("Test", "failure"), validation.id)
        assertEquals(validation.copy(name = "Sign-off", notifyArrival = true), draft.agent)
        assertNull(draft.prepareSave())
    }

    @Test
    fun disablingValidationPreservesItsLinksAndArrivalPreferenceAcrossSaves() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Implement"), agent("Ship")))))
        draft.insert(FlowNodeKind.HUMAN_VALIDATION)
        val gate = draft.agent.id
        draft.toggle(FlowOutput("Implement", "success"), gate)
        draft.toggle(FlowOutput(gate, "success"), "Ship")
        draft.select(gate)
        draft.update(draft.agent.copy(notifyArrival = true))
        val enabled = assertNotNull(draft.prepareSave())
        draft.update(draft.agent.copy(humanValidationEnabled = false))
        val disabled = assertNotNull(draft.prepareSave())
        val nodes = disabled.stages.single().map { it.payload() }
        assertTrue(nodes.dropLast(1).none { "humanValidationEnabled" in it })
        assertTrue(nodes.last().flag("humanValidation"))
        assertEquals(JsonPrimitive(false), nodes.last()["humanValidationEnabled"])
        assertTrue(nodes.last().flag("notifyArrival"))

        fun reopen(flow: Record) = FlowDraft(obj("flows" to listOf(flow), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState().flows.single())
        val reopened = reopen(disabled.payload())
        assertEquals(disabled, reopened.prepareSave())
        reopened.select(gate)
        reopened.update(reopened.agent.copy(humanValidationEnabled = true))
        assertEquals(enabled, reopened.prepareSave())

        val legacy = nodes.map { Record(it - "humanValidationEnabled") }
        assertEquals(enabled, reopen(Record(disabled.payload() + obj("stages" to listOf(legacy)))).prepareSave())
    }

    @Test
    fun validationResultUsesTheSettingSavedWithTheJob() {
        val node = FlowAgent(id = "gate", humanValidation = true, humanValidationEnabled = false)
        val flow = Flow(id = "delivery", stages = listOf(listOf(node)), graph = true)
        val gate = obj("flowId" to flow.id, "agentId" to node.id, "humanValidation" to true, "status" to "success")
        val human = Record(gate + obj("sessionId" to "chat"))
        val automatic = Record(gate + obj("humanValidationEnabled" to false))
        val state = obj("flows" to listOf(flow.payload()), "tasks" to emptyList<Record>(),
            "runs" to listOf(human, automatic), "queues" to emptyList<Record>()).flowState()
        assertEquals(listOf("Approved", "Automatic success"), state.runs.map { it.statusLabel })
        assertFalse(state.runs.last().legacyValidation)
        assertFalse(state.runs.last().canOpenOrRead)
        assertTrue(state.inbox.isEmpty())
    }

    @Test
    fun approvedAndRejectedRouteToAgentsOnlyAndKeepTheirVerdictEvents() {
        val draft = FlowDraft(Flow(name = "Delivery", stages = listOf(listOf(agent("Implement"), agent("Ship")))))
        draft.insert(FlowNodeKind.HUMAN_VALIDATION)
        val validation = draft.agent
        draft.toggle(FlowOutput("Implement", "success"), validation.id)
        val approved = FlowOutput(validation.id, "success")
        val rejected = FlowOutput(validation.id, "failure")
        assertEquals(listOf("Approved", "Rejected"), validation.outputs.map(validation::outputLabel))
        draft.insert(FlowNodeKind.HUMAN_VALIDATION)
        draft.toggle(approved, draft.agent.id)
        assertTrue(draft.agent.rules.isEmpty())
        draft.remove()
        draft.toggle(approved, "Ship")
        assertEquals(listOf(TriggerCondition(validation.id, "success")), draft.agent.trigger?.children)
        draft.toggle(rejected, "Implement")
        assertEquals(listOf(TriggerCondition(validation.id, "failure")), draft.agent.trigger?.children)
        val graph = FlowGraphLayout(assertNotNull(draft.prepareSave()).stages.single())
        assertTrue(FlowLink(approved, "Ship") in graph.links)
        assertTrue(FlowLink(rejected, "Implement") in graph.indirect)
        draft.select(validation.id)
        draft.remove()
        assertFalse(draft.flow.stages.single().any { node -> node.rules.any { it.agentId == validation.id } })
    }

    @Test
    fun implicitInputInACycleAlwaysStartsAnAgentEvenWhenValidationIsStoredFirst() {
        val validation = FlowAgent("check", humanValidation = true, policy = "any", rules = listOf(FlowRule("Implement")))
        val implement = agent("Implement").copy(rules = listOf(FlowRule("check", "failure")))
        val flow = Flow(name = "Delivery", stages = listOf(listOf(validation, implement)), graph = true)
        val (input, check, start) = assertNotNull(FlowDraft(flow).prepareSave()).stages.single()
        assertEquals(validation, check)
        assertEquals(implement.rules + FlowRule(input.id, "input"), start.rules)
    }

    @Test
    fun inputLinksDoNotChangeLegacyMinimumMatchesOrNotifications() {
        val sources = listOf(agent("Build"), agent("Tests"), agent("Review"))
        val join = agent("Join").copy(policy = "minimum", minimum = 2, notify = true, notifyFailure = true,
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
    fun editingATaskScopedTriggerKeepsItsConditionsAndSavesAcrossTasks() {
        val trigger = TriggerGroup(children = listOf(TriggerCondition("Build", "success", 2)))
        val review = agent("Review").copy(policy = "any", rules = listOf(FlowRule("Build")), trigger = trigger)
        val legacy = Record(review.payload() + obj("scope" to "task"))
        val flow = obj("id" to "f", "name" to "Delivery", "graph" to true,
            "stages" to listOf(listOf(agent("Build").payload(), legacy)))
        val state = obj("flows" to listOf(flow), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        val draft = FlowDraft(state.flows.single())
        draft.rename("Release")
        val saved = assertNotNull(draft.prepareSave()).stages.single().last()
        assertEquals(review, saved)
        assertEquals("flow", saved.payload().str("scope"))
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
        draft.update(draft.agent.copy(trigger = tree))
        val saved = assertNotNull(draft.prepareSave())
        assertEquals("flow", saved.stages.single().last().payload().str("scope"))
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
    fun removingNestedVerdictKeepsRoutingAndReopensWithOnlyTheTimer() {
        val build = TriggerCondition("Build", "success", count = 3)
        val timer = TriggerTimer("delay", 300)
        val tree = TriggerGroup("and", listOf(TriggerGroup("or", listOf(build, timer))))
        val ship = agent("Ship").copy(policy = "any", rules = listOf(FlowRule("Build", "finished")), trigger = tree)
        val draft = FlowDraft(Flow(name = "Release", stages = listOf(listOf(agent("Build"), ship))))
        draft.select("Ship")
        val order = TriggerOrder(tree)
        assertTrue(order.canRemove)
        assertTrue(order.missingRules(ship.rules).isEmpty())
        assertEquals(TriggerGroup("and", listOf(build)), tree.relocate(timer))
        draft.update(ship.copy(trigger = tree.relocate(build)))
        val saved = assertNotNull(draft.prepareSave())
        val state = obj("flows" to listOf(saved.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        val reopened = FlowDraft(state.flows.single())
        reopened.select("Ship")
        assertEquals(ship.rules, reopened.agent.rules)
        val onlyTimer = assertNotNull(reopened.agent.trigger)
        assertEquals(TriggerGroup("and", listOf(timer)), onlyTimer)
        assertFalse(TriggerOrder(onlyTimer).canRemove)
        assertEquals(ship.rules, TriggerOrder(onlyTimer).missingRules(reopened.agent.rules))
        reopened.toggle(FlowOutput("Build", "success"), "Ship")
        assertEquals(onlyTimer, reopened.agent.trigger)
        val missing = TriggerOrder(onlyTimer).missingRules(reopened.agent.rules).single()
        val restored = onlyTimer.addCondition(missing)
        assertEquals(TriggerGroup("and", listOf(timer, TriggerCondition("Build", "failure"))), restored)
        assertTrue(TriggerOrder(restored).missingRules(reopened.agent.rules).isEmpty())
    }

    @Test
    fun omittedSwitchOutputIsRestoredAtRootWithoutDuplicatingItsNestedSibling() {
        val left = FlowRule("Areas", "condition", conditionId = "left")
        val right = left.copy(conditionId = "right")
        val validation = FlowRule("Review", "success")
        val rules = listOf(FlowRule("Start", "input"), left, right, validation)
        val tree = TriggerGroup().addCondition(left).addCondition(right).addTimer().group(1)
        val omitted = tree.relocate(TriggerCondition("Areas", "condition", conditionId = "left"))
        assertEquals(listOf(left, validation), TriggerOrder(omitted).missingRules(rules))
        val restored = omitted.addCondition(left)
        assertEquals(listOf(tree.children[1], tree.children[0]), restored.children)
        assertEquals(listOf(validation), TriggerOrder(restored).missingRules(rules))
    }

    @Test
    fun disconnectingLastActiveVerdictFallsBackToAConnectedNonInputSource() {
        val ship = agent("Ship").copy(policy = "any", rules = listOf(FlowRule("Start", "input"),
            FlowRule("Build"), FlowRule("Review", "failure")), trigger = TriggerGroup().addCondition(FlowRule("Build")))
        val nodes = listOf(FlowAgent("Start", input = true), agent("Build"), agent("Review"), ship)
        val draft = FlowDraft(Flow(name = "Release", stages = listOf(nodes)))
        draft.toggle(FlowOutput("Build", "success"), "Ship")
        assertEquals(TriggerGroup(children = listOf(TriggerCondition("Review", "failure"))), draft.agent.trigger)
        draft.toggle(FlowOutput("Review", "failure"), "Ship")
        assertEquals(TriggerGroup(), draft.agent.trigger)
    }

    @Test
    fun movingTimersAndAgentsAcrossBracketsPreservesDraftIdentityRoutingAndSaveOrder() {
        val draft = FlowDraft(Flow(name = "Release", stages = listOf(listOf("Build", "Review", "Audit", "Ship").map(::agent))))
        for (source in listOf("Build", "Review", "Audit")) draft.toggle(FlowOutput(source, "success"), "Ship")
        val routes = draft.agent.rules
        val initial = assertNotNull(draft.agent.trigger).addTimer()
        val (build, review, audit) = initial.children.take(3)
        val minute = initial.children.last() as TriggerTimer
        assertEquals(60, minute.durationSeconds)
        val timer = minute.copy(durationSeconds = 300)
        val flat = initial.replace(3, timer)
        val first = TriggerOrder(flat).move(timer, 2, 0)
        assertEquals(listOf(build, review, timer, audit), first.children)
        val outer = first.group(1).copy(op = "and")
        val moved = TriggerOrder(outer).move(audit as TriggerCondition, 2, 1)
        val inner = TriggerGroup("or", listOf(review, audit, timer))
        assertEquals(TriggerGroup("and", listOf(build, inner)), moved)
        assertEquals(flat, initial.replace(3, timer))
        draft.update(draft.agent.copy(trigger = moved))
        val saved = assertNotNull(draft.prepareSave())
        val state = obj("flows" to listOf(saved.payload()), "tasks" to emptyList<Record>(),
            "runs" to emptyList<Record>(), "queues" to emptyList<Record>()).flowState()
        val reopened = FlowDraft(state.flows.single())
        reopened.select("Ship")
        assertEquals(draft.agent, reopened.agent)
        assertEquals(routes, reopened.agent.rules)
        assertEquals(obj("timerId" to minute.timerId, "durationSeconds" to 300), timer.payload())
        reopened.toggle(FlowOutput("Review", "failure"), "Ship")
        val edited = assertNotNull(reopened.agent.trigger)
        assertEquals(TriggerCondition("Review", "finished"), (edited.children[1] as TriggerGroup).children.first())
        assertEquals(timer, (edited.children[1] as TriggerGroup).children.last())
        assertEquals(outer, TriggerOrder(moved).move(audit, 3, 0))
        assertEquals(TriggerGroup("and", listOf(build, review, audit)), outer.relocate(timer))
        assertEquals(TriggerGroup("and", listOf(timer, build, review, audit)), TriggerOrder(outer).move(timer, 0, 0))
        for (source in listOf("Build", "Review", "Audit")) reopened.toggle(FlowOutput(source, "success"), "Ship")
        reopened.toggle(FlowOutput("Review", "failure"), "Ship")
        assertEquals(TriggerGroup("and", listOf(timer)), reopened.agent.trigger)
        assertEquals("flow", reopened.agent.payload().str("scope"))
        reopened.toggle(FlowOutput("Audit", "success"), "Ship")
        assertEquals(TriggerGroup("and", listOf(timer, audit)), reopened.agent.trigger)
    }

    @Test
    fun bracketBoundaryAcceptsEitherDepthAndPreservesEventsAndCounts() {
        val build = TriggerCondition("Build", "failure", 4)
        val review = TriggerCondition("Review", "finished", 2)
        val timer = TriggerTimer("delay", 17)
        val pair = TriggerGroup("and", listOf(review, timer))
        val tree = TriggerGroup("or", listOf(build, pair))
        val order = TriggerOrder(tree)
        assertEquals(tree, order.move(build, 0, 0))
        assertEquals(tree, order.move(build, -1, 0))
        assertEquals(listOf(pair.copy(children = listOf(build, review, timer))), order.move(build, 0, 1).children)
        assertEquals(listOf(pair, build), order.move(build, 2, 0).children)
        assertEquals(listOf(pair.copy(children = listOf(review, timer, build))), order.move(build, 2, 1).children)
        assertEquals(listOf(build, pair.copy(children = listOf(timer, review))), order.move(timer, 1, 1).children)
        assertEquals(listOf(build, review, timer), order.move(timer, 2, 0).children)
        assertEquals(listOf(build, timer), tree.changePort("Review", null).children)
    }

    @Test
    fun dragBetweenAdjacentBracketsCanTargetTheStartOfTheSecondGroup() {
        val first = TriggerGroup("and", listOf(TriggerCondition("Build", "success"), TriggerCondition("Review", "success")))
        val second = TriggerGroup("or", listOf(TriggerCondition("Audit", "success"), TriggerCondition("Tests", "success")))
        val timer = TriggerTimer("delay", 300)
        val tree = TriggerGroup("and", listOf(first, second, timer))
        val order = TriggerOrder(tree)
        assertEquals(listOf(first, second.copy(children = listOf(timer) + second.children)), order.move(timer, 2, 1).children)
        assertEquals(listOf(first.copy(children = first.children + timer), second), order.place(timer, 2, 1, nearerNext = false).children)
        assertEquals(tree, order.move(order.rows[2], 2, 1))
        assertEquals(listOf(first, timer, second), order.move(timer, 2, 0).children)
    }

    @Test
    fun timersAreDistinctPositiveWholeSecondsWithNoResultCount() {
        val group = TriggerGroup(children = listOf(TriggerCondition("Build", "success"))).addTimer().addTimer()
        assertEquals(2, group.children.filterIsInstance<TriggerTimer>().map { it.timerId }.distinct().size)
        val max = TriggerTimer("max", Int.MAX_VALUE)
        assertEquals(max, group.replace(2, max).payload().triggerGroup().children.last())
        val duplicate = group.replace(2, group.children[1]).group(0)
        assertFailsWith<IllegalArgumentException> { duplicate.payload().triggerGroup() }
        for (seconds in listOf(0, -1, 2147483648L, 3.5, "30")) {
            val invalid = obj("timerId" to "invalid", "durationSeconds" to seconds)
            assertFailsWith<IllegalArgumentException> { obj("op" to "or", "children" to listOf(invalid)).triggerGroup() }
        }
        val counted = Record(max.payload() + obj("count" to 1))
        assertFailsWith<IllegalArgumentException> { obj("op" to "or", "children" to listOf(counted)).triggerGroup() }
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
        val input = FlowOutput(draft.flow.stages.single().first().id, "input")
        draft.toggle(input, "Review")
        assertEquals(TriggerGroup(), draft.agent.trigger)
        draft.toggle(input, "Review")
        assertEquals(TriggerGroup(), assertNotNull(draft.prepareSave()).stages.single().last().trigger)
        draft.insert(FlowNodeKind.INPUT)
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
        val review = agent("Review").copy(policy = "minimum", minimum = 2, rules = rules)
        val draft = FlowDraft(Flow(name = "Release", stages = listOf(listOf(agent("Build"), agent("Audit"), review))))
        draft.toggle(FlowOutput("Build", "success"), "Audit", flowTriggers = false)
        assertFalse("trigger" in draft.agent.payload())
        assertEquals(review, assertNotNull(draft.prepareSave()).stages.single().last())
        draft.toggle(FlowOutput("Review", "failure"), "Review")
        assertNull(draft.agent.trigger)
        assertEquals(rules, draft.agent.rules.take(2))
        val replaced = draft.agent.replacePolicy()
        assertEquals("flow", replaced.payload().str("scope"))
        assertEquals("any", replaced.policy)
        assertEquals(1, replaced.minimum)
        assertEquals(listOf(FlowRule("Build", "finished"), rules[1], FlowRule("Review", "failure")), replaced.rules)
        assertEquals(TriggerGroup("or", listOf(TriggerCondition("Build", "finished", 2), TriggerCondition("Audit", "failure"),
            TriggerCondition("Review", "failure"))), replaced.trigger)
        assertFalse("trigger" in review.payload())
    }

    @Test
    fun switchCardsStaySquareAndGrowForPortsAndLargerText() {
        for (count in 1..4) {
            assertEquals(DpSize(192.dp, 192.dp), switchCardSize(count, false, 18.dp, 80.dp))
            val side = listOf(192, 192, 216, 288)[count - 1].dp
            assertEquals(DpSize(side, side), switchCardSize(count, true, 18.dp, 148.dp))
        }
        assertEquals(DpSize(256.dp, 256.dp), switchCardSize(4, false, 32.dp, 110.dp))
        assertEquals(DpSize(206.dp, 206.dp), switchCardSize(1, true, 32.dp, 206.dp))
    }

    @Test
    fun layoutOrdersSwitchOutputsAndCentersTheJoinInBothDirections() {
        val conditions = listOf("Code", "Docs", "Tests", "Other").map { SwitchCondition(it, it, "Includes $it.") }
        val route = agent("Route").copy(switchNode = true, conditions = conditions)
        val branches = conditions.map { agent(it.name).copy(rules = listOf(FlowRule(route.id, "condition", conditionId = it.id))) }
        val join = agent("Join").copy(rules = branches.map { FlowRule(it.id) })
        val graph = FlowGraphLayout(listOf(route, join) + branches.reversed())
        for (vertical in listOf(false, true)) {
            val diagram = graph.place(320.dp, vertical, editing = true) { agent, _ ->
                if (agent.switchNode) switchCardSize(agent.conditions.size, vertical, 18.dp, 148.dp) else DpSize(160.dp, 96.dp)
            }
            val source = diagram.cards.getValue(route.id)
            val inlet = source.input(vertical) - source.position
            assertEquals(if (vertical) 144.dp else 0.dp, inlet.x)
            assertEquals(if (vertical) 0.dp else 96.dp, inlet.y)
            val end = diagram.cards.getValue(join.id).input(vertical)
            val ports = route.outputs.map { source.output(vertical, graph.offsets.getValue(it)) }
            val targets = branches.map { diagram.cards.getValue(it.id).input(vertical) }
            for ((i, target) in targets.withIndex()) {
                val port = ports[i]
                if (vertical) {
                    assertEquals(source.position.x + 36.dp + 72.dp * i, port.x)
                    assertEquals(source.position.y + 288.dp, port.y)
                    assertTrue(port.y < target.y && target.y < end.y)
                    assertEquals(end.x + 176.dp * (i - 1.5f), target.x)
                } else {
                    assertEquals(source.position.y + 24.dp + 48.dp * i, port.y)
                    assertEquals(source.position.x + 192.dp, port.x)
                    assertTrue(port.x < target.x && target.x < end.x)
                    assertEquals(end.y + 112.dp * (i - 1.5f), target.y)
                }
            }
        }
    }

    @Test
    fun longChainsExtendTheCanvasWithoutShrinkingCards() {
        val chain = (0..31).map { agent("$it").copy(rules = if (it == 0) emptyList() else listOf(FlowRule("${it - 1}"))) }
        val graph = FlowGraphLayout(chain)
        for (vertical in listOf(false, true)) {
            val diagram = graph.place(320.dp, vertical, editing = false) { _, _ -> DpSize(188.dp, 96.dp) }
            val last = diagram.cards.getValue("31")
            val port = last.output(vertical, 0f)
            assertEquals(40.dp + (if (vertical) 146 else 238).dp * 31, if (vertical) last.position.y else last.position.x)
            assertTrue(diagram.size.width > port.x && diagram.size.height > port.y)
        }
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
