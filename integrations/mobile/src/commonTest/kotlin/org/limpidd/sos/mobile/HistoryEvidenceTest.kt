package org.limpidd.sos.mobile

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.test.runTest
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import kotlin.test.*

class HistoryEvidenceTest {
    @Test
    fun onlyExplicitlySharedScreenshotsAppearInLiveAndCollapsedActivities() {
        val saved = obj("id" to "group", "role" to "activity", "count" to 3,
            "desktopImages" to listOf("first", "second", "", false))
        val collapsed = project(listOf(saved)).single() as ActivityRow
        assertTrue(collapsed.items.isEmpty())
        assertEquals(listOf("first", "second"), collapsed.desktopImages().toList())

        fun result(id: String, meta: Record) = obj("type" to "tool_result", "callId" to id, "metadata" to meta,
            "images" to listOf(obj("id" to "attachment")))
        val live = obj("role" to "tool", "content" to listOf(
            obj("type" to "tool_result", "callId" to "bad", "isError" to true, "metadata" to obj("desktop_image" to "failed")),
            result("inspect", obj("mcp_tool" to "screenshot")), result("share", obj("desktop_image" to "first")),
            result("again", obj("desktop_image" to "first")), result("next", obj("desktop_image" to "second"))))
        val row = project(listOf(live)).single() as ActivityRow
        assertEquals(collapsed.desktopImages(), row.desktopImages())
        assertEquals(listOf("first", "second"), row.copy(summary = saved).desktopImages().toList())
    }

    @Test
    fun liveShellSurvivesSteeringAndBackgroundCompletionHidesOpaqueOutput() {
        fun call(tool: String, id: String) = obj("type" to "tool_call", "toolName" to tool, "callId" to id,
            "arguments" to obj("mainCommand" to "gradle", "status" to "Waiting for CI..."))
        fun result(id: String, meta: Record = emptyRecord) = obj("type" to "tool_result", "callId" to id, "metadata" to meta)
        val user = obj("id" to "u", "role" to "user", "metadata" to obj("mode" to "slop"))
        val calls = obj("id" to "a", "role" to "assistant", "content" to listOf(call("bash", "build"), call("wait", "ci")))
        val active = emptyMap<String, LiveShell>().withShellEvents(listOf(calls))
        val bash = active.getValue("build")
        assertEquals("Running gradle...", bash.label)
        assertEquals("Waiting for CI", active.getValue("ci").label)
        assertFalse(bash.slow)
        assertEquals(listOf("ci"), waitStatuses(emptyList(), active).keys.toList())
        val slow = active + ("build" to bash.copy(slow = true))
        assertEquals(listOf("Running gradle", "Waiting for CI"), waitStatuses(emptyList(), slow).values.toList())
        val steer = textRecord("steer_1", "user", "Change direction")
        val results = obj("id" to "r", "role" to "tool", "content" to listOf(
            result("build", obj("background_job" to "job_1")), result("ci")))
        val more = obj("id" to "b", "role" to "assistant", "content" to listOf(call("read", "read")))
        val pending = active.withShellEvents(listOf(results, more))
        assertEquals("job_1", pending.values.single().job)
        assertEquals(bash.label, pending.values.single().label)
        val opaque = textRecord("background_job_1", "system", "Never display this raw output")
        assertTrue(pending.withShellEvents(listOf(opaque)).isEmpty())
        assertEquals("Background command finished", (project(listOf(opaque)).single() as MessageRow).text)
        val completion = Record(opaque + ("background_result" to obj(
            "callId" to "build", "toolName" to "bash", "arguments" to calls.items("content").first().obj("arguments"),
            "metadata" to obj("background_result" to true, "exit" to 1, "timedOut" to false, "truncated" to false),
            "isError" to false)))
        assertTrue(pending.withShellEvents(listOf(completion)).isEmpty())
        val projection = TimelineProjection()
        val start = listOf(user, calls)
        projection.update(start)
        val rows = projection.update(start + listOf(steer, results, more, completion))
        val activities = rows.filterIsInstance<ActivityRow>()
        assertEquals(listOf("u/activity/0", "steer_1/activity/0"), activities.map { it.key })
        assertEquals("slop", activities.last().mode)
        assertTrue(activities.first().items.all { "result" in it })
        assertEquals("read", activities.last().items.single().str("callId"))
        assertEquals("Background command finished", (rows.last() as MessageRow).text)
    }

    @Test
    fun legacySubsessionsFollowTheirFirstVisibleActivity() {
        val summary = obj("turn" to "u", "items" to listOf(obj("id" to "sub_1")))
        val user = obj("id" to "u", "role" to "user", "subsessions" to summary)
        val activity = obj("id" to "first", "role" to "activity", "count" to 1)
        assertTrue(subsessionGroups(project(listOf(activity))).isEmpty())
        val rows = project(listOf(user, obj("id" to "empty", "role" to "activity", "count" to 0),
            textRecord("progress", "assistant", "Working"), activity, textRecord("answer", "assistant", "Result"),
            obj("id" to "last", "role" to "activity", "count" to 2)))
        assertEquals(mapOf("first" to summary), subsessionGroups(rows))
    }

