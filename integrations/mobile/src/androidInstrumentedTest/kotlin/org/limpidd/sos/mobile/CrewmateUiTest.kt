package org.limpidd.sos.mobile

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CrewmateUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val now = System.currentTimeMillis()
    private val startupLaunch = now - 3 * 86_400_000L
    private val quality = obj("id" to "quality", "name" to "Product quality", "revision" to 1,
        "prompt" to "Catch regressions.", "sessions" to buildList {
            add(obj("sessionId" to "recent", "title" to "Product discussion", "source" to "You", "updatedAt" to now))
            for (i in 1..24) add(obj("sessionId" to "build-$i", "title" to "Build notes $i", "source" to "You",
                "updatedAt" to now - i * 60_000L))
            add(obj("sessionId" to "older", "title" to "Release notes", "source" to "You", "updatedAt" to now - 86_400_000))
        },
        "dives" to listOf(
            obj("sessionId" to "startup", "title" to "Startup latency", "status" to "completed",
                "navigationSessionId" to "startup-journal",
                "launchedAt" to startupLaunch, "updatedAt" to now - 1_000L),
            obj("sessionId" to "loading", "title" to "Loading screen", "status" to "completed",
                "sessionIds" to listOf("recent"), "launchedAt" to startupLaunch - 86_400_000L, "updatedAt" to now),
            obj("sessionId" to "network", "title" to "Network calls", "status" to "running", "running" to true, "updatedAt" to now),
            obj("sessionId" to "checklist", "title" to "Release checklist", "status" to "paused", "running" to true,
                "waitingFor" to "question", "updatedAt" to now),
            obj("sessionId" to "review", "title" to "Review release", "status" to "paused", "validationId" to "check-1")),
        "logbook" to listOf(obj("id" to "event", "at" to now, "source" to "Session", "action" to "Created dive",
            "text" to "Measure cold starts.", "sessionId" to "recent", "diveId" to "startup")))
    private val release = obj("id" to "release", "name" to "Release checks", "revision" to 1, "prompt" to "Prepare releases.")

    private val requests = mutableListOf<Record>()
    private lateinit var publish: (List<Record>) -> Unit

    private fun withDrawer(supported: Boolean = true, empty: Boolean = false, compact: Boolean = false,
                           permanent: Boolean = true, test: () -> Unit) {
        val info = if (supported) obj("crewmates" to true, "workspace" to "/fixture", "session_watch" to true,
            "session_pins" to true, "crewmate_permanent_delete" to permanent) else emptyRecord
        val wire = FixtureWire(info)
        var crewmates = if (empty || !supported) emptyList() else listOf(quality, release)
        publish = { updated ->
            crewmates = updated
            wire.replies.trySend(obj("type" to "sessions.changed", "sessions" to emptyList<Record>(), "catalogChanged" to true))
        }
        val sessions = mutableListOf(obj("id" to "ordinary", "title" to "Keyboard mapping"))
        if (crewmates.isNotEmpty()) {
            sessions += obj("id" to "startup-journal", "dive" to true)
            for (chat in quality.items("sessions") + quality.items("dives")) {
                val id = chat.str("sessionId")
                sessions += obj("id" to id, "title" to chat.str("title"), "updatedAt" to chat.long("updatedAt"),
                    "dive" to true, "pinned" to (id == "older"),
                    "unseenCompletion" to (id == "startup" || id == "loading"))
            }
        }
        wire.respond = { request ->
            requests += request
            fun reply(type: String, vararg fields: Pair<String, Any?>) {
                wire.replies.trySend(obj("type" to type, "requestId" to request.str("requestId"), *fields))
            }
            fun catalog() = obj("crewmates" to crewmates, "flows" to emptyList<Record>())
            when (request.kind) {
                "crewmate.list" -> reply("crewmate.state", "state" to catalog())
                "mcp.list" -> {
                    fun server(name: String, status: String, enabled: Boolean) = obj("name" to name, "state" to status,
                        "config" to obj("enabled" to enabled))
                    reply("mcp.listed", "servers" to listOf(server("GitHub", "connected", true), server("Docs", "connected", true),
                        server("Wiki", "connected", false), server("Archive", "disconnected", true)))
                }
                "crewmate.mcps" -> {
                    val disabled = if (request.flag("enabled")) emptyList() else listOf(request.str("server"))
                    crewmates = crewmates.map { if (it.str("id") == request.str("crewmateId")) Record(it + obj("disabledMcps" to disabled)) else it }
                    reply("crewmate.state", "state" to catalog())
                }
                "crewmate.save" -> if (requests.count { it.kind == "crewmate.save" } == 1) {
                    reply("request.failed", "error" to "Could not save this Crewmate.")
                } else {
                    crewmates = listOf(release)
                    reply("crewmate.state", "crewmateId" to "release", "state" to catalog())
                }
                "crewmate.delete" -> if (request.str("crewmateId") == "quality") {
                    reply("request.failed", "error" to "Wait for this Crewmate's work to finish before deleting it.")
                } else {
                    crewmates = crewmates.filterNot { it.str("id") == request.str("crewmateId") }
                    reply("crewmate.state", "state" to catalog())
                }
                "session.list" -> reply("session.listed", "sessions" to sessions)
                "session.new" -> reply("session.reset", "info" to info)
                "btw.list" -> reply("btw.listed")
                "dive.decide" -> {
                    val id = request.str("sessionId")
                    val event = obj("id" to "m1", "role" to "user", "diveDecision" to request.str("verdict"),
                        "content" to listOf(obj("type" to "text", "text" to request.str("text"))))
                    reply("message.accepted", "session" to sessions.single { it.str("id") == id })
                    reply("harness.message_arrived", "sessionId" to id, "messages" to listOf(event))
                }
                "session.attach" -> {
                    val id = request.str("sessionId")
                    val chat = sessions.single { it.str("id") == id }
                    val messages = when (id) {
                        "build-1" -> listOf(obj("id" to "reply", "role" to "assistant",
                            "content" to listOf(obj("type" to "text", "text" to "The build passed."))))
                        "startup" -> listOf(obj("id" to "first", "role" to "user",
                            "content" to listOf(obj("type" to "text", "text" to "Measure cold starts."))))
                        else -> emptyList()
                    }
                    reply("session.attach_started", "sessionId" to id, "session" to chat, "messageCount" to messages.size, "purpose" to "page")
                    messages.forEachIndexed { index, message ->
                        reply("session.history_chunk", "sessionId" to id, "messageIndex" to index, "partIndex" to 0,
                            "last" to true, "data" to message.toString())
                    }
                    val attachedInfo = if (id == "startup") Record(info + obj("can_redo" to true)) else info
                    reply("session.attached", "sessionId" to id, "messageCount" to messages.size, "info" to attachedInfo)
                    sessions[sessions.indexOf(chat)] = Record(chat - "unseenCompletion")
                    wire.replies.trySend(obj("type" to "sessions.changed", "sessions" to sessions, "catalogChanged" to true))
                }
            }
        }
        try {
            compose.runOnIdle {
                wire.controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    CompositionLocalProvider(LocalReducedMotion provides true) {
                        Box(if (compact) Modifier.requiredWidth(320.dp) else Modifier) { MobileApp(wire.controller) }
                    }
                }
            }
            compose.waitUntil(5_000) { wire.controller.state.value.connected }
            compose.onNodeWithContentDescription("Open conversations").performClick()
            awaitRow(hasText("More") and isEnabled())
            test()
        } finally {
            compose.runOnUiThread { wire.controller.close() }
        }
    }

    private fun awaitRow(matcher: SemanticsMatcher) {
        compose.waitUntil(5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun action(label: String) = compose.onNode(hasText(label) and hasClickAction())
    private fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    private fun send(crewmate: String, text: String): Record {
        compose.onNodeWithText("Message $crewmate").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput(text)
        compose.onNodeWithContentDescription("Send message").performClick()
        return compose.runOnIdle { requests.single { it.kind == "message.send" } }
    }

    @Test
    fun ordinaryDrawerDoesNotOfferOrRequestCrewmatesWithoutCapability() = withDrawer(supported = false) {
        awaitRow(hasText("Keyboard mapping"))
        compose.onNodeWithText("Crewmates").assertDoesNotExist()
        compose.onNodeWithContentDescription("New Crewmate").assertDoesNotExist()
        compose.runOnIdle { assertFalse(requests.any { it.kind.startsWith("crewmate.") }) }
    }

    @Test
    fun olderDaemonsKeepCrewmateNavigationWithoutTrashActions() = withDrawer(permanent = false) {
        compose.runOnIdle { publish(listOf(quality, Record(release + obj("deleted" to true)))) }
        action("Product quality").assertIsDisplayed()
        action("Release checks").assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete Crewmate Product quality").assertDoesNotExist()
        action("Product quality").performClick()
        action("Dives").assertIsDisplayed()
    }

    @Test
    fun drawerDeletionIsSeparateFromOpeningAndRequiresPermanentConfirmation() = withDrawer(compact = true) {
        val delete = compose.onNodeWithContentDescription("Delete Crewmate Release checks")
        delete.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("Delete Release checks permanently?").assertIsDisplayed()
        compose.onNodeWithText("This will permanently delete this Crewmate, its dives, sessions, memories, logbook, triggers, and the flows and jobs it owns.").assertIsDisplayed()
        compose.onNodeWithText("Linked user flows and project files will be kept.").assertIsDisplayed()
        compose.onNodeWithText("This cannot be undone.").assertIsDisplayed()
        action("Cancel").assertIsFocused().performClick()
        action("Release checks").assertIsDisplayed()
        compose.runOnIdle { assertFalse(requests.any { it.kind in setOf("crewmate.delete", "session.attach", "session.new") }) }
        delete.performClick()
        compose.onNodeWithContentDescription("Confirm permanent deletion of Crewmate Release checks").performClick()
        action("Release checks").assertDoesNotExist()
        compose.onNodeWithText("Deleted").assertDoesNotExist()
        action("Product quality").assertIsDisplayed()
        compose.runOnIdle {
            val request = requests.single { it.kind == "crewmate.delete" }
            assertEquals("release", request.str("crewmateId"))
            assertEquals(1, request.int("revision"))
            assertTrue(request.flag("permanent"))
        }
    }

    @Test
    fun activityRefusalStaysInTheConfirmationWithoutRetrying() = withDrawer {
        compose.onNodeWithContentDescription("Delete Crewmate Product quality").performClick()
        val confirm = compose.onNodeWithContentDescription("Confirm permanent deletion of Crewmate Product quality")
        confirm.performClick()
        compose.onNode(hasText("Wait for this Crewmate's work to finish before deleting it.") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        confirm.assertIsNotEnabled()
        action("Retry").assertDoesNotExist()
        action("Cancel").performClick()
        action("Product quality").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests.count { it.kind == "crewmate.delete" }) }
    }

    @Test
    fun remoteChangesInvalidateConfirmationAndCloseTheRemovedProfile() = withDrawer {
        compose.onNodeWithContentDescription("Delete Crewmate Release checks").performClick()
        compose.runOnIdle { publish(listOf(Record(release + obj("revision" to 2)))) }
        compose.onNodeWithContentDescription("Confirm permanent deletion of Crewmate Release checks").assertIsNotEnabled()
        action("Cancel").performClick()
        action("Release checks").performClick()
        action("Profile").performScrollTo().performClick()
        action("Memory").performScrollTo().performClick()
        compose.onNodeWithText("Crewmate notes").assertIsDisplayed()
        compose.runOnIdle { publish(emptyList()) }
        awaitRow(hasContentDescription("Open conversations"))
        compose.onNodeWithText("Crewmate notes").assertDoesNotExist()
        compose.runOnIdle { assertFalse(requests.any { it.kind == "crewmate.delete" }) }
    }

    @Test
    fun profileShowsOnlyAvailableCrewmateToolsAndLeavesPortalSetupToTheBrowser() = withDrawer(compact = true) {
        action("Product quality").performClick()
        action("Profile").performScrollTo().performClick()
        compose.onNodeWithText("MCPs").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(requests.any { it.kind == "mcp.list" })
            publish(listOf(Record(quality + obj("disabledMcps" to listOf("Docs"))), release))
        }
        awaitRow(hasText("Docs") and isEnabled())
        compose.onNodeWithText("Slack").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("GitHub").assertIsOn()
        compose.onNodeWithText("Wiki").assertIsNotEnabled().assertIsOff()
        compose.onNodeWithText("Archive").assertIsNotEnabled().assertIsOff()
        compose.onNodeWithText("Docs").assertIsOff().performScrollTo().performClick()
        compose.onNodeWithText("Docs").assertIsOn()
        compose.onNodeWithText("Custom").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open portal").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(setOf("quality"), requests.filter { it.kind == "mcp.list" }.map { it.str("crewmateId") }.toSet())
            val toggle = requests.single { it.kind == "crewmate.mcps" }
            assertEquals("quality", toggle.str("crewmateId"))
            assertEquals("Docs", toggle.str("server"))
            assertTrue(toggle.flag("enabled"))
            assertFalse(requests.any { it.kind.startsWith("mcp.") && it.kind != "mcp.list" })
        }
    }

    @Test
    fun sharedMessagesRemainReadableWithoutNavigationToTheMissingPeer() = withDrawer {
        val exchange = obj("crewmateId" to "removed", "peerName" to "Atlas", "sessionId" to "gone",
            "messages" to listOf(obj("crewmateId" to "removed", "text" to "Review complete.")))
        val dive = obj("sessionId" to "startup", "title" to "Startup latency", "exchanges" to listOf(exchange))
        compose.runOnIdle { publish(listOf(Record(quality + obj("dives" to listOf(dive))))) }
        action("Product quality").performClick()
        action("Profile").performScrollTo().performClick()
        action("Co-Crewmates").performScrollTo().performClick()
        action("Atlas").performScrollTo().performClick()
        compose.onNodeWithText("Review complete.").assertIsDisplayed()
        action("Atlas").assertDoesNotExist()
        action("Share message").assertDoesNotExist()
        compose.runOnIdle { assertFalse(requests.any { it.kind == "session.attach" }) }
    }

    @Test
    fun emptyCatalogKeepsBothFieldsUntilAnExplicitRetryOpensTheSavedCrewmate() = withDrawer(empty = true) {
        compose.onNodeWithText("No Crewmates yet.").assertIsDisplayed()
        compose.onNodeWithContentDescription("New Crewmate").performClick()
        val create = action("Create Crewmate")
        create.assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText("Name")).performTextInput("Release checks")
        compose.onNode(hasSetTextAction() and hasText("Description")).performScrollTo().performTextInput("Prepare releases.")
        create.performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Could not save this Crewmate.").assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("Release checks")).assertExists()
        compose.onNode(hasSetTextAction() and hasText("Prepare releases.")).assertExists()
        compose.runOnIdle { assertEquals(1, requests.count { it.kind == "crewmate.save" }) }
        action("Retry").performScrollTo().assertIsDisplayed().performClick()
        action("Dives").assertIsDisplayed()
        compose.onNodeWithText("Prepare releases.").assertIsDisplayed()
        compose.runOnIdle {
            val saves = requests.filter { it.kind == "crewmate.save" }
            assertEquals(2, saves.size)
            for (save in saves) {
                assertFalse("crewmateId" in save || "revision" in save)
                assertEquals("Release checks", save.str("name"))
                assertEquals("Prepare releases.", save.str("prompt"))
            }
        }
    }

    @Test
    fun searchableSessionsKeepPrivateChatsOutOfTheDrawerAndRestoreResultsOnBack() = withDrawer {
        action("Release checks").assertIsDisplayed()
        compose.onNodeWithText("Pinned sessions").assertDoesNotExist()
        compose.onNodeWithText("Release notes").assertDoesNotExist()
        compose.onNodeWithText("Startup latency").assertDoesNotExist()
        action("More").performClick()
        compose.onNodeWithText("All sessions").assertIsDisplayed()
        awaitRow(hasText("Keyboard mapping") and hasAnyAncestor(isDialog()))
        compose.onNodeWithText("Release notes").assertDoesNotExist()
        compose.onNodeWithText("Startup latency").assertDoesNotExist()
        compose.onNodeWithContentDescription("Close all sessions").performClick()
        action("Product quality").performClick()
        action("Product discussion").assertIsDisplayed()
        action("Release notes").assertDoesNotExist()
        action("Sessions").performClick()
        action("Product discussion").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search sessions").performTextInput("NOTES")
        action("Product discussion").assertDoesNotExist()
        val results = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
            hasAnyDescendant(hasText("Build notes", substring = true))
        compose.onNode(results).performScrollToKey("older")
        action("Release notes").assertIsDisplayed().performClick()
        action("Release notes").assert(hasText("Product quality")).performClick()
        action("Product discussion").assertIsDisplayed()
        back()
        compose.onNodeWithText("Message Product quality").assertIsDisplayed()
        compose.runOnIdle { assertEquals("older", requests.single { it.kind == "session.attach" }.str("sessionId")) }
        compose.onNodeWithContentDescription("Back").performClick()
        action("New").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search sessions").assert(hasText("NOTES"))
        action("Release notes").assertIsDisplayed()
        action("Build notes 1").assertDoesNotExist()
        back()
        action("Dives").assertIsDisplayed()
        compose.onNodeWithText("Catch regressions.").assertIsDisplayed()
        back()
        action("Product quality").assertIsDisplayed()
        action("Release checks").assertIsDisplayed()
    }

    @Test
    fun runningDiveRemainsVisibleAcrossSearchAndLogbookWithoutHidingOtherSignals() = withDrawer {
        val running = hasContentDescription("Running")
        val attention = hasContentDescription("Waiting for you") and hasContentDescription("Unread completion")
        action("Release checks").assert(!running)
        action("Product quality").assert(running and attention).performClick()
        action("Dives").assert(running and attention).performClick()
        action("Network calls").assert(running and hasText("Running"))
        action("Release checklist").assert(!running and hasText("Paused"))
        compose.onNodeWithContentDescription("Search dives").performTextInput("startup")
        action("Network calls").assertDoesNotExist()
        action("Dives").assertIsSelected().assert(running and attention)
        action("Logbook").performClick()
        action("Logbook").assertIsSelected()
        action("Dives").assert(running and attention).performClick()
        compose.onNodeWithContentDescription("Search dives").assert(hasText("startup"))
        compose.runOnIdle { assertFalse(requests.any { it.kind == "session.attach" }) }
    }

    @Test
    fun sessionEndsWithTheReplyAndKeepsHeaderActions() = withDrawer {
        action("Product quality").performClick()
        action("Sessions").performClick()
        action("Build notes 1").performClick()
        awaitRow(hasText("The build passed."))
        compose.onNodeWithText("The build passed.").assertIsDisplayed()
        compose.onNodeWithText("View memory").assertDoesNotExist()
        compose.onNodeWithText("Message Product quality").assertIsDisplayed()
        compose.onNodeWithContentDescription("Memory: Off").assertIsDisplayed().assert(hasClickAction())
        action("Logbook").assertIsDisplayed().performClick()
        compose.onNodeWithText("Dive or session").assertIsDisplayed()
    }

    @Test
    fun emptySessionShowsNeitherMemoryShortcutNorLinkedDives() = withDrawer {
        action("Product quality").performClick()
        action("Product discussion").performClick()
        awaitRow(hasText("Message Product quality"))
        compose.onNodeWithText("View memory").assertDoesNotExist()
        action("Logbook").assertIsDisplayed()
        action("Startup latency").assertDoesNotExist()
        action("Loading screen").assertDoesNotExist()
    }

    @Test
    fun divePickerShowsLaunchAndKeepsDaemonOrderWhenSearching() = withDrawer {
        action("Product quality").performClick()
        action("Dives").performClick()
        val date = crewmateDate(startupLaunch)
        action("Startup latency").assert(hasText("Product discussion"))
            .assert(hasText("Launched ${date.day} ${date.time}", substring = true))
        action("Release checklist").assert(hasText("Launch time unknown", substring = true))
        fun top(title: String) = action(title).fetchSemanticsNode().boundsInRoot.top
        assertTrue(top("Startup latency") < top("Loading screen"))
        compose.onNodeWithContentDescription("Search dives").performTextInput("N")
        action("Release checklist").assertDoesNotExist()
        assertTrue(top("Startup latency") < top("Loading screen"))
    }

    @Test
    fun compactDivesKeepWaitingAndUnreadSignalsUntilEachConversationOpens() = withDrawer(compact = true) {
        val waiting = hasContentDescription("Waiting for you")
        val unread = hasContentDescription("Unread completion")
        action("Release checks").assert(!waiting and !unread)
        action("Product quality").assert(waiting and unread).performClick()
        action("Dives").assert(waiting and unread).performClick()
        action("Release checklist").assert(waiting and hasText("Paused") and !hasContentDescription("Running"))
        action("Loading screen").assert(unread)
        compose.runOnIdle { assertFalse(requests.any { it.kind == "session.attach" }) }
        action("Startup latency").assert(unread).performClick()
        compose.onNodeWithText("Completed").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        back()
        action("Startup latency").assert(!unread)
        action("Loading screen").assert(unread)
        action("Release checklist").assert(waiting)
    }

    @Test
    fun completedDiveKeepsOrdinaryChatWithoutReopening() = withDrawer(compact = true) {
        action("Product quality").performClick()
        action("Dives").performClick()
        action("Startup latency").assert(hasText("Completed")).performClick()
        action("Dive memory").assertIsDisplayed()
        action("Co-Crewmates").assertIsDisplayed()
        action("Activity").assertDoesNotExist()
        action("Navigation history").assertIsDisplayed().performClick()
        action("Back to dive").assertIsDisplayed().performClick()
        compose.onNodeWithText("View memory").assertDoesNotExist()
        compose.onNodeWithContentDescription("Memory: Off").assertDoesNotExist()
        compose.onNodeWithText("Measure cold starts.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Undo this turn").assertDoesNotExist()
        compose.onNodeWithContentDescription("Fork from this turn").assertDoesNotExist()
        compose.onNodeWithContentDescription("Redo last turn").assertDoesNotExist()
        compose.onNodeWithText("Completed").assertIsDisplayed()
        action("New dive").assertDoesNotExist()
        action("Accept").assertDoesNotExist()
        val request = send("Product quality", "How did you measure cold starts?")
        assertEquals("startup", request.str("expectedSessionId"))
        assertFalse("crewmateId" in request || "crewmateSession" in request || "verdict" in request)
        compose.onNodeWithText("Completed").assertIsDisplayed()
        compose.onNodeWithContentDescription("Cancel execution").assertIsDisplayed()
    }

    private fun openValidation() {
        action("Product quality").performClick()
        action("Dives").performClick()
        compose.onNodeWithContentDescription("Search dives").performTextInput("Review release")
        compose.onNode(hasText("Review release") and hasClickAction() and !hasSetTextAction())
            .assert(hasText("Paused")).performClick()
        compose.onNodeWithText("Awaiting validation").assertDoesNotExist()
        action("Activity").assertDoesNotExist()
        action("Navigation history").assertDoesNotExist()
        compose.onNodeWithText("Reply to resume this dive.").assertDoesNotExist()
        compose.onNodeWithText("Human validation").assertIsDisplayed()
        action("Refuse").assertIsDisplayed()
        action("Accept").assertIsDisplayed()
        compose.onNodeWithText("Reply to Product quality").assertIsDisplayed()
    }

    @Test
    fun automationUsesCompactLabelsWithoutUserActions() {
        val title = "Feature shipping / #4 / Startup review"
        val check = FlowRun(id = "a", crewmateCheck = true, status = "waiting", diveId = "work")
        compose.activity.setContent {
            androidx.compose.foundation.layout.Column(Modifier.requiredWidth(320.dp)) {
                for (event in listOf("check", "update")) {
                    val row = MessageRow(event, title, obj("role" to "user", "crewmateFlowEvent" to event))
                    MessageCard(row, pausedCheck = check.takeIf { event == "check" }, actions = { error("Unexpected turn actions") })
                }
            }
        }
        compose.onNodeWithText("Crewmate Check").assertIsDisplayed()
        compose.onNodeWithText("Task paused").assertIsDisplayed()
        compose.onNodeWithText("Flow update").assertIsDisplayed()
        compose.onNodeWithText("You").assertDoesNotExist()
        assertEquals(2, compose.onAllNodes(hasText(title)).fetchSemanticsNodes().size)
    }

    @Test
    fun validationKeepsTheOrdinarySendArrowSeparate() = withDrawer(compact = true) {
        openValidation()
        compose.onNode(hasSetTextAction()).performTextInput("Looks good.")
        action("Send and Refuse").assertIsDisplayed()
        action("Send and Accept").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle {
            val request = requests.single { it.kind == "message.send" }
            assertEquals("Looks good.", request.str("text"))
            assertEquals("review", request.str("expectedSessionId"))
            assertFalse("crewmateId" in request || "crewmateSession" in request || "verdict" in request || "validationId" in request)
            assertFalse(requests.any { it.kind == "dive.decide" })
        }
    }

    @Test
    fun refusalShowsItsCommentAsADecisionInsteadOfAUserMessage() = withDrawer(compact = true) {
        openValidation()
        compose.onNode(hasSetTextAction()).performTextInput("Check the migration first.")
        action("Send and Refuse").performClick()
        awaitRow(hasText("Refused"))
        compose.onNodeWithText("by you").assertIsDisplayed()
        compose.onNodeWithText("You").assertDoesNotExist()
        compose.onNodeWithText("Check the migration first.").assertIsDisplayed()
        action("Refuse").assertDoesNotExist()
        compose.runOnIdle {
            val request = requests.single { it.kind == "dive.decide" }
            assertEquals("review", request.str("sessionId"))
            assertEquals("check-1", request.str("validationId"))
            assertEquals("refused", request.str("verdict"))
            assertEquals("Check the migration first.", request.str("text"))
            assertFalse(requests.any { it.kind == "message.send" })
        }
    }

    @Test
    fun newSessionAddressesTheSecondCrewmate() = withDrawer {
        action("Release checks").performClick()
        compose.onNodeWithText("Prepare releases.").assertIsDisplayed()
        action("Sessions").performClick()
        action("New").performClick()
        val request = send("Release checks", "What is our release policy?")
        assertEquals("release", request.str("crewmateId"))
        assertTrue(request.flag("crewmateSession"))
    }

    @Test
    fun newDiveStartsInTheSelectedCrewmateWithoutASessionFlag() = withDrawer {
        action("Product quality").performClick()
        action("Dives").performClick()
        compose.onNodeWithContentDescription("Search dives").performTextInput("STARTUP")
        action("Startup latency").assertIsDisplayed()
        action("Loading screen").assertDoesNotExist()
        action("New dive").performClick()
        val request = send("Product quality", "Check cold starts.")
        assertEquals("quality", request.str("crewmateId"))
        assertFalse("crewmateSession" in request)
    }

    @Test
    fun profileAndLogbookShowOnlyTheSelectedCrewmateWithoutStartingWork() = withDrawer {
        action("Product quality").performClick()
        action("Triggers").performScrollTo().performClick()
        compose.onNodeWithText("No triggers yet.").assertIsDisplayed()
        back()
        action("Profile").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Product quality")).assertExists()
        compose.onNode(hasSetTextAction() and hasText("Catch regressions.")).assertExists()
        action("Save changes").assertIsNotEnabled()
        action("Memory").performScrollTo().performClick()
        compose.onNodeWithText("Crewmate notes").assertIsDisplayed()
        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        action("Co-Crewmates").assertExists()
        action("Flows").performScrollTo().assertIsDisplayed()
        back()
        action("Logbook").performScrollTo().performClick()
        compose.onNodeWithText("Measure cold starts.").performScrollTo().assertIsDisplayed()
        action("Session: Product discussion").performScrollTo().assertIsDisplayed()
        val dive = action("Dive: Startup latency").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertFalse(requests.any { it.kind in setOf("session.attach", "message.send", "crewmate.save") }) }
        dive.performClick()
        compose.onNodeWithText("Startup latency").assertIsDisplayed()
        back()
        dive.assertIsDisplayed()
    }
}
