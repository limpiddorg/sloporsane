package org.limpidd.sos.mobile

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.test.*

class MobileDaemonTest {
    @Test
    fun waitSteeringRequiresTheOriginalSenderAndMode() = runBlocking {
        val directory = System.getenv("SOS_MOBILE_LIVE_ROOT")
        assumeTrue("Run tests/verify_daemon.py for the isolated daemon fixture", directory != null)
        val root = Path.of(requireNotNull(directory))
        val url = requireNotNull(System.getenv("SOS_MOBILE_LIVE_URL"))
        val providerUrl = requireNotNull(System.getenv("SOS_MOBILE_LIVE_PROVIDER"))
        val token = root.resolve("token").toFile().readText().trim()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            withContext(dispatcher) {
                val storage = MemoryStorage()
                val http = daemonHttpClient()
                var dials = 0
                var trace: MutableList<Record>? = null
                val controller = MobileController(storage, http, dispatcher) { endpoint, credential ->
                    val wire = openWire(http, endpoint, credential)
                    dials++
                    object : WireConnection by wire {
                        override suspend fun receive() = wire.receive().also { trace?.add(it) }
                    }
                }
                fun current() = controller.state.value
                suspend fun await(phase: String, matches: (MobileState) -> Boolean): MobileState = try {
                    withTimeout(12_000) {
                        controller.state.first { check(it.failure.isEmpty()) { "$phase: ${it.failure}" }; matches(it) }
                    }
                } catch (_: TimeoutCancellationException) {
                    fail("$phase timed out: events=${trace?.map { it.kind }}, queue=${current().queueId}")
                }
                val started = root.resolve("workspace/wait-started")
                val release = root.resolve("workspace/wait-release")
                suspend fun startWait(): MobileState {
                    controller.freshSession()
                    controller.awaitMode("slop")
                    Files.deleteIfExists(started)
                    Files.deleteIfExists(release)
                    controller.editDraft("Exercise wait steering")
                    controller.submit()
                    val initial = await("wait permission") { it.permission.isNotEmpty() }
                    assertEquals("wait", initial.permission.str("tool"))
                    controller.replyPermission(initial.permission.str("permissionId"), "always").join()
                    withTimeout(5_000) { while (!Files.exists(started)) delay(25) }
                    return initial
                }
                suspend fun requireSeparateApproval(initial: MobileState) {
                    val next = await("separate approval") { it.permission.isNotEmpty() }
                    assertNotEquals(initial.permission.str("permissionId"), next.permission.str("permissionId"))
                    assertEquals("wait", next.permission.str("tool"))
                    controller.cancel().join()
                    withTimeout(5_000) { controller.state.first { !it.busy } }
                    controller.clearError()
                }
                suspend fun reconnectAndReopen(initial: MobileState) {
                    // Expire the per-connection send reservation before changing transports.
                    delay(10_100)
                    val before = dials
                    Files.createFile(root.resolve("drop-connection"))
                    val restored = await("restore during wait") { dials > before && it.sessionReady && it.busy }
                    assertEquals(initial.sessionId, restored.sessionId)
                    assertEquals(initial.turnRequestId, restored.turnRequestId)
                    assertEquals(initial.mode, restored.mode)
                    controller.freshSession()
                    controller.attach(initial.sessionId)
                    assertEquals(initial.turnRequestId, current().turnRequestId)
                }
                suspend fun blockedParent() {
                    controller.freshSession()
                    controller.awaitMode("slop")
                    controller.editDraft("Exercise blocked parent")
                    controller.submit()
                    val initial = await("blocked parent") { state ->
                        if (!state.busy || state.permission.str("tool") != "write") return@await false
                        val rows = project(state.records)
                        val child = subsessionGroups(rows).values.singleOrNull()?.items("items")?.singleOrNull()
                        child != null && child.str("name") == "Writer" && child.flag("running") &&
                            rows.filterIsInstance<ActivityRow>().any { row ->
                                row.items.any { it.str("toolName") == "create_subsession" && "result" in it }
                            }
                    }
                    reconnectAndReopen(initial)
                    assertEquals(initial.permission.str("permissionId"), current().permission.str("permissionId"))
                    val events = mutableListOf<Record>()
                    trace = events
                    controller.editDraft("Stop the blocked writer")
                    controller.submit()
                    val finished = await("stop blocked child") { !it.busy }
                    trace = null
                    assertNull(finished.pending)
                    assertFalse(Files.exists(root.resolve("workspace/blocked.txt")))
                    assertTrue(events.any { it.kind == "permission.dismissed" })
                    assertFalse("continued" in events.single { it.kind == "execution.completed" })
                    val steer = finished.records.single { it.text() == "Stop the blocked writer" }
                    assertTrue(steer.str("id").startsWith("steer_"))
                    val rows = project(finished.records)
                    assertEquals(1, rows.count { it.startsTurn })
                    val next = rows[rows.indexOfFirst { it.key == steer.str("id") } + 1] as ActivityRow
                    assertEquals("stop_subsession", next.items.single().str("toolName"))
                }
                suspend fun waitSteering(drop: Boolean) {
                    val initial = startWait()
                    if (drop) reconnectAndReopen(initial)
                    val events = mutableListOf<Record>()
                    trace = events
                    controller.editDraft("Intervene during wait")
                    controller.submit()
                    try {
                        await("steering (drop=$drop)") { state -> state.records.any { it.text() == "Received while waiting." } }
                        assertNull(current().pending)
                        val rows = project(current().records)
                        assertEquals(1, rows.count { it.startsTurn })
                        val steer = rows.indexOfFirst { it.key.startsWith("steer_") }
                        assertTrue(steer > 0 && rows[steer + 1] is ActivityRow)
                        assertEquals(initial.turnRequestId, current().turnRequestId)
                        assertTrue(current().busy)
                    } finally {
                        Files.createFile(release)
                    }
                    await("wait completion") { !it.busy }
                    trace = null
                    val messages = events.flatMap { it.items("messages") }
                    val provisional = messages.flatMap { it.items("content") }.single { it.obj("metadata").str("background_job").isNotEmpty() }
                    val job = provisional.obj("metadata").str("background_job")
                    val steer = messages.single { it.str("role") == "user" }
                    assertTrue(steer.str("id").startsWith("steer_"))
                    assertEquals("Intervene during wait", steer.text())
                    val result = messages.single { it.obj("background_result").isNotEmpty() }
                    assertEquals("background_$job", result.str("id"))
                    assertTrue(result.obj("background_result").obj("metadata").flag("background_result"))
                    assertEquals(0, result.obj("background_result").obj("metadata").int("exit"))
                    assertContains(result.text(), "finished")
                    val order = events.mapNotNull { event -> when {
                        event.kind == "message.queued" -> "accepted"
                        event.items("messages").any { provisional in it.items("content") } -> "background"
                        event.kind == "message.queue_changed" && "queued" !in event -> "clear"
                        steer in event.items("messages") -> "steer"
                        result in event.items("messages") -> "result"
                        event.kind == "execution.completed" -> "complete"
                        else -> null
                    } }
                    assertEquals(listOf("accepted", "background", "clear", "steer", "result", "complete"), order)
                    assertEquals(listOf("started"), Files.readAllLines(started))
                    if (drop) {
                        // Resuming steering did not transfer Always yes to the new socket.
                        controller.editDraft("Exercise wait steering again")
                        controller.submit()
                        requireSeparateApproval(initial)
                        assertEquals(listOf("started"), Files.readAllLines(started))
                    }
                }
                suspend fun isolatedWait(otherClient: Boolean) {
                    val initial = startWait()
                    val sender = if (otherClient) {
                        delay(10_100)
                        MobileController(storage, dispatcher = dispatcher).also { client ->
                            client.start()
                            withTimeout(12_000) { client.state.first { it.sessionReady && it.sessionId == initial.sessionId } }
                        }
                    } else controller.also { it.awaitMode("sane") }
                    try {
                        // Repeat the exact command: the other client must get its own approval,
                        // and the same client in Sane cannot use the original Slop authorization.
                        val events = mutableListOf<Record>()
                        trace = events
                        sender.editDraft("Exercise wait steering again")
                        sender.submit()
                        val revision = await("ineligible queue") { it.queueId.isNotBlank() }.queueId
                        delay(500)
                        assertEquals(revision, current().queueId)
                        Files.createFile(release)
                        if (otherClient) requireSeparateApproval(initial)
                        else await("Sane follow-up") { !it.busy }
                        val completed = events.first { it.kind == "execution.completed" }
                        assertEquals(revision, completed.str("continued"))
                        assertEquals(!otherClient, "steeringToken" in completed)
                        val messages = events.flatMap { it.items("messages") }
                        assertFalse(messages.any { it.str("id").startsWith("steer_") })
                        assertFalse(messages.flatMap { it.items("content") }.any { "background_job" in it.obj("metadata") })
                        assertEquals(listOf("started"), Files.readAllLines(started))
                    } finally {
                        trace = null
                        if (otherClient) {
                            sender.disconnect().join()
                            sender.close()
                        }
                    }
                }
                try {
                    controller.connect("Fixture", url, token)
                    await("connect") { it.connected }
                    val provider = controller.ask("provider.create", "name" to "Wait fixture", "base_url" to providerUrl)
                    controller.ask("provider.select", "provider" to provider.str("created_provider"))
                    waitSteering(drop = false)
                    isolatedWait(otherClient = false)
                    isolatedWait(otherClient = true)
                    waitSteering(drop = true)
                    blockedParent()
                } finally {
                    controller.disconnect().join()
                    controller.close()
                }
            }
        }
    }

    @Test
    fun exercisesHistoryAndBothImplementationPaces() = runBlocking {
        val directory = System.getenv("SOS_MOBILE_LIVE_ROOT")
        assumeTrue("Run tests/verify_daemon.py for the isolated daemon fixture", directory != null)
        val root = Path.of(requireNotNull(directory))
        val url = requireNotNull(System.getenv("SOS_MOBILE_LIVE_URL"))
        val redirectUrl = requireNotNull(System.getenv("SOS_MOBILE_LIVE_REDIRECT"))
        val providerUrl = requireNotNull(System.getenv("SOS_MOBILE_LIVE_PROVIDER"))
        val token = root.resolve("token").toFile().readText().trim()
        daemonHttpClient().use { client ->
            suspend fun rejected(endpoint: String, credential: String, expected: String) {
                val failure = assertFailsWith<ConnectionFailure> { openWire(client, endpoint, credential).close(false) }
                assertFalse(failure.retryable)
                assertContains(failure.message.orEmpty(), expected)
            }
            rejected(url.replace("localhost", "127.0.0.1"), token, "TLS")
            val invalidToken = (if (token.first() == '0') "1" else "0") + token.drop(1)
            rejected(url, invalidToken, "rejected the bearer token")
            rejected(redirectUrl, token, "redirected")
        }
        val first = root.resolve("workspace/first.txt")
        val second = root.resolve("workspace/second.txt")
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            withContext(dispatcher) {
                val storage = object : MobileStorage {
                    var profile: String? = null
                    var secret: String? = null
                    override fun preferences() = profile
                    override fun savePreferences(value: String) { profile = value }
                    override fun token(endpoint: String) = secret
                    override fun saveToken(endpoint: String, token: String?) { secret = token }
                }
                val http = daemonHttpClient()
                var dials = 0
                val controller = MobileController(storage, http, dispatcher) { endpoint, credential ->
                    openWire(http, endpoint, credential).also { dials++ }
                }
                fun current() = controller.state.value
                suspend fun await(phase: String, matches: (MobileState) -> Boolean): MobileState = try {
                    withTimeout(12_000) {
                        controller.state.first { check(it.failure.isEmpty()) { "$phase: ${it.failure}" }; matches(it) }
                    }
                } catch (_: TimeoutCancellationException) {
                    val s = current()
                    fail("$phase timed out: work=${s.work}, historyBusy=${s.historyBusy}, run=${s.implementation.str("status")}, " +
                        "error=${s.implementation.str("error")}, step=${s.implementation.int("work_step")}, " +
                        "permission=${s.permission.str("tool")}, completed=${s.implementation.items("steps").map { it.obj("whole").flag("complete") }}")
                }
                suspend fun turn(prompt: String) {
                    controller.editDraft(prompt)
                    controller.submit()
                    await(prompt) { s -> !s.busy && s.records.any { it.str("role") == "user" && it.text() == prompt } }
                }
                fun built(s: MobileState, index: Int) = s.implementation.items("steps").getOrNull(index)?.obj("whole")?.flag("complete") == true
                fun validationFields(step: Int, substep: Int) = arrayOf("step" to step, "substep" to substep, "revision" to (current().implementation.long("revision") ?: 0L))
                fun diff(s: MobileState, step: Int) = s.implementation.items("steps")[step].obj("whole").items("diffs").single()
                try {
                    controller.connect("Fixture", url, token)
                    await("connect") { it.connected }
                    val provider = controller.ask("provider.create", "name" to "Fixture", "base_url" to providerUrl)
                    controller.ask("provider.select", "provider" to provider.str("created_provider"))
                    turn("Delete this conversation while offline")
                    val deleted = current().sessionId
                    controller.editDraft("Only for the deleted conversation")
                    val peer = openWire(http, url, token)
                    try {
                        withTimeout(5_000) {
                            assertEquals("daemon.ready", peer.receive().kind)
                            peer.send(obj("type" to "session.list", "requestId" to "watch", "watch" to true))
                            val listed = peer.receive()
                            assertEquals("session.listed", listed.kind)
                            assertTrue(deleted in listed.obj("activity"))
                            controller.disconnect().join()
                            // Local socket closure doesn't acknowledge detachment on the daemon.
                            do {
                                val update = peer.receive()
                                assertEquals("sessions.changed", update.kind)
                            } while (deleted in update.obj("activity"))
                            peer.send(obj("type" to "session.delete", "sessionId" to deleted, "requestId" to "delete", "stopRunning" to true))
                            var reply = peer.receive()
                            while (reply.kind == "sessions.changed") reply = peer.receive()
                            assertEquals("session.deleted", reply.kind, reply.str("error"))
                            assertEquals(deleted, reply.str("sessionId"))
                        }
                    } finally { peer.close(true) }
                    controller.retry()
                    val fresh = await("New chat after remote deletion") { it.connected && it.canCompose }
                    assertTrue(fresh.sessionId.isEmpty() && fresh.records.isEmpty() && fresh.draft.blank)
                    assertTrue(fresh.connectionError.isEmpty())
                    assertEquals("", Endpoints.load(storage).saved.single().lastSession)

                    repeat(11) { turn("History fixture ${it + 1}") }
                    val live = current()
                    assertFalse(live.records.any { it.text() == "History fixture 1" })
                    assertTrue(live.page.flag("hasOlder"))
                    assertTrue(live.page.str("first").isNotEmpty())
                    controller.loadPage("before")
                    assertTrue(current().records.any { it.text() == "History fixture 1" })
                    val other = current().sessionId
                    // A fresh controller knows only the device preferences, not the live view or its page.
                    val reopened = MobileController(storage, dispatcher = dispatcher)
                    try {
                        reopened.start()
                        val restored = withTimeout(12_000) { reopened.state.first { it.sessionReady } }
                        assertEquals(other, restored.sessionId)
                        assertTrue(restored.records.any { it.text() == "History fixture 11" })
                        assertTrue(restored.draft.blank)
                    } finally {
                        reopened.disconnect().join()
                        reopened.close()
                    }
                    controller.freshSession()
                    turn("Exercise subsessions")
                    val summary = subsessionGroups(project(current().records)).values.single()
                    assertFalse(summary.flag("running"))
                    assertEquals(2, summary.int("messages"))
                    val child = summary.items("items").single()
                    assertEquals("Inspector", child.str("name"))
                    val session = current().sessionId
                    val transcript = controller.subsession(session, summary.str("turn"), child.str("id"), 0)
                    assertEquals("slop", transcript.first().obj("metadata").str("mode"))
                    assertEquals(listOf("Inspect the mobile fixture", "Inspection complete."), transcript.map { it.text() })
                    assertEquals(transcript.drop(1), controller.subsession(session, summary.str("turn"), child.str("id"), 1))
                    assertEquals(session, current().sessionId)
                    controller.freshSession()
                    controller.setMode("slop").join()
                    controller.editDraft("Exercise remembered approval")
                    controller.submit()
                    val permission = await("remembered approval") { it.permission.isNotEmpty() }.permission
                    assertEquals(listOf("*"), permission.words("always"))
                    assertEquals("edit", permission.str("tool"))
                    val preview = permission.obj("details")
                    val paths = listOf("remembered-first.txt", "remembered-extra.txt")
                    assertEquals(paths, preview.obj("arguments").words("filePaths"))
                    val changes = editFiles(preview.obj("arguments"), preview)
                    assertEquals(paths, changes.map { it.label })
                    assertContains(changes.first().patch, "+One")
                    assertContains(changes.last().patch, "+Extra")
                    val remembered = current().sessionId
                    val rememberedFirst = root.resolve("workspace/remembered-first.txt")
                    val extra = root.resolve("workspace/remembered-extra.txt")
                    val rememberedSecond = root.resolve("workspace/remembered-second.txt")
                    assertFalse(Files.exists(rememberedFirst))
                    daemonHttpClient().use { client ->
                        val secondConnection = openWire(client, url, token)
                        try {
                            withTimeout(5_000) {
                                assertEquals("daemon.ready", secondConnection.receive().kind)
                                secondConnection.send(obj("type" to "session.attach", "sessionId" to remembered, "requestId" to "shared-attach"))
                                val header = secondConnection.receive()
                                assertEquals("shared-attach", header.str("requestId"))
                                assertEquals(remembered, header.str("sessionId"))
                                val transfer = HistoryTransfer(header)
                                var page: HistoryPage? = null
                                while (page == null) page = transfer.accept(secondConnection.receive())
                                assertEquals(permission.str("permissionId"), page.terminal.obj("live").obj("permission").str("permissionId"))
                            }
                        } finally { secondConnection.close(true) }
                    }
                    controller.editDraft("Draft during approval")
                    val beforeDrop = dials
                    Files.createFile(root.resolve("drop-connection"))
                    await("reattach at approval after transport loss") {
                        dials > beforeDrop && it.sessionReady && it.permission.str("permissionId") == permission.str("permissionId")
                    }
                    assertEquals(remembered, current().sessionId)
                    assertEquals("Draft during approval", current().draft.text)
                    assertEquals(preview, current().permission.obj("details"))
                    assertFalse(Files.exists(extra))
                    assertFalse(Files.exists(rememberedFirst))
                    controller.replyPermission(permission.str("permissionId"), "always").join()
                    val question = await("Bash prompt after edit") { it.question.kind == "bash_prompt.requested" }.question
                    assertTrue(Files.exists(rememberedFirst))
                    assertEquals("Extra\n", extra.toFile().readText())
                    controller.disconnect().join()
                    controller.retry()
                    val restoredPrompt = await("reattach at Bash prompt") {
                        it.connected && !it.historyBusy && it.question.str("questionId") == question.str("questionId")
                    }.question
                    assertEquals(question.str("command"), restoredPrompt.str("command"))
                    assertEquals(question.obj("fields"), restoredPrompt.obj("fields"))
                    controller.replyQuestion(question.str("questionId"), values = obj("NEEDLE" to "One")).join()
                    await("write after a new socket") { s ->
                        assertTrue(s.permission.isEmpty(), "The remembered approval was cleared by the reconnect.")
                        !s.busy && Files.exists(rememberedSecond)
                    }
                    fun savedTurn() = project(current().records).filterIsInstance<MessageRow>().mapNotNull { row ->
                        current().changeExplanation(row) {}?.turn
                    }.single()
                    val turnId = savedTurn()
                    controller.loadPage("latest")
                    assertEquals(turnId, savedTurn())
                    val beforeExplanation = current().records
                    controller.explainChanges(turnId).join()
                    assertEquals("Fixture response.", current().changeExplanations[turnId], current().failure)
                    assertEquals(beforeExplanation, current().records)
                    assertEquals(1, current().records.count { it.str("role") == "user" && it.text() == "Exercise remembered approval" })
                    val actions = current().records.filter { it.str("role") == "activity" }.flatMap { row ->
                        controller.activity(row.str("id")).items("activities").map { row.str("id") to it }
                    }
                    assertEquals(listOf("edit", "bash_prompt", "write"), actions.map { it.second.str("toolName") })
                    val (group, edit) = actions.first()
                    assertEquals(paths, edit.obj("arguments").words("filePaths"))
                    assertTrue(edit.obj("result").obj("metadata").items("files").all { "patch" !in it })
                    val detail = controller.activity(group, edit.int("activityIndex"))
                    assertEquals(changes, editFiles(detail.obj("arguments"), detail.obj("result").obj("metadata")))
                    controller.navigateTurn(redo = false)
                    assertFalse(Files.exists(rememberedFirst))
                    assertFalse(Files.exists(extra))
                    assertFalse(Files.exists(rememberedSecond))
                    assertEquals("Exercise remembered approval\n\nDraft during approval", current().draft.text)
                    controller.navigateTurn(redo = true)
                    assertEquals("One\n", rememberedFirst.toFile().readText())
                    assertEquals("Extra\n", extra.toFile().readText())
                    assertEquals("Two\n", rememberedSecond.toFile().readText())
                    assertTrue(current().draft.blank)
                    controller.freshSession()
                    assertEquals("slop", current().mode)
                    controller.editDraft("Exercise queued draft")
                    controller.submit()
                    val waitingToRun = await("permission before queuing") { it.permission.isNotEmpty() }
                    val queuedSession = waitingToRun.sessionId
                    val queuedPermission = waitingToRun.permission.str("permissionId")
                    controller.editDraft("Unsent queued follow-up")
                    controller.submit()
                    val queuedId = await("daemon queue acknowledgement") { it.queueId.isNotBlank() }.queueId
                    assertFalse(current().needsSwitchConfirmation)
                    assertEquals("Unsent queued follow-up", current().queued?.text)
                    controller.attach(other)
                    assertNull(current().queued)
                    yield()
                    controller.ask("session.list")
                    controller.attach(queuedSession)
                    assertEquals(queuedId, current().queueId)
                    assertEquals("Unsent queued follow-up", current().queued?.text)
                    assertTrue(current().draft.blank)
                    assertFalse(Files.exists(root.resolve("workspace/queued-fixture.txt")))
                    assertEquals(queuedPermission, current().permission.str("permissionId"))
                    assertTrue(current().busy)
                    val observer = MobileController(storage, dispatcher = dispatcher)
                    try {
                        observer.start()
                        withTimeout(12_000) {
                            observer.state.first { it.sessionReady && it.queueId == queuedId }
                            observer.unqueue(queuedId)
                            val recalled = observer.state.first { it.queued == null }
                            assertEquals("Unsent queued follow-up", recalled.draft.text)
                            assertTrue(await("remote recall") { it.queued == null }.draft.blank)

                            val followUp = "Exercise queued draft while away"
                            controller.editDraft(followUp)
                            controller.submit()
                            val next = await("second queue accepted") { it.queueId.isNotEmpty() }.queueId
                            observer.state.first { it.queueId == next }
                            controller.attach(other)
                            observer.replyPermission(queuedPermission, "yes").join()
                            // The daemon can steer this turn or dispatch a new one. Neither client resends.
                            val continued = observer.state.first { it.permission.isNotEmpty() && it.permission.str("permissionId") != queuedPermission }
                            assertNull(continued.queued)
                            assertEquals(recalled.draft, continued.draft)
                            controller.attach(queuedSession)
                            assertEquals(1, current().records.count { it.str("role") == "user" && it.text() == followUp })
                            assertTrue(current().draft.blank)
                            assertNull(current().queued)
                        }
                    } finally {
                        observer.disconnect().join()
                        observer.close()
                    }
                    controller.cancel().join()
                    val stopped = withTimeout(12_000) { controller.state.first { !it.busy } }
                    assertEquals("Execution cancelled", stopped.failure)
                    controller.clearError()
                    controller.setMode("sane").join()
                    controller.attach(remembered)
                    assertEquals("slop", current().mode)
                    controller.freshSession()
                    assertEquals("sane", current().mode)

                    for (pace in listOf("step_by_step", "everything")) {
                        Files.deleteIfExists(first)
                        Files.deleteIfExists(second)
                        turn("Add the two audit fixtures ($pace)")
                        val discussion = current().sessionId
                        val objective = current().info.items("objective_plans").single().str("id")
                        assertNotNull(current().info.items("objective_plan_turns").singleOrNull())
                        assertTrue(objective.isNotEmpty())
                        val approving = launch {
                            var seen = ""
                            controller.state.collect { s ->
                                val permission = s.permission.str("permissionId")
                                if (permission.isNotEmpty() && permission != seen) {
                                    assertEquals("write", s.permission.str("tool"))
                                    assertFalse(Files.exists(first) && s.implementation.int("work_step") == 0)
                                    seen = permission
                                    controller.replyPermission(permission, "yes")
                                }
                            }
                        }
                        try {
                            controller.saveImplementationDefaults(ImplementationDefaults(reviewFirst = pace == "step_by_step", stepByStep = pace == "step_by_step"))
                            controller.openImplementation(objective)
                            if (pace == "step_by_step") {
                                val planning = await("manual plan") { it.implementationView && it.info.flag("implementation_plan_ready") && !it.busy }
                                assertTrue(planning.info.obj("implementation_plan").text().contains("Step 1"))
                                assertFalse(planning.constructing)
                                assertEquals("implementation.updated", controller.acceptPlan().kind)
                                await("intentional interruption") { it.implementation.str("status") == "interrupted" && !it.busy }
                                assertFalse(Files.exists(first))
                                controller.implementation("implementation.resume")
                            }
                            val initial = await("initial results ($pace)") { s -> s.constructing && !s.busy && built(s, 0) && (pace == "step_by_step" || built(s, 1)) }
                            val implementation = initial.sessionId
                            assertNotEquals(discussion, implementation)
                            assertFalse(initial.canCompose)
                            assertFalse(Files.exists(first))
                            assertFalse(Files.exists(second))
                            assertEquals(pace == "everything", built(initial, 1))
                            val baseline = initial.implementation.items("steps").first().str("repository_tree")
                            controller.snapshotEntries(implementation, 0, baseline, "")
                            val original = diff(initial, 0)
                            assertEquals("First\n", original.str("after"))
                            assertNotNull(historicalFile(original))
                            val parent = controller.parentHistory()
                            assertEquals(discussion, parent.session.str("id"))
                            assertEquals(implementation, current().sessionId)
                            assertTrue(parent.messages.any { it.text().startsWith("Add the two audit fixtures") })

                            suspend fun review(input: String): String {
                                val change = diff(current(), 0)
                                val accepted = controller.implementation("implementation.review", "step" to 0, "substep" to 1,
                                    "text" to input, "path" to change.str("path"), "hunk" to 0)
                                assertEquals("implementation.review.accepted", accepted.kind)
                                val branch = accepted.str("branchId")
                                await("read-only review") { s -> s.threads[branch]?.let { thread ->
                                    thread.branch.str("status") != "running" && thread.messages.any { it.text() == input }
                                } == true }
                                assertFalse(Files.exists(first))
                                return branch
                            }
                            if (pace == "step_by_step") {
                                val branch = review("Change the first fixture to its revised text.")
                                assertEquals("btw.listed", controller.ask("btw.history", "sessionId" to implementation, "branchId" to branch).kind)
                                val proposed = await("correction proposal") { it.implementation.str("proposed_rework").isNotEmpty() }
                                val revision = proposed.implementation.long("revision")
                                controller.implementation("implementation.rework", "revision" to revision)
                                val corrected = await("corrected first step") { s -> !s.busy && built(s, 0) && s.implementation.int("version_count") == 2 }
                                assertEquals("First revised\n", diff(corrected, 0).str("after"))
                                val archive = controller.implementation("implementation.history", "all" to true).items("implementations").single()
                                val record = archive.items("steps").first().obj("whole").items("diffs").single()
                                assertEquals(original, record)
                                controller.snapshotEntries(implementation, 0, archive.items("steps").first().str("repository_tree"), "")
                                val later = "What changed after the correction?"
                                val updatedThread = review(later)
                                val historicalStep = archive.items("steps").first()
                                val liveThread = assertNotNull(current().threads[updatedThread])
                                assertEquals(updatedThread, historicalStep.str("review_branch"))
                                assertTrue(liveThread.messages.any { it.text() == later })
                                val frozen = assertNotNull(liveThread.frozenReview(historicalStep))
                                assertTrue(frozen.messages.any { it.text() == "Change the first fixture to its revised text." })
                                assertFalse(frozen.messages.any { it.text() == later })
                            } else review("What changed in the first fixture?")
                            assertEquals("implementation.updated", controller.implementation("implementation.validate", *validationFields(0, 0)).kind)
                            assertTrue(current().implementation.items("steps").first().items("substeps").first().flag("reviewed"))
                            assertFalse(Files.exists(first))
                            controller.implementation("implementation.validate", *validationFields(0, 1))
                            assertEquals(if (pace == "step_by_step") "First revised\n" else "First\n", first.toFile().readText())
                            assertFalse(Files.exists(second))
                            await("final step built ($pace)") { !it.busy && built(it, 1) }
                            controller.implementation("implementation.validate", *validationFields(1, 1))
                            assertEquals("Second\n", second.toFile().readText())
                            assertTrue(current().implementation.str("conclusion").isNotBlank())
                            controller.switchImplementation("implementation.close")
                            assertEquals(discussion, current().sessionId)
                            assertTrue(current().canCompose)
                            controller.openImplementation(objective, branch = implementation)
                            val archived = await("archived implementation ($pace)") { it.archive && it.implementation.isNotEmpty() }
                            assertFalse(archived.canCompose)
                            assertEquals(if (pace == "step_by_step") "First revised\n" else "First\n", diff(archived, 0).str("after"))
                            controller.switchImplementation()
                            assertTrue(current().canCompose)
                            // Let the post-attach side-thread refresh enter the serialized daemon queue.
                            yield()
                            controller.ask("session.list")
                            controller.freshSession()
                            println("Verified $pace: isolated changes, review, step import, conclusion, close, and archive.")
                        } finally {
                            approving.cancel()
                        }
                    }
                    verifyFlows(controller, url, token, root.resolve("workspace"))
                } finally {
                    controller.disconnect().join()
                    controller.close()
                }
            }
        }
    }

    private suspend fun verifyFlows(controller: MobileController, url: String, token: String, workspace: Path) {
        suspend fun snapshot(matches: (FlowState) -> Boolean) = withTimeout(12_000) {
            controller.state.first {
                assertNull(it.flowError)
                assertTrue(it.agentFlows)
                !it.flowBusy && matches(it.flowState)
            }.flowState
        }
        val model = controller.state.value.info.run { ModelSelection(str("provider"), str("model")) }
        val input = FlowAgent(id = "start", name = "Input", input = true)
        val extra = input.copy(id = "extra", name = "Extra")
        val tests = FlowAgent(id = "tests", name = "Tests", instructions = "Report the test results.",
            selection = model, inboxRunning = true,
            rules = listOf(FlowRule(input.id, "input"), FlowRule(extra.id, "input")))
        val review = FlowAgent(id = "review", name = "Review", mode = "sane", instructions = "Review this change.",
            selection = model, notifySuccess = true,
            rules = listOf(FlowRule(input.id, "input")))
        val handoff = FlowAgent(id = "handoff", name = "Handoff", mode = "sane", instructions = "Summarize both results.", inboxFailure = true,
            rules = listOf(FlowRule(tests.id, "finished"), FlowRule(review.id)))
        val nodes = listOf(input, extra, tests, review, handoff, FlowAgent(id = "idle", instructions = "Stay idle.", selection = model))
        controller.saveFlow(Flow(name = "Mobile fixture", stages = listOf(nodes), graph = true))
        val flow = snapshot { it.flows.isNotEmpty() }.flows.single()
        assertEquals(nodes, flow.stages.single())
        assertEquals("sane", controller.state.value.mode)
        controller.stopWatchingSessions()
        controller.submitFlow(flow.id, "Exercise mobile flow")
        // A Sane reviewer cannot write. Only the parallel Slop agent can request approval.
        val running = snapshot { state ->
            state.runs.any { it.agentId == review.id && it.status == "success" } &&
                state.runs.any { it.agentId == tests.id && it.sessionId.isNotBlank() }
        }
        assertEquals(setOf(tests.id, review.id), running.runs.map { it.agentId }.toSet())
        assertEquals(tests.id, running.clearableNotifications.single().agentId)
        controller.attach(running.runs.single { it.agentId == tests.id }.sessionId)
        val writer = withTimeout(12_000) { controller.state.first { it.permission.isNotEmpty() } }
        assertEquals("slop", writer.mode)
        assertEquals("write", writer.permission.str("tool"))
        val report = workspace.resolve("flow-tests.txt")
        assertFalse(Files.exists(report))
        controller.replyPermission(writer.permission.str("permissionId"), "yes").join()
        val live = snapshot { it.runs.any { run -> run.agentId == handoff.id && run.unread } }
        assertEquals("One test failed.\n", report.toFile().readText())
        assertFalse(Files.exists(workspace.resolve("flow-review.txt")))
        val index = FlowActivityIndex(live, flow)
        val result = index.byAgent.getValue(handoff.id).single()
        assertEquals("failure", result.status)
        assertEquals("Fix the failing test before merging.", result.output)
        assertEquals(setOf("Review passed.", "One test failed."), result.parents.map { index.byId.getValue(it).output }.toSet())
        fun discussion() = controller.state.value.run { assertNotNull(runDiscussion(project(records))) }
        assertEquals(listOf(result), discussion().outputs)
        controller.discussionVisible(false)
        controller.attach(result.sessionId)
        assertEquals("sane", controller.state.value.mode)
        assertEquals("sane", controller.state.value.records.single { it.str("id") == result.anchor }.obj("metadata").str("mode"))
        assertFalse(controller.state.value.canCompose)
        assertTrue(discussion().attached)
        assertEquals(result.parents, discussion().inputs.map { it.id })
        assertEquals(listOf("Review passed.", "One test failed."), discussion().previousContext.map { it.output })
        assertTrue(discussion().workInputs.isEmpty())
        assertEquals(FlowResult("failure", result.output), discussion().results.values.single())
        assertTrue(discussion().source.unread)
        controller.discussionVisible(true)
        snapshot { it.runs.none { run -> run.unread } }
        controller.forkFlow(result)
        assertNotEquals(result.sessionId, controller.state.value.sessionId)
        assertNull(controller.state.value.flowRun)
        assertTrue(controller.state.value.canCompose)
        assertFalse(discussion().attached)
        assertEquals(FlowResult("failure", result.output), discussion().results.values.single())
        assertEquals(3, controller.state.value.flowState.runs.size)
        val listed = controller.ask("session.list").items("sessions").map { it.str("id") }
        assertTrue(controller.state.value.sessionId in listed)
        assertTrue(live.runs.none { it.sessionId in listed })
        // A dashboard on another connection sees the acknowledgement.
        daemonHttpClient().use { client ->
            val other = openWire(client, url, token)
            try {
                withTimeout(5_000) {
                    assertEquals("daemon.ready", other.receive().kind)
                    other.send(obj("type" to "flow.list", "requestId" to "list"))
                    val reply = other.receive()
                    assertEquals("flow.state", reply.kind)
                    val state = reply.obj("state")
                    assertFalse("paused" in state.items("flows").single())
                    val runs = state.flowState().runs
                    assertFalse(runs.single { it.id == result.id }.unread)
                }
            } finally { other.close(true) }
        }
        assertTrue(result.canDelete)
        controller.deleteFlowRun(result.id)
        val remaining = snapshot { it.runs.none { run -> run.id == result.id } }
        assertEquals(result.parents.toSet(), remaining.runs.map { it.id }.toSet())
        controller.attach(result.sessionId)
        assertNull(controller.state.value.flowRun)
        assertTrue(controller.state.value.records.any { it.str("id") == result.anchor })

        assertTrue(controller.state.value.flowHumanValidation)
        val implement = FlowAgent(id = "implement", name = "Implement", instructions = "Restore the draft.",
            selection = model,
            rules = listOf(FlowRule(input.id, "input")))
        val validate = FlowAgent(id = "validate", name = "Human validation", icon = "user-round-check", policy = "any",
            humanValidation = true, criterion = "", onSuccess = "", onFailure = "",
            rules = listOf(FlowRule(implement.id)))
        val ship = FlowAgent(id = "ship", name = "Ship", instructions = "Check the latest result.", rules = listOf(FlowRule(validate.id)))
        val validationNodes = listOf(input, implement, validate, ship)
        controller.saveFlow(Flow(name = "Drafts", stages = listOf(validationNodes), graph = true))
        val drafts = snapshot { it.flows.size == 2 }.flows.single { it.name == "Drafts" }
        assertEquals(validationNodes, drafts.stages.single())
        controller.submitFlow(drafts.id, "Restore unsent drafts")
        val arrival = snapshot { it.runs.any { run -> run.awaitingDecision } }.runs.single { it.humanValidation }
        assertTrue(arrival.unread)
        controller.attach(arrival.sessionId)
        snapshot { it.runs.none { run -> run.unread } }
        assertEquals(arrival.id, controller.state.value.flowState.inbox.single().second.single().id)
        assertEquals(ValidationContext("Restore unsent drafts", emptyList(), FlowContextOutput("Implement", "Restored drafts.", "success")),
            discussion().source.validationContext)
        assertTrue(project(controller.state.value.records).isEmpty())
        for ((prompt, answer) in listOf("Why did sending fail?" to "Network timeout.",
            "Keep the draft until success." to """{"success": false, "output": "Draft retained."}""")) {
            controller.editDraft(prompt, commands = false)
            withTimeout(12_000) {
                controller.chatFlow(assertNotNull(controller.state.value.waitingValidation)).join()
                assertTrue(controller.state.value.draft.blank, "Validation chat was not sent: $prompt")
                controller.state.first { state ->
                    assertNull(state.flowError)
                    assertTrue(state.failure.isEmpty(), state.failure)
                    !state.flowBusy && state.waitingValidation != null && state.records.any { it.text() == answer }
                }
                // The reply can arrive before the dashboard refresh. Drain it before the next chat or decision.
                controller.ask("session.list")
                yield()
                controller.state.first { state ->
                    assertNull(state.flowError)
                    !state.flowBusy && state.waitingValidation?.id == arrival.id
                }
            }
            assertTrue(controller.state.value.draft.blank)
            assertFalse(controller.state.value.flowState.runs.any { it.agentId == ship.id })
        }
        val note = "Verify the retry on reconnect."
        controller.editDraft(note, commands = false)
        controller.decideFlow(assertNotNull(controller.state.value.waitingValidation), true)
        val approved = snapshot { it.runs.any { run -> run.agentId == ship.id && run.status !in listOf("running", "queued") } }
        assertEquals("success", approved.runs.single { it.agentId == ship.id }.status)
        assertEquals("Approved", approved.runs.single { it.humanValidation }.statusLabel)
        assertEquals(note, approved.runs.single { it.humanValidation }.decisionText)
        assertTrue(controller.state.value.draft.blank)
        assertEquals(arrival.validationContext, approved.runs.single { it.humanValidation }.validationContext)
        assertEquals(listOf("Why did sending fail?", "Keep the draft until success."),
            controller.state.value.records.filter { it.str("role") == "user" }.map { it.text() })
        assertEquals(listOf(arrival.id), approved.runs.single { it.agentId == ship.id }.parents)
        controller.attach(approved.runs.single { it.agentId == ship.id }.sessionId)
        assertEquals(listOf("Implement", "Human validation"), discussion().previousContext.map { it.agentName })
        assertEquals("Approved", discussion().previousContext.last().statusLabel)
        assertTrue(note in discussion().previousContext.last().output)
        assertEquals(listOf(arrival.id), discussion().inputs.map { it.id })
        controller.attach(arrival.sessionId)
        assertEquals(note, assertIs<MessageRow>(discussion().visibleRows(project(controller.state.value.records)).last()).text)

        assertTrue(controller.state.value.flowSharing)
        val before = snapshot { it.flows.size == 2 }
        val exported = CompletableDeferred<String>()
        controller.exportFlow(drafts.id, { fail(it) }) { exported.complete(it) }
        val blueprint = withTimeout(5_000) { exported.await() }
        assertTrue(blueprint.startsWith("SOSF1:"))
        val imported = CompletableDeferred<String>()
        controller.importFlow("\n$blueprint ", { fail(it) }) { imported.complete(it) }
        val copy = withTimeout(5_000) { imported.await() }
        val after = snapshot { it.flows.size == 3 }
        assertNotEquals(drafts.id, copy)
        assertEquals(drafts.copy(id = copy), after.flows.single { it.id == copy })
        assertEquals(before.tasks, after.tasks)
        assertEquals(before.runs, after.runs)
    }
}