    @Test
    fun runningChildrenFollowTheTailWhileFinishedChildrenKeepTheirAnchor() {
        val done = obj("id" to "a", "messages" to 2)
        val active = obj("id" to "b", "running" to true, "messages" to 1)
        val nested = obj("id" to "c", "parentId" to "b", "messages" to 2, "duration_ms" to 4000)
        val first = obj("after" to "u/activity/0", "ids" to listOf("a"), "messages" to 2)
        val last = obj("after" to "progress", "ids" to listOf("c", "b"), "messages" to 3, "duration_ms" to 6000, "running" to true)
        val summary = obj("turn" to "u", "items" to listOf(done, nested, active), "drawers" to listOf(first, last))
        val records = listOf(obj("id" to "u", "role" to "user", "subsessions" to summary),
            obj("id" to "u/activity/0", "role" to "activity", "count" to 1), textRecord("progress", "assistant", "Working"))
        val groups = subsessionGroups(project(records))
        assertEquals(listOf(done), groups.getValue("u/activity/0").items("items"))
        assertEquals(listOf(nested, active), groups.getValue("progress:0").items("items"))
        val more = subsessionGroups(project(records + obj("role" to "activity", "id" to "later", "count" to 2)))
        assertEquals(setOf("u/activity/0", "later"), more.keys)
        assertEquals(3, more.getValue("later").int("messages"))
        assertEquals(6000, more.getValue("later").int("duration_ms"))
        assertEquals(groups.getValue("u/activity/0"), more.getValue("u/activity/0"))
        val longTurn = HistoryWindow(records, emptyRecord).append((1..25).map { textRecord("m$it", "assistant", "Update") })
        val retained = subsessionGroups(project(longTurn.records))
        assertEquals(setOf("m25:0"), retained.keys)
        assertEquals(listOf(nested, active), retained.values.single().items("items"))
        assertTrue(subsessionGroups(project(longTurn.records), latest = false).isEmpty())
    }

    @Test
    fun discussionFlowsShareAnchorsWithoutBecomingSubsessionsOrLeakingAcrossPages() {
        val child = obj("id" to "sub_1", "name" to "Inspect")
        val drawer = obj("after" to "a", "ids" to listOf("sub_1"))
        val primary = obj("id" to "job_1", "name" to "Review")
        val nested = obj("id" to "job_2", "name" to "Review", "parentId" to "sub_1")
        fun flow(id: String, status: String, job: Record) = obj("id" to id, "status" to status, "after" to "a",
            "running" to (status == "running"), "nodes" to listOf(obj("id" to "review", "status" to status, "job" to job)))
        val summary = obj("turn" to "u", "items" to listOf(child), "drawers" to listOf(drawer),
            "flows" to listOf(flow("one", "error", primary), flow("two", "cancelled", nested),
                flow("three", "running", obj("id" to "job_3"))))
        val activity = obj("id" to "a", "role" to "activity", "count" to 1, "subsessions" to summary)
        val steer = textRecord("steer_1", "user", "Continue")
        val rows = project(listOf(activity, steer, textRecord("b", "assistant", "Working")))
        assertEquals(listOf(child), subsessionGroups(rows).getValue("a").items("items"))
        val flows = discussionFlows(rows)
        assertEquals("one", flows.getValue("a").single().id)
        assertEquals(primary, flows.getValue("a").single().nodes.getValue("review").job)
        val childFlow = subsessionGroups(rows).getValue("a").flowsFor("sub_1").single()
        assertEquals("two", childFlow.id)
        assertEquals(nested, childFlow.nodes.getValue("review").job)
        assertTrue(childFlow.metrics(0).endsWith("Cancelled"))
        assertEquals("three", flows.getValue("b:0").single().id)
        assertEquals(2, discussionFlows(rows, latest = false).getValue("a").size)
        val history = HistoryWindow(listOf(activity, steer), emptyRecord).append((1..20).map { textRecord("m$it", "assistant", "Update") })
        val retained = project(history.records)
        assertEquals("u", discussionFlows(retained).getValue("m20:0").single().turn)
        assertTrue(discussionFlows(retained, latest = false).isEmpty())
        assertTrue(subsessionGroups(retained).isEmpty())
    }

    @Test
    fun onlyTheDirectCallerSeesItsGraphEvenBeforeTheFirstJobStarts() {
        val child = obj("id" to "sub_4", "name" to "Nested flow test")
        val sibling = obj("id" to "sub_6")
        val deeper = obj("id" to "sub_7", "parentId" to "sub_4")
        val nested = obj("id" to "once_9", "parentId" to "sub_4", "running" to true, "after" to "u",
            "nodes" to listOf(obj("id" to "review", "status" to "waiting")))
        val legacy = obj("id" to "once_10", "after" to "u", "status" to "error", "nodes" to listOf(
            obj("id" to "waiting"), obj("id" to "test", "job" to obj("id" to "job_2", "parentId" to "sub_7"))))
        val summary = obj("turn" to "u", "items" to listOf(deeper, sibling, child), "flows" to listOf(nested, legacy),
            "drawers" to listOf(obj("after" to "u", "ids" to listOf("sub_7", "sub_4", "sub_6"))))
        val rows = project(listOf(obj("role" to "user", "id" to "u", "subsessions" to summary)))
        assertTrue(discussionFlows(rows).isEmpty())
        val group = subsessionGroups(rows).getValue("u")
        assertEquals("once_9", group.flowsFor("sub_4").single().id)
        assertTrue(group.flowsFor("sub_6").isEmpty())
        val deepFlow = group.flowsFor("sub_7").single()
        assertTrue(deepFlow.metrics(0).endsWith("Error"))
        val reader = TimelineProjection()
        reader.update(listOf(textRecord("reply", "assistant", "Done")))
        assertEquals("reply:0", reader.flowTarget(deepFlow))
    }

