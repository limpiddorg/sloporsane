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
    fun resumeRequiresAnExplicitDaemonFlagOnTheIdleOriginalJob() {
        val error = obj("id" to "handoff", "sessionId" to "s3", "anchor" to "work", "status" to "error")
        fun attached(fields: Record) = state.copy(flowState = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(),
            "queues" to emptyList<Record>(), "runs" to listOf(Record(error + fields))).flowState())
        assertNull(attached(emptyRecord).resumableFlowRun)
        assertNull(attached(obj("canResume" to false)).resumableFlowRun)
        assertNull(attached(obj("canResume" to "true")).resumableFlowRun)
        val eligible = attached(obj("canResume" to true))
        assertEquals("handoff", eligible.resumableFlowRun?.id)
        assertNull(eligible.copy(session = obj("id" to "fork")).resumableFlowRun)
        assertNull(eligible.copy(work = Work.SENDING).resumableFlowRun)
        assertNull(eligible.copy(question = obj("questionId" to "q")).resumableFlowRun)
        assertNull(eligible.copy(permission = obj("permissionId" to "p")).resumableFlowRun)
        for (status in listOf("running", "queued", "success")) {
            assertNull(attached(obj("status" to status, "canResume" to true)).resumableFlowRun)
        }
    }

    @Test
    fun switchShowsOnlyFrozenFactsIncludingFalseAndNeverAnAgentVerdict() {
        val results = listOf(obj("id" to "code", "name" to "Code", "satisfied" to true, "reason" to "Two files changed."),
            obj("id" to "docs", "name" to "Docs", "satisfied" to false, "reason" to "No document changed."))
        val job = obj("id" to "check", "anchor" to "work", "sessionId" to "s3", "switchNode" to true,
            "status" to "success", "results" to results)
        val flow = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(),
            "queues" to emptyList<Record>(), "runs" to listOf(job)).flowState()
        val run = flow.runs.single()
        assertEquals("Evaluated", run.statusLabel)
        assertEquals("Cancelled", run.copy(status = "cancelled").statusLabel)
        assertEquals(listOf(SwitchResult("code", "Code", true, "Two files changed."),
            SwitchResult("docs", "Docs", false, "No document changed.")), run.results)
        val attached = state.copy(flowState = flow)
        val history = project(listOf(work, tagged("hidden", true, "Unvalidated response"))) + ActivityRow("reasoning")
        val discussion = assertNotNull(attached.runDiscussion(history))
        assertTrue(discussion.results.isEmpty())
        assertEquals(listOf("work"), discussion.visibleRows(history).map { it.key })
        val later = project(listOf(textRecord("later", "user", "More?"), textRecord("answer", "assistant", "Yes.")))
        val fork = assertNotNull(attached.copy(session = obj("id" to "fork")).runDiscussion(history + later))
        assertEquals(listOf(history.first()) + later, fork.visibleRows(history + later))
        val failed = run.copy(status = "error", canResume = true)
        assertNull(attached.copy(flowState = FlowState(runs = listOf(failed))).resumableFlowRun)
        val running = run.copy(status = "running")
        assertFalse(attached.copy(work = Work.RUNNING, info = obj("flow_message_queue" to true),
            flowState = FlowState(runs = listOf(running))).canQueue)
    }

    @Test
    fun switchReevaluationRequiresAFlagAndTheCurrentActivationInTheOriginalTerminalJob() {
        val job = obj("id" to "route", "sessionId" to "s3", "anchor" to "work", "status" to "error",
            "switchNode" to true, "canResume" to true, "switchActivation" to "a1")
        fun attached(vararg fields: Pair<String, Any?>) = state.copy(flowState = obj("flows" to emptyList<Record>(),
            "tasks" to emptyList<Record>(), "queues" to emptyList<Record>(), "runs" to listOf(Record(job + obj(*fields)))).flowState())
        assertNull(attached().resumableFlowRun)
        assertNull(attached("canReevaluate" to "true").resumableFlowRun)
        for (invalid in listOf(null, 4, "")) {
            assertNull(attached("canReevaluate" to true, "switchActivation" to invalid).resumableFlowRun)
        }
        for (status in listOf("running", "queued", "failure")) {
            assertNull(attached("canReevaluate" to true, "status" to status).resumableFlowRun)
        }
        for (status in listOf("success", "error", "cancelled")) {
            val eligible = attached("canReevaluate" to true, "status" to status)
            assertEquals("a1", eligible.resumableFlowRun?.switchActivation)
            assertNull(eligible.copy(session = obj("id" to "fork")).resumableFlowRun)
            assertNull(eligible.copy(work = Work.RUNNING).resumableFlowRun)
        }
    }

    @Test
    fun workAndTriggerLinksShowOnlyTheFrozenPortsUsedByEachChild() {
        val route = obj("id" to "r", "agentName" to "Route", "runNumber" to 1, "sessionId" to "s1",
            "switchNode" to true, "status" to "success", "results" to listOf(
                obj("id" to "x", "name" to "Tests", "satisfied" to true),
                obj("id" to "y", "name" to "Docs", "satisfied" to true)))
        val build = obj("id" to "b", "agentName" to "Build", "runNumber" to 2, "sessionId" to "s2",
            "parents" to listOf("r"), "conditionSources" to listOf(obj("runId" to "r", "conditionId" to "x", "name" to "Tests")))
        val snapshot = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(),
            "queues" to emptyList<Record>(), "runs" to listOf(route, build)).flowState()
        val (parent, child) = snapshot.runs
        assertEquals(listOf(ConditionSource("r", "x", "Tests")), child.conditionSources)
        val linked = state.copy(flowState = snapshot)
        val upstream = assertNotNull(linked.copy(session = obj("id" to "s1")).runDiscussion(emptyList()))
        assertEquals("Build #2 / Tests", upstream.triggerLabel(upstream.outputs.single()))
        val downstream = assertNotNull(linked.copy(session = obj("id" to "s2")).runDiscussion(emptyList()))
        assertEquals("Route #1 / Tests · Evaluated", downstream.triggerLabel(downstream.inputs.single()))
        assertEquals("Route #1 / Tests", downstream.workInputLabel(downstream.workInputs.single()))

        val both = child.copy(conditionSources = child.conditionSources + ConditionSource("r", "y", "Docs") +
            ConditionSource("other", "y", "Unrelated"))
        val validation = handoff.copy(humanValidation = true, parents = listOf(child.id))
        val approval = assertNotNull(state.copy(flowState = FlowState(runs = listOf(parent, both, validation))).runDiscussion(emptyList()))
        assertEquals("Route #1 / Tests, Docs", approval.workInputLabel(approval.workInputs.single()))
        assertEquals("Build #2", approval.triggerLabel(approval.inputs.single()))
    }

    @Test
    fun switchProgressUsesHistoricalNameAndSkippedRatherThanWaiting() {
        val leaf = obj("agentId" to "route", "event" to "condition", "conditionId" to "code", "count" to 2)
        val progress = Record(leaf + obj("name" to "Route", "conditionName" to "Code", "skipped" to true))
        val group = obj("op" to "or", "skipped" to true, "children" to listOf(progress)).triggerGroup()
        assertTrue(group.skipped)
        val condition = group.children.single() as TriggerCondition
        assertEquals("Code", condition.conditionName)
        assertTrue(condition.skipped)
        assertEquals(leaf, condition.payload())
        assertFailsWith<IllegalArgumentException> {
            obj("op" to "or", "children" to listOf(Record(leaf - "conditionId"))).triggerGroup()
        }
    }

    @Test
    fun previousContextUsesOnlyDaemonOrderAndPrefersFrozenContributionsInJobsAndForks() {
        val tests = obj("id" to "tests", "agentName" to "Tests", "status" to "failure", "output" to "One failed.")
        val gate = obj("id" to "gate", "agentName" to "Release gate", "status" to "success", "humanValidation" to true,
            "output" to "Copied source and discussion")
        val route = obj("id" to "route", "agentName" to "Route", "status" to "success", "switchNode" to true,
            "output" to "Tests satisfied.")
        val job = obj("id" to "job", "sessionId" to "s3", "anchor" to "work", "parents" to listOf("route"),
            "previousContext" to listOf("tests", "removed", "gate", "route"))
        val snapshot = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(), "queues" to emptyList<Record>(),
            "runs" to listOf(route, gate, tests, obj("id" to "unrelated"), job),
            "contextOutputs" to obj(
                "removed" to obj("agentName" to "Fix", "status" to "success", "output" to "**Fixed.**"),
                "gate" to obj("agentName" to "Release gate", "status" to "success", "humanValidation" to true, "output" to "Checked."),
            )).flowState()
        val attached = state.copy(flowState = snapshot)
        val rows = project(listOf(work, tagged("answer", false, "Blocked.")))
        val discussion = assertNotNull(attached.runDiscussion(rows))
        assertEquals(listOf("One failed.", "**Fixed.**", "Checked.", "Tests satisfied."), discussion.previousContext.map { it.output })
        assertEquals(listOf("failure", "success", "Approved", "Evaluated"), discussion.previousContext.map { it.statusLabel })
        assertEquals(listOf("route"), discussion.inputs.map { it.id })
        assertTrue(discussion.workInputs.isEmpty())
        assertEquals(failure, discussion.results)
        val fork = assertNotNull(attached.copy(session = obj("id" to "fork")).runDiscussion(rows))
        assertFalse(fork.attached)
        assertEquals(discussion.previousContext, fork.previousContext)
        assertTrue(fork.workInputs.isEmpty())
    }

    @Test
    fun emptyContextDoesNotFallBackToLegacyInlineParents() {
        val run = handoff.copy(previousContext = emptyList(), switchNode = true)
        val attached = state.copy(flowState = state.flowState.copy(runs = listOf(tests, review, run)))
        val discussion = assertNotNull(attached.runDiscussion(project(listOf(work))))
        assertTrue(discussion.previousContext.isEmpty())
        assertTrue(discussion.workInputs.isEmpty())
        assertEquals(listOf(review, tests), discussion.inputs)
    }

    @Test
    fun validationUsesFrozenOutputsInOrderAndKeepsTriggerNavigationSeparate() {
        val first = obj("agentName" to "Tests", "output" to "One failed.", "status" to "failure")
        val decision = obj("agentName" to "Release gate", "output" to "Please fix it.", "status" to "failure", "humanValidation" to true)
        val latest = obj("agentName" to "Tests", "output" to "Fixed.", "status" to "success")
        fun attached(vararg outputs: Record): MobileState {
            val job = obj("id" to "gate", "sessionId" to "s3", "humanValidation" to true, "parents" to listOf(review.id),
                "status" to "waiting", "awaitingDecision" to true,
                "validationContext" to obj("task" to "Restore drafts.", "outputs" to outputs.toList()))
            val snapshot = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(),
                "queues" to emptyList<Record>(), "runs" to listOf(job)).flowState()
            return state.copy(flowState = snapshot.copy(runs = snapshot.runs + review.copy(parents = listOf(tests.id)) + tests))
        }
        val output = FlowContextOutput("Tests", "Fixed.", "success")
        val single = assertNotNull(attached(latest).runDiscussion(emptyList()))
        assertEquals(ValidationContext("Restore drafts.", emptyList(), output), single.source.validationContext)
        val history = project(listOf(textRecord("why", "user", "Why?"), textRecord("explain", "assistant", "A fix.")))
        val discussion = assertNotNull(attached(first, decision, latest).runDiscussion(history))
        val context = assertNotNull(discussion.source.validationContext)
        assertEquals(listOf(FlowContextOutput("Tests", "One failed.", "failure"),
            FlowContextOutput("Release gate", "Please fix it.", "failure", humanValidation = true)), context.previous)
        assertEquals("Rejected", context.previous.last().statusLabel)
        assertEquals(output, context.latest)
        assertEquals(review.id, discussion.inputs.single().id)
        assertTrue(discussion.workInputs.isEmpty())
        assertTrue(discussion.results.isEmpty())
        assertEquals(history, discussion.visibleRows(history))

        val decided = discussion.copy(source = discussion.source.copy(status = "failure", awaitingDecision = false,
            decisionText = "Add the year to the date range."))
        val displayed = decided.visibleRows(history)
        assertEquals(history, displayed.dropLast(1))
        val note = assertIs<MessageRow>(displayed.last())
        assertEquals("user", note.record.str("role"))
        assertEquals(decided.source.decisionText, note.text)
        assertEquals(history, decided.visibleRows(history, latest = false))
        assertEquals(history, decided.copy(attached = false).visibleRows(history))
        assertEquals(history, decided.copy(source = decided.source.copy(decisionText = "")).visibleRows(history))
    }

    @Test
    fun legacyValidationUsesItsOwnAttachmentAndKeepsTheOriginalVerdictDistinctFromTheDecision() {
        val validation = handoff.copy(humanValidation = true, sourceName = "Implement", parents = listOf(review.id),
            awaitingDecision = true, status = "waiting", output = "", agentName = "Human validation")
        fun attached(run: FlowRun) = state.copy(flowHumanValidation = true,
            flowState = state.flowState.copy(runs = listOf(tests, review.copy(parents = listOf(tests.id)), run)))
        val ready = attached(validation)
        assertEquals(validation, ready.waitingValidation)
        assertNull(ready.copy(flowHumanValidation = false).waitingValidation)
        assertNull(ready.copy(session = obj("id" to "fork")).waitingValidation)
        assertNull(ready.copy(session = obj("id" to review.sessionId)).waitingValidation)
        assertNull(ready.copy(work = Work.SENDING).waitingValidation)
        val chatting = attached(validation.copy(status = "running")).copy(work = Work.RUNNING, info = obj("flow_message_queue" to true))
        assertNull(chatting.waitingValidation)
        assertFalse(chatting.canQueue)
        val rejected = attached(validation.copy(status = "failure", awaitingDecision = false, output = "Blocked.", canResume = true))
        assertNull(rejected.resumableFlowRun)
        assertNull(rejected.waitingValidation)
        val history = listOf(work, tagged("source", true, "Implemented."), textRecord("why", "user", "Why?"), reply)
        val discussion = assertNotNull(rejected.runDiscussion(project(history)))
        assertNull(discussion.source.validationContext)
        assertEquals("Rejected", discussion.source.statusLabel)
        assertEquals("Implement", discussion.source.sourceName)
        assertEquals("Deliver the fixture.", discussion.request)
        assertEquals(review.id, discussion.inputs.single().id)
        assertEquals(listOf(tests), discussion.workInputs)
        assertEquals(mapOf("source:0" to FlowResult("success", "Implemented.")), discussion.results)
    }

    @Test
    fun lastVisibleActivitySkipsEmptyPlaceholdersAndGroupsLiveSteps() {
        val projection = TimelineProjection()
        assertEquals(-1, projection.update(listOf(work)).lastVisibleActivityIndex())
        val history = listOf(work, obj("role" to "activity", "id" to "saved", "count" to 1), reply)
        val saved = projection.update(history)
        assertEquals("saved", saved[saved.lastVisibleActivityIndex()].key)
        val steps = obj("role" to "assistant", "id" to "steps", "content" to listOf(
            obj("type" to "reasoning", "text" to "Check"), obj("type" to "tool_call", "callId" to "read")))
        val rows = projection.update(history + steps + textRecord("followup", "user", "Try again."))
        val last = assertIs<ActivityRow>(rows[rows.lastVisibleActivityIndex()])
        assertEquals("steps/activity/0", last.key)
        assertEquals(2, last.items.size)
    }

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
    fun interleavedInputsUseDaemonTaskNumbersAndKeepDistinctJobLinks() {
        val a = FlowAgent(id = "drafts", name = "A", input = true)
        val b = FlowAgent(id = "notes", name = "B", input = true)
        val flow = Flow("f", "Delivery", listOf(listOf(a.copy(name = "Renamed"), b)), graph = true)
        fun task(id: String, input: FlowAgent, number: Int, request: String) = obj("id" to id, "flowId" to flow.id,
            "inputId" to input.id, "inputName" to input.name, "taskNumber" to number, "request" to request)
        val snapshot = obj("flows" to listOf(flow.payload()), "queues" to emptyList<Record>(),
            "tasks" to listOf(task("7", a, 1, "Restore draft history"), task("12", b, 1, "Check the release notes"),
                task("18", a, 2, "Save"), task("21", a, 3, "Restore"), task("24", b, 2, "Publish")),
            "runs" to listOf(
                obj("id" to "r1", "flowId" to flow.id, "taskId" to "7", "sessionId" to "draft-session"),
                obj("id" to "r2", "flowId" to flow.id, "taskId" to "12", "sessionId" to "notes-session"))).flowState()
        val index = FlowActivityIndex(snapshot, snapshot.flows.single())
        assertEquals(listOf("B #2 Publish", "A #3 Restore", "A #2 Save", "B #1 Check the release notes", "A #1 Restore draft history"),
            index.tasks.map(index::taskLabel))
        assertEquals(listOf("notes-session", "draft-session"), index.tasks.filter { it.taskNumber == 1L }.map {
            index.byTask.getValue(it.id).single().sessionId
        })
    }

    @Test
    fun taskLabelsUseIdsWhenTheNumberIsMissingOrInvalid() {
        val snapshot = obj("flows" to emptyList<Record>(), "queues" to emptyList<Record>(), "runs" to emptyList<Record>(),
            "tasks" to listOf(obj("id" to "17", "request" to "Legacy"), obj("id" to "22", "taskNumber" to 0, "request" to "Invalid"),
                obj("id" to "25", "inputId" to "retired", "taskNumber" to 6, "request" to "Previous input"),
                obj("id" to "31", "inputName" to "Input", "taskNumber" to 2, "request" to "Single input"),
                obj("id" to "38", "taskNumber" to 1, "request" to "Broadcast"))).flowState()
        val index = FlowActivityIndex(snapshot, Flow())
        assertEquals(listOf("#17 Legacy", "#22 Invalid", "retired #6 Previous input", "Input #2 Single input", "#1 Broadcast"),
            snapshot.tasks.map(index::taskLabel))
    }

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
        assertEquals(listOf("b", "c"), index.byTask.getValue("9").map { it.id })
    }

    @Test
    fun jobsKeepTheirFrozenFlowVersionInListsAndDiscussion() {
        val snapshot = obj("flows" to listOf(obj("id" to "f", "version" to 3, "stages" to emptyList<Record>())),
            "tasks" to emptyList<Record>(), "queues" to emptyList<Record>(),
            "runs" to listOf(
                obj("id" to "a", "flowId" to "f", "agentName" to "Build", "runNumber" to 1),
                obj("id" to "b", "flowId" to "f", "agentName" to "Build", "runNumber" to 2, "flowVersion" to 1,
                    "sessionId" to "s3"))).flowState()
        val flow = snapshot.flows.single()
        assertEquals(3L, flow.version)
        assertFalse("version" in flow.payload())
        val index = FlowActivityIndex(snapshot, flow)
        assertEquals(listOf("#2 · Flow v1", "#1"), index.runs.map { it.numberLabel })
        val discussion = assertNotNull(state.copy(flowState = snapshot).runDiscussion(emptyList()))
        assertEquals("Build #2 · Flow v1", discussion.source.label)
    }

    @Test
    fun onlyPositiveIntegerVersionsAreDisplayed() {
        for (invalid in listOf(null, 0, -1, 1.5, "2")) {
            val snapshot = obj("flows" to listOf(obj("version" to invalid, "stages" to emptyList<Record>())),
                "tasks" to emptyList<Record>(), "queues" to emptyList<Record>(),
                "runs" to listOf(obj("agentName" to "Build", "runNumber" to 2, "flowVersion" to invalid))).flowState()
            assertNull(snapshot.flows.single().version)
            assertEquals("Build #2", snapshot.runs.single().label)
        }
    }

    @Test
    fun jobsUseDaemonFieldsWithoutShowingProtocolNames() {
        val snapshot = obj("flows" to emptyList<Record>(), "queues" to emptyList<Record>(),
            "tasks" to listOf(obj("id" to "1", "status" to "no runs"), obj("id" to "2", "status" to "running")))
        val error = assertFailsWith<IllegalArgumentException> { snapshot.flowState() }
        assertEquals("Missing flow jobs.", error.message)
        val tasks = Record(snapshot + obj("runs" to emptyList<Record>())).flowState().tasks
        assertEquals("no runs", tasks.first().status)
        assertEquals(listOf("No jobs", "Running"), tasks.map { it.statusLabel })
    }

    @Test
    fun olderDaemonsKeepTaskNumbersAsRunLabels() {
        val snapshot = obj("flows" to listOf(Flow().payload()), "tasks" to emptyList<Record>(), "queues" to emptyList<Record>(),
            "runs" to listOf(obj("agentName" to "Build", "taskId" to "9"))).flowState()
        assertNull(snapshot.flows.single().version)
        assertEquals("Build #9", snapshot.runs.single().label)
    }

    @Test
    fun attachedRunUsesConsumedInputsInOrderAndInverseLinks() {
        val discussion = assertNotNull(state.runDiscussion(project(listOf(work, reply))))
        assertTrue(discussion.attached)
        assertFalse(state.canCompose)
        assertEquals("Deliver the fixture.", discussion.request)
        assertEquals(listOf(review, tests), discussion.inputs)
        assertEquals(discussion.inputs, discussion.workInputs)
        assertTrue(discussion.previousContext.isEmpty())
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