    @Test
    fun frozenGraphsSplitActivityAtAbsoluteChildOffsetsAcrossFollowUps() {
        fun call(name: String) = obj("role" to "assistant", "id" to name, "content" to listOf(
            obj("type" to "tool_call", "toolName" to name, "callId" to name)))
        fun result(name: String) = obj("role" to "tool", "content" to listOf(obj("type" to "tool_result", "callId" to name)))
        fun summary(turn: String, offset: Int) = obj("turn" to turn, "flows" to listOf(obj("id" to "once_9",
            "parentId" to "sub_4", "afterOffset" to offset, "nodes" to listOf(obj("id" to "test",
                "job" to obj("id" to "job_$turn", "parentId" to "sub_4"))))))
        val first = obj("role" to "user", "id" to "first", "subsessions" to summary("before", 3))
        val current = summary("now", 7).flowsFor("sub_4")
        val start = listOf(first, call("run"), result("run"), call("verify"), textRecord("next", "user", "More"),
            call("again"), result("again"))
        val flows = childFlows(start, "now", "sub_4", current)
        val projection = TimelineProjection(splitAfter = flows.mapNotNull { it.afterOffset }.toSet())
        projection.update(start)
        assertEquals(listOf("first/activity/0", "next/activity/0"), flows.map(projection::flowTarget))
        val rows = projection.update(start + listOf(call("validate"), result("verify")))
        val activities = rows.filterIsInstance<ActivityRow>()
        assertEquals(listOf("run", "verify", "again", "validate"), activities.map { it.items.single().str("toolName") })
        assertTrue("result" in activities[1].items.single())
        assertEquals(listOf("first/activity/0", "next/activity/0"), flows.map(projection::flowTarget))
        assertEquals(listOf("before" to "job_before", "now" to "job_now"), flows.map {
            it.turn to it.nodes.getValue("test").job!!.str("id")
        })
    }

    @Test
    fun flowEndSeparatesVerificationWithoutShowingTheReport() {
        fun call(name: String) = obj("id" to name, "role" to "assistant", "content" to listOf(
            obj("type" to "tool_call", "toolName" to name, "callId" to name)))
        fun result(name: String, stopped: Boolean) = obj("role" to "tool", "content" to listOf(
            obj("type" to "tool_result", "callId" to name, "metadata" to obj("flow_stopped" to stopped))))
        val flow = obj("id" to "once_1", "after" to "u/activity/0", "running" to false)
        val user = obj("role" to "user", "id" to "u", "subsessions" to obj("turn" to "u", "flows" to listOf(flow)))
        val report = textRecord("subsession_reply_flow_end_u_once_1_1", "system", "Model only")
        val history = project(listOf(user, obj("role" to "activity", "id" to "u/activity/0"),
            obj("role" to "activity", "id" to "verify/activity/0")))
        for ((tool, boundary) in listOf("run_flow" to report, "stop_flow" to result("stop_flow", true))) {
            val timeline = TimelineProjection()
            val records = listOf(user, call(tool), boundary)
            assertEquals(2, timeline.update(records).size)
            val live = timeline.update(records + call("verify"))
            assertEquals(history.map { it.key }, live.map { it.key })
            assertEquals(discussionFlows(history), discussionFlows(live))
            assertEquals(listOf(tool, "verify"), live.filterIsInstance<ActivityRow>().map { it.items.single().str("toolName") })
        }
        val unchanged = project(listOf(user, call("stop_flow"), result("stop_flow", false),
            textRecord("subsession_reply_other", "system", "Model only"), call("read"), result("read", true), call("verify")))
        assertEquals(3, unchanged.filterIsInstance<ActivityRow>().single().items.size)
    }

    @Test
    fun outOfOrderResultsUpdateTheRightGroupWithoutChangingEarlierSnapshots() {
        val imported = obj("id" to "past", "role" to "activity", "activities" to listOf(obj("callId" to "old")))
        val calls = (1..200).map { obj("type" to "tool_call", "toolName" to "read", "callId" to "c$it") }
        val start = listOf(imported, textRecord("m", "assistant", "Next group"),
            obj("id" to "live", "role" to "assistant", "content" to calls, "model_call" to obj("duration_ms" to 30)))
        val projection = TimelineProjection()
        val before = projection.update(start).filterIsInstance<ActivityRow>()
        val results = (calls.reversed() + obj("callId" to "old")).map {
            obj("type" to "tool_result", "callId" to it.str("callId"), "output" to it.str("callId"))
        }
        val after = projection.update(start + obj("role" to "tool", "content" to results)).filterIsInstance<ActivityRow>()
        assertEquals(listOf("past", "live/activity/0"), after.map { it.key })
        assertEquals("old", after.first().items.single().obj("result").str("output"))
        assertEquals(30, after.last().summary.obj("model_call").int("duration_ms"))
        assertEquals(calls.map { it.str("callId") }, after.last().items.map { it.obj("result").str("output") })
        assertTrue(before.flatMap { it.items }.none { "result" in it })
        assertTrue("result" !in imported.items("activities").single())
    }

    @Test
    fun incrementalRowsMatchWholePageAtEveryBoundaryAndOnlyReplaceTouchedItems() {
        fun call(id: String) = obj("type" to "tool_call", "toolName" to "read", "callId" to id)
        val records = listOf(
            textRecord("u", "user", "First"),
            obj("id" to "u/activity/0", "role" to "activity", "activities" to listOf(call("old"))),
            textRecord("a", "assistant", "Before"),
            obj("id" to "tools", "role" to "assistant", "content" to listOf(call("one"), call("two")),
                "model_call" to obj("duration_ms" to 45, "output_tokens" to 5)),
            obj("id" to "more", "role" to "assistant", "content" to listOf(call("three")),
                "model_call" to obj("duration_ms" to 35, "output_tokens" to 10)),
            textRecord("a", "assistant", "After"),
            obj("id" to "result", "role" to "tool", "content" to listOf(obj("type" to "tool_result", "callId" to "two"))),
        )
        val projection = TimelineProjection()
        val snapshots = (1..records.size).map { count ->
            val prefix = records.take(count)
            projection.update(prefix).also { assertEquals(project(prefix), it) }
        }
        val previous = snapshots[snapshots.lastIndex - 1]
        val last = snapshots.last()
        assertSame(last, projection.update(records))
        assertSame(previous[1], last[1])
        assertSame(previous.last(), last.last())
        val before = previous[3] as ActivityRow
        val after = last[3] as ActivityRow
        assertEquals(80, after.summary.obj("model_call").int("duration_ms"))
        assertEquals(15, after.summary.obj("model_call").int("output_tokens"))
        assertSame(before.items[0], after.items[0])
        assertTrue("result" !in before.items[1])
        assertTrue("result" in after.items[1])
        assertTrue((snapshots[2].last() as MessageRow).lastPart)
        assertFalse((last[2] as MessageRow).lastPart)
        assertEquals("a:0:fragment-5", last.last().key)
    }

    @Test
    fun projectionDropsOldCallLocationsAfterPurgeTrimAndPageReplacement() {
        val projection = TimelineProjection()
        val user = textRecord("u", "user", "Question")
        val summary = obj("id" to "g", "role" to "activity", "activities" to listOf(obj("callId" to "old")))
        val result = obj("id" to "r", "role" to "tool", "content" to listOf(obj("type" to "tool_result", "callId" to "old")))
        val original = projection.update(listOf(user, summary))
        val purged = listOf(user, Record(summary - "activities"))
        assertEquals(project(purged), projection.update(purged))
        assertEquals(project(purged + result), projection.update(purged + result))
        val trimmed = listOf(result, textRecord("next", "assistant", "Reply"))
        assertEquals(project(trimmed), projection.update(trimmed))
        assertTrue(projection.update(emptyList()).isEmpty())
        assertEquals(original, projection.update(listOf(user, summary)))
        assertTrue("result" !in (original.last() as ActivityRow).items.single())
    }

    @Test
    fun liveBatchIgnoresDuplicateIdsButKeepsAnonymousMessages() {
        val original = textRecord("previous", "user", "Original")
        val new = textRecord("next", "assistant", "Next")
        val anonymous = textRecord("", "assistant", "No id")
        val window = HistoryWindow(listOf(original), emptyRecord)
        assertSame(window, window.append(listOf(original)))
        assertEquals(listOf(original, anonymous, new, anonymous),
            window.append(listOf(original, anonymous, new, new, anonymous)).records)
    }

    @Test
    fun technicalMessagesKeepLiveAnchorsButInvalidateAbsoluteOffsets() {
        val bounds = obj("first" to "u", "last" to "u", "hasNewer" to false, "hasOlder" to true,
            "start" to 20, "end" to 21, "total" to 21)
        val window = HistoryWindow(listOf(textRecord("u", "user", "Question")), bounds)
        val next = window.append(listOf(obj("id" to "call", "role" to "assistant", "content" to listOf(obj("type" to "tool_call")))))
        assertEquals(Record(bounds - setOf("start", "end", "total")), next.page)
        val reply = next.append(listOf(obj("id" to "result", "role" to "tool")))
        assertSame(next.page, reply.page)
        assertEquals("final", reply.append(listOf(textRecord("final", "assistant", "Done"))).page.str("last"))
    }

    @Test
    fun liveTurnProjectionKeepsHistoryAndFragmentKeys() {
        val previous = listOf(textRecord("u1", "user", "First"), textRecord("a1", "assistant", "Reply"))
        val current = listOf(textRecord("u2", "user", "Next"), textRecord("a2", "assistant", "Start"),
            textRecord("a2", "assistant", "End"))
        assertEquals(project(previous + current), project(previous) + project(current, previous.size))
    }

    @Test
    fun markdownCacheReusesAndEvictsTrees() {
        val cache = MarkdownCache()
        val first = cache.parse("**First**")
        assertSame(first, cache.parse("**First**"))
        repeat(16) { cache.parse("Message $it") }
        assertNotSame(first, cache.parse("**First**"))
    }

    @Test
    fun markdownPrefetchRespectsTheCacheBudgetAndKeepsVisibleTrees() = runTest {
        val cache = MarkdownCache()
        val visible = cache.parse("**Visible**")
        val texts = (1..16).map { "## Earlier $it\n\nSome `code`" }
        cache.prefetch(sequenceOf("**Visible**", "x".repeat(16_385)) + texts.asSequence())
        assertSame(visible, cache.parse("**Visible**"))
        val first = cache.parse(texts.first())
        assertSame(first, cache.parse(texts.first()))
        assertEquals(texts.first().length, first.endOffset)
    }

    @Test
    fun blockOnlyParsingPreservesAllRenderedMarkdownBoundaries() {
        val full = MarkdownParser(GFMFlavourDescriptor())
        val cache = MarkdownCache()
        for (text in listOf(
            "## Hello **there**\n\nSome `code` and a [link](https://example.test).\n\n---\n\n> Quoted *text*",
            "Heading\n=======\n\n- first\n- second\n\n```diff\n-old\n+new\n```\n\n    indented",
            "| Name | Detail |\n| --- | --- |\n| One | **Two** |\n\n[ref]: https://example.test",
        )) {
            val expected = full.buildMarkdownTreeFromString(text).children.map { Triple(it.type, it.startOffset, it.endOffset) }
            assertEquals(expected, cache.parse(text).children.map { Triple(it.type, it.startOffset, it.endOffset) })
        }
    }

    @Test
    fun contextAndReasoningMatchComposer() {
        assertEquals("High", reasoningLabel("high"))
        assertEquals("-", contextUsage(emptyRecord).toString())
        assertEquals("- / 100 000 [-]", contextUsage(obj("total_context" to 100000)).toString())
        assertEquals("12 345 / 100 000 [12%]", contextUsage(obj("total_context" to 100000, "last_turn_used_context" to 12345)).toString())
    }

    @Test
    fun waitStatusesFollowEachCallAndLeaveDotsToTheAnimation() {
        fun wait(id: String, status: String) = obj("type" to "tool_call", "toolName" to "wait", "callId" to id,
            "arguments" to obj("status" to status))
        val calls = obj("role" to "assistant", "content" to listOf(wait("a", " Waiting  for CI… "), wait("b", "Checking build...")))
        fun result(id: String, meta: Record = emptyRecord) = obj("role" to "tool", "content" to listOf(
            obj("type" to "tool_result", "callId" to id, "metadata" to meta)))
        val projection = TimelineProjection()
        fun statuses(vararg records: Record): List<Pair<String, String>> {
            val live = emptyMap<String, LiveShell>().withShellEvents(records.toList())
            return waitStatuses(projection.update(records.toList()), live).toList()
        }
        val both = listOf("a" to "Waiting for CI", "b" to "Checking build")
        assertTrue(statuses().isEmpty())
        assertEquals(both, statuses(calls))
        assertEquals(both, waitStatuses(project(listOf(calls))).toList())
        val background = result("a", obj("background_job" to "job_1"))
        assertEquals(both, statuses(calls, background))
        val finished = result("b")
        assertEquals(both.take(1), statuses(calls, background, finished))
        val update = textRecord("progress", "assistant", "A new message")
        assertEquals(both.take(1), statuses(calls, background, finished, update))
        val stopped = textRecord("background_job_1", "system", "Stopped")
        assertTrue(statuses(calls, background, finished, update, stopped).isEmpty())
        assertTrue(statuses(calls, finished, result("a", obj("cancelled" to true)), update).isEmpty())
        assertEquals(both.takeLast(1), statuses(calls, result("a", obj("timedOut" to true))))
        assertEquals("Waiting for process completion", wait("c", "...").waitLabel())
        assertTrue(waitStatuses(listOf(ActivityRow("group", items = listOf(obj("toolName" to "bash", "callId" to "c"))))).isEmpty())
    }

    @Test
    fun restoredWaitsFollowSteeringAndMessagesUntilTheNextTurn() {
        fun wait(id: String) = obj("toolName" to "wait", "callId" to id, "arguments" to obj("status" to id))
        val group = obj("role" to "activity", "id" to "first", "activities" to listOf(wait("restored"), wait("live")))
        val collapsed = obj("role" to "activity", "id" to "second", "count" to 1)
        val details = mapOf("second" to obj("activities" to listOf(wait("loaded"))))
        val records = listOf(textRecord("request", "user", "Go"), group, collapsed, textRecord("steer_1", "user", "Continue"))
        val steered = project(records)
        val restored = waitStatuses(steered, details = details)
        assertEquals(listOf("restored", "live", "loaded"), restored.keys.toList())
        assertNull(steered.activeActivity(restored.isNotEmpty()))
        assertNotNull(steered.activeActivity(hasWaits = false))
        assertNotNull(project(records.dropLast(1)).activeActivity(hasWaits = true))
        val update = records + textRecord("progress", "assistant", "Update")
        assertEquals(restored, waitStatuses(project(update), details = details))
        val shells = mapOf("build" to LiveShell("Running gradle", slow = true), "live" to LiveShell("Waiting for CI", waiting = true))
        assertEquals(listOf("restored", "loaded", "Running gradle", "Waiting for CI"),
            waitStatuses(project(update), shells, details).values.toList())
        val result = obj("role" to "tool", "content" to listOf(obj("type" to "tool_result", "callId" to "loaded")))
        assertFalse("loaded" in waitStatuses(project(update + result), details = details))
        assertTrue(waitStatuses(project(update + textRecord("next", "user", "New turn")), details = details).isEmpty())
    }

    @Test
    fun retryShowsTheDaemonDelayAndLimitWithoutInventingAttempts() {
        val retry = obj("attempt" to 1, "limit" to 3, "seconds" to 30, "error" to "Busy", "reason" to "Overload")
        assertEquals("Busy\nRetry 1/3 · Retrying in 29s", retryStatus(retry, 1))
        assertEquals("Busy\nRetry 1/3 · Reconnecting…", retryStatus(retry, 30))
        assertEquals("Offline\nRetry 2 · Reconnecting…", retryStatus(obj("attempt" to 2, "reason" to "Offline"), 0))
        assertEquals("Retry 2 · Reconnecting…", retryStatus(obj("attempt" to 2), 0))
        assertEquals("", retryStatus(obj("attempt" to 0, "limit" to 10), 0))
    }

    @Test
    fun activityRateUsesTheCompactUnit() {
        assertEquals("50.0 tok/s", throughput(obj("output_tokens" to 100, "duration_ms" to 2000)))
        assertEquals("", throughput(obj("output_tokens" to 100, "duration_ms" to 0)))
    }

    @Test
    fun activitySeparatesShellExitFromExecutionStatus() {
        val vote = obj("decision" to "ai_accepted", "confidence" to 0.975)
        fun result(meta: Record) = obj("result" to obj("isError" to true, "metadata" to meta))
        val title = toolTitle("bash", result(obj("exit" to 1)), obj("mainCommand" to "git"), listOf(vote, vote))
        assertEquals("bash • AI 97.5% • Completed", title.prefix.text)
        val success = Color(0xFF05B07D)
        val failure = Color(0xFFF51D53)
        assertEquals(listOf(success, success), title.prefix.spanStyles.map { it.item.color })
        assertEquals(" • git", title.label)
        assertEquals(1, title.exit)
        val timeout = toolTitle("wait", result(obj("exit" to 1, "timedOut" to true)), emptyRecord, emptyList())
        assertEquals("wait · Failed", timeout.prefix.text)
        assertNull(timeout.exit)
        assertEquals(failure, timeout.prefix.spanStyles.single().item.color)
        for (decision in listOf("yes", "always", "manually_approved", "ai_accepted", "no", "ai_refused")) {
            val voteTitle = toolTitle("read", result(emptyRecord), emptyRecord, listOf(obj("decision" to decision)))
            val expected = if (decision == "no" || decision == "ai_refused") failure else success
            assertEquals(listOf(expected, failure), voteTitle.prefix.spanStyles.map { it.item.color }, decision)
        }
        assertEquals("bash · Not run", toolTitle("bash", result(obj("cancelled" to true)), emptyRecord, emptyList()).prefix.text)
        assertEquals("read", toolTitle("read", obj("result" to obj("isError" to false)), emptyRecord, emptyList()).prefix.text)
    }

    @Test
    fun editDrawersShareOneCallThroughPermissionAndReattachment() {
        val files = listOf(obj("filePath" to "old", "movePath" to "new", "type" to "move"),
            obj("filePath" to "file", "type" to "update"))
        val args = obj("files" to files, "filePaths" to listOf("new", "file"), "edits" to "Do not display or interpret")
        val call = obj("type" to "tool_call", "toolName" to "edit", "callId" to "e", "arguments" to args)
        val pending = project(listOf(obj("role" to "assistant", "content" to listOf(call)))).single() as ActivityRow
        val item = pending.items.single()
        val drawers = editFiles(item.obj("arguments"))
        assertEquals(listOf("new", "file"), drawers.map { it.label })
        assertEquals("move · old → new", drawers.first().description)
        assertEquals("edit · Pending", toolTitle("edit", item, args, emptyList(), drawers.first()).prefix.text)
        val permission = obj("decision" to "yes")
        val summary = obj("id" to "g", "role" to "activity", "count" to 1, "activities" to listOf(
            obj("activityIndex" to 0, "toolName" to "edit", "callId" to "e", "arguments" to args)))
        val patch = "@@ -1 +1 @@\n-before\n+after"
        val meta = obj("files" to listOf(files.first(), obj("filePath" to "/repo/file", "relativePath" to "file",
            "type" to "update", "patch" to patch)), "permissions" to listOf(permission))
        val result = obj("type" to "tool_result", "callId" to "e", "metadata" to meta)
        val attached = project(listOf(summary, obj("role" to "tool", "content" to listOf(result)))).single() as ActivityRow
        val completed = attached.items.single()
        assertEquals(0, completed.int("activityIndex"))
        val changes = editFiles(args, completed.obj("result").obj("metadata"))
        assertEquals(listOf("", patch), changes.map { it.patch })
        assertEquals(listOf(" · new", " · file"), changes.map {
            val title = toolTitle("edit", completed, args, meta.items("permissions"), it)
            assertEquals("edit • Human • Completed", title.prefix.text)
            title.label
        })
    }

    @Test
    fun failedEditShowsRecordedPathsWithoutInterpretingArgumentsAsDiffs() {
        val args = obj("edits" to "opaque", "files" to listOf(obj("type" to "delete", "filePath" to "x", "patch" to "fake")))
        val failed = obj("result" to obj("isError" to true, "output" to "Version conflict"))
        val file = editFiles(args).single()
        assertEquals(EditFile("x", "delete · x", ""), file)
        val refusal = obj("proposedFiles" to listOf(obj("filePath" to "x", "type" to "delete", "patch" to "-removed")))
        assertEquals(file, editFiles(args, refusal).single())
        assertEquals(file.copy(patch = "-removed"), editFiles(args, refusal, proposed = true).single())
        assertEquals("edit • Human Refused • Failed", toolTitle("edit", failed, args, listOf(obj("decision" to "no")), file).prefix.text)
        assertTrue(editFiles(obj("edits" to "malformed")).isEmpty())
        assertFalse(obj("oldString" to "a", "newString" to "b").isBatchEdit())
        assertEquals("legacy", editFiles(obj("filePaths" to listOf("legacy"))).single().label)
    }

    @Test
    fun rangedReadsExpandAndGrepKeepsVersionLikeSourceText() {
        val args = obj("ranges" to listOf(listOf(2, 3), listOf(9, 9)))
        val display = obj("sections" to listOf(obj("lineStart" to 2, "lineEnd" to 3, "text" to "two\nthree"),
            obj("lineStart" to 9, "lineEnd" to 9, "text" to "nine")))
        assertTrue(rangedRead(args, emptyRecord))
        assertTrue(rangedRead(obj("ranges" to emptyList<Record>()), emptyRecord))
        assertTrue(rangedRead(emptyRecord, obj("metadata" to obj("display" to display))))
        assertFalse(rangedRead(emptyRecord, obj("metadata" to obj("display" to obj("text" to "one")))))
        assertFalse(rangedRead(args, obj("isError" to true)))
        val header = "[some #file#0123456789ABCDEF0123456789ABCDEF]"
        val hit = "  Line 7: $header"
        assertEquals("some #file:\n$hit\nlegacy:\n", grepOutput("$header\n$hit\nlegacy:\n"))
    }

    @Test
    fun outlineUsesTheSameReadTitleForLiveAndLazyRecordsWithoutSyntaxSpans() {
        val args = obj("filePath" to "app.py", "outline" to true)
        val text = "3-40  class App\n  16-21  def open(self)\nOutline truncated. Read source with offset=22."
        val display = obj("type" to "file", "path" to "app.py", "outline" to true, "text" to text)
        val full = obj("result" to obj("isError" to false, "metadata" to obj("display" to display)))
        val brief = obj("activityIndex" to 0, "result" to obj("isError" to false))
        for (item in listOf(full, brief)) {
            val title = toolTitle("read", item, args, emptyList())
            assertEquals("read · Outline · app.py", title.prefix.text + title.label)
        }
        val plain = codeLine(text, diff = false, plain = true)
        assertEquals(text, plain.text)
        assertEquals(0, plain.spanStyles.size)
        val grep = toolTitle("grep", brief, obj("pattern" to "open", "structural" to "call"), emptyList())
        assertEquals(" • open", grep.label)
    }

    @Test
    fun activityMarkersCombineHistoryFlagsAndLiveEntriesWithoutDuplicates() {
        val summary = obj("kinds" to listOf("tools", "read"))
        val items = listOf(obj("toolName" to "read"), obj("kind" to "reasoning"), obj("toolName" to "skill"),
            obj("toolName" to "bash", "permissions" to listOf(obj("decision" to "ai_refused"))))
        assertEquals(setOf("tools", "read"), activityKinds(summary, emptyList()))
        assertEquals(setOf("tools", "read", "reasoning", "skill", "refused"), activityKinds(summary, items))
        val script = obj("toolName" to "bash", "skill_script" to "check-api")
        assertEquals(setOf("skill"), activityKinds(emptyRecord, listOf(script)))
    }

    @Test
    fun memoryActivityHasOneMarkerForLiveCallsAndCollapsedHistory() {
        val names = listOf("memory_read", "memory_save", "memory_update", "memory_delete",
            "crewmate_memory", "dive_memory")
        val live = obj("role" to "assistant", "content" to names.map {
            obj("type" to "tool_call", "toolName" to it, "callId" to it)
        })
        val row = project(listOf(live)).single() as ActivityRow
        val saved = obj("role" to "activity", "count" to names.size, "kinds" to listOf("memory"))
        val collapsed = project(listOf(saved)).single() as ActivityRow
        assertEquals(setOf("memory"), activityKinds(collapsed.summary, collapsed.items))
        assertEquals(setOf("memory"), activityKinds(row.summary, row.items))
        assertEquals(setOf("memory"), activityKinds(saved, row.items))
        val legacy = obj("count" to names.size, "kinds" to listOf("tools"))
        assertEquals(setOf("memory"), activityKinds(legacy, row.items))
        assertEquals(setOf("tools", "memory"), activityKinds(legacy, row.items.take(1)))
        val ordinary = listOf(obj("toolName" to "memory_list"), obj("toolName" to "crewmate_note"), obj("toolName" to "read"))
        assertEquals(setOf("tools", "read"), activityKinds(emptyRecord, ordinary))
        assertEquals(setOf("tools", "read", "memory"), activityKinds(emptyRecord, ordinary + row.items))
    }

    @Test
    fun successiveMemoryUpdatesKeepThePatchOfEachCall() {
        val patches = listOf("-Retry once.\n+Retry twice.", "-Retry twice.\n+Do not retry.").map {
            "--- Test policy\n+++ Test policy\n@@ -1,2 +1,2 @@\n Run unit tests.\n$it"
        }
        val calls = obj("role" to "assistant", "content" to patches.indices.map {
            obj("type" to "tool_call", "toolName" to "memory_update", "callId" to "call$it",
                "arguments" to obj("id" to "same", "title" to "Test policy"))
        })
        val results = obj("role" to "tool", "content" to patches.mapIndexed { index, patch ->
            obj("type" to "tool_result", "callId" to "call$index", "isError" to false, "metadata" to
                obj("memory_diffs" to listOf(obj("title" to "Test policy", "diff" to patch))))
        }.reversed())
        val row = project(listOf(calls, results)).single() as ActivityRow
        assertEquals(patches, row.items.map {
            val tool = it.str("toolName")
            val title = toolTitle(tool, it, it.obj("arguments"), emptyList())
            assertEquals("memory_update · Completed", title.prefix.text + title.label)
            memoryDiffs(tool, it.obj("result")).single()
        })
    }

    @Test
    fun onlySuccessfulMemoryUpdatesShowRecordedFieldDiffs() {
        val note = "@@ -1 +1 @@\n-Keep replies short.\n+Use one sentence."
        val summary = "@@ -1 +1 @@\n-Style\n+Concise style"
        val fields = listOf(obj("title" to "Summary", "diff" to summary), obj("title" to "Style", "diff" to note))
        val metadata = obj("memory_diffs" to fields)
        val result = obj("metadata" to metadata)
        assertEquals(listOf(summary, note), memoryDiffs("memory_update", result))
        for (tool in listOf("crewmate_memory", "dive_memory", "navigator_memory", "voyage_memory")) {
            val recorded = obj("metadata" to obj("memory_diffs" to fields.takeLast(1)))
            assertEquals(listOf(note), memoryDiffs(tool, recorded))
        }
        for (tool in listOf("memory_read", "memory_save", "memory_delete", "mcp_memory_update", "edit")) {
            assertTrue(memoryDiffs(tool, result).isEmpty())
        }
        assertTrue(memoryDiffs("memory_update", obj("isError" to true, "metadata" to metadata)).isEmpty())
        assertTrue(memoryDiffs("memory_update", obj("output" to note)).isEmpty())
    }

    @Test
    fun malformedMemoryFieldsDoNotReplaceOrdinaryDetails() {
        val patch = "@@ -1 +1 @@\n-old\n+new"
        val invalid = listOf(obj("diff" to patch), obj("title" to 42, "diff" to patch),
            obj("title" to " \t", "diff" to patch), obj("title" to "Test policy", "diff" to 42),
            obj("title" to "Test policy", "diff" to "--- Test policy\n+++ Test policy\nnot a patch"),
            obj("title" to "Test policy", "diff" to "prefix $patch"),
            obj("title" to "Test policy", "diff" to "@@ -1 +1, @@\n-old\n+new"))
        fun result(fields: List<Record>) = obj("metadata" to obj("diff" to patch, "memory_diffs" to fields))
        assertTrue(memoryDiffs("memory_update", result(invalid)).isEmpty())
        val valid = obj("title" to "Test policy", "diff" to patch)
        assertEquals(listOf(patch), memoryDiffs("memory_update", result(invalid + valid)))
    }

    @Test
    fun legacyMemoryActivityKeepsRecordedNamesAndArguments() {
        val text = "Navigator, voyage and navigator_memory are part of the note."
        val names = listOf("navigator_memory", "voyage_memory")
        val saved = obj("role" to "activity", "count" to names.size, "kinds" to listOf("tools"),
            "activities" to names.map {
                obj("kind" to "tool", "toolName" to it, "callId" to it, "arguments" to obj("text" to text))
            })
        val row = project(listOf(saved)).single() as ActivityRow
        assertEquals(setOf("memory"), activityKinds(row.summary, row.items))
        assertEquals(names, row.items.map { it.str("toolName") })
        assertTrue(row.items.all { it.obj("arguments").str("text") == text })
        val external = obj("toolName" to "mcp_navigator_memory", "mcp_tool" to "navigator_memory")
        assertEquals(setOf("tools"), activityKinds(emptyRecord, listOf(external)))
    }

    @Test
    fun compactionReplacesItsStartMarkerAndKeepsTheSurroundingActivityIndent() {
        val projection = TimelineProjection()
        fun activity(id: String) = obj("id" to id, "role" to "assistant", "content" to listOf(obj("type" to "reasoning", "text" to id)))
        val user = obj("id" to "u", "role" to "user", "metadata" to obj("mode" to "slop"), "content" to emptyList<Record>())
        val start = listOf(user, activity("before"), textRecord("compaction-status-1", "system", "started"))
        val pending = projection.update(start)
        assertTrue(pending.last().compactionStarted)
        val summary = obj("id" to "summary", "role" to "assistant", "compaction" to obj("source" to 2),
            "content" to listOf(obj("type" to "text", "text" to "Saved **context**")))
        val rows = projection.update(start + summary + activity("after"))
        assertEquals(project(start.take(2) + summary + activity("after")), rows)
        assertEquals(4, rows.size)
        assertIs<ActivityRow>(rows[1])
        assertEquals("Saved **context**", assertIs<MessageRow>(rows[2]).text)
        assertIs<ActivityRow>(rows[3])
        assertTrue(rows.all { it.mode == "slop" })
        assertTrue(pending.last().compactionStarted)
        val failed = project(start + textRecord("compaction-status-2", "system", "failed\nProvider unavailable"))
        assertFalse(failed.last().compactionStarted)
        assertEquals("failed\nProvider unavailable", assertIs<MessageRow>(failed.last()).text)
        assertEquals(pending.size, failed.size)
    }

    @Test
    fun liveWindowCountsImageOnlyMessagesAndAssistantFragmentsOnce() {
        val imageOnly = obj("id" to "image", "role" to "user", "content" to emptyList<Record>())
        val firstText = textRecord("answer", "assistant", "Before the tool")
        val lastText = textRecord("answer", "assistant", "After the tool")
        val start = listOf(imageOnly, firstText, lastText) + (1..18).map { textRecord("m$it", "user", "Record $it") }
        val page = obj("first" to "image", "last" to "m18", "total" to 21)
        val compaction = obj("id" to "checkpoint", "role" to "assistant", "content" to firstText.items("content"), "compaction" to obj("source" to 3))
        val before = HistoryWindow(start, page).append(listOf(compaction))
        assertEquals("image", before.page.str("first"))
        assertFalse(before.page.flag("hasOlder"))
        val after = before.append(listOf(textRecord("latest", "user", "Latest")))
        assertEquals("answer", after.page.str("first"))
        assertEquals("latest", after.page.str("last"))
        assertTrue(after.page.flag("hasOlder"))
        assertNull(after.page.int("total"))
        assertEquals(start.drop(1) + compaction, after.records.dropLast(1))
    }

    @Test
    fun projectedTextKeepsTheSameKeysAsLiveTextAndHandlesLegacyFragments() {
        val opening = obj("type" to "text", "text" to "Opening")
        val closing = obj("type" to "text", "text" to "Closing")
        val call = obj("type" to "tool_call", "toolName" to "read", "callId" to "c1")
        val live = obj("id" to "a1", "role" to "assistant", "content" to listOf(opening, call, closing))
        val split = listOf(
            obj("id" to "a1", "role" to "assistant", "content" to listOf(opening), "textPart" to 0),
            obj("id" to "a1/activity/1", "role" to "activity", "content" to emptyList<Record>()),
            obj("id" to "a1", "role" to "assistant", "content" to listOf(closing), "textPart" to 2),
        )
        assertEquals(project(listOf(live)).map { it.key }, project(split).map { it.key })
        val legacy = project(split.map { Record(it - "textPart") }).filterIsInstance<MessageRow>()
        assertEquals(2, legacy.map { it.key }.distinct().size)
        assertFalse(legacy.first().lastPart)
        assertTrue(legacy.last().lastPart)
    }

    @Test
    fun frozenReviewUsesOnlyTheSavedPrefixAndDoesNotBorrowLiveStatus() {
        val question = textRecord("q1", "user", "Question about version one")
        val marker = textRecord("review-integrated-review1", "system", "Incorporated")
        val later = textRecord("q2", "user", "Question about version two")
        val branch = SideThread(obj("id" to "review1", "review" to true, "status" to "running", "error" to "Live error"),
            listOf(question, marker, later), retry = obj("attempt" to 2))
        val step = obj("review_branch" to "review1", "review_end" to marker.str("id"))
        val archived = assertNotNull(branch.frozenReview(step))
        assertEquals(listOf(question, marker), archived.messages)
        assertEquals("archived", archived.branch.str("status"))
        assertTrue(archived.branch.str("error").isEmpty())
        assertTrue(archived.retry.isEmpty())
        assertNull(branch.frozenReview(Record(step - "review_end")))
        assertNull(branch.frozenReview(obj("review_branch" to "review1", "review_end" to "missing")))
        assertNull(branch.frozenReview(obj("review_branch" to "other", "review_end" to marker.str("id"))))
    }
}
