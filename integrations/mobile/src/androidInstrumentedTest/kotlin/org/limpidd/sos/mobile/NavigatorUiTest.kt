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
import androidx.compose.ui.test.assertIsNotEnabled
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
class NavigatorUiTest {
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
        "voyages" to listOf(
            obj("sessionId" to "startup", "title" to "Startup latency", "status" to "completed",
                "launchedAt" to startupLaunch, "updatedAt" to now - 1_000L),
            obj("sessionId" to "loading", "title" to "Loading screen", "status" to "completed",
                "sessionIds" to listOf("recent"), "launchedAt" to startupLaunch - 86_400_000L, "updatedAt" to now),
            obj("sessionId" to "network", "title" to "Network calls", "status" to "running", "running" to true, "updatedAt" to now),
            obj("sessionId" to "checklist", "title" to "Release checklist", "status" to "paused", "running" to true,
                "waitingFor" to "question", "updatedAt" to now),
            obj("sessionId" to "review", "title" to "Review release", "status" to "paused", "pauseReason" to "validation")),
        "logbook" to listOf(obj("id" to "event", "at" to now, "source" to "Session", "action" to "Created voyage",
            "text" to "Measure cold starts.", "sessionId" to "recent", "voyageId" to "startup")))
    private val release = obj("id" to "release", "name" to "Release checks", "revision" to 1, "prompt" to "Prepare releases.")

    private val requests = mutableListOf<Record>()

    private fun withDrawer(supported: Boolean = true, empty: Boolean = false, compact: Boolean = false, test: () -> Unit) {
        val info = if (supported) obj("navigators" to true, "workspace" to "/fixture", "session_watch" to true,
            "session_pins" to true) else emptyRecord
        val wire = FixtureWire(info)
        var navigators = if (empty || !supported) emptyList() else listOf(quality, release)
        val sessions = mutableListOf(obj("id" to "ordinary", "title" to "Keyboard mapping"))
        if (navigators.isNotEmpty()) {
            for (chat in quality.items("sessions") + quality.items("voyages")) {
                val id = chat.str("sessionId")
                sessions += obj("id" to id, "title" to chat.str("title"), "updatedAt" to chat.long("updatedAt"),
                    "voyage" to true, "pinned" to (id == "older"),
                    "unseenCompletion" to (id == "startup" || id == "loading"))
            }
        }
        wire.respond = { request ->
            requests += request
            fun reply(type: String, vararg fields: Pair<String, Any?>) {
                wire.replies.trySend(obj("type" to type, "requestId" to request.str("requestId"), *fields))
            }
            fun catalog() = obj("navigators" to navigators, "flows" to emptyList<Record>())
            when (request.kind) {
                "navigator.list" -> reply("navigator.state", "state" to catalog())
                "navigator.save" -> if (requests.count { it.kind == "navigator.save" } == 1) {
                    reply("request.failed", "error" to "Could not save this Navigator.")
                } else {
                    navigators = listOf(release)
                    reply("navigator.state", "navigatorId" to "release", "state" to catalog())
                }
                "session.list" -> reply("session.listed", "sessions" to sessions)
                "session.new" -> reply("session.reset", "info" to info)
                "btw.list" -> reply("btw.listed")
                "session.attach" -> {
                    val id = request.str("sessionId")
                    val chat = sessions.single { it.str("id") == id }
                    val messages = if (id == "build-1") listOf(obj("id" to "reply", "role" to "assistant",
                        "content" to listOf(obj("type" to "text", "text" to "The build passed.")))) else emptyList()
                    reply("session.attach_started", "sessionId" to id, "session" to chat, "messageCount" to messages.size, "purpose" to "page")
                    messages.forEachIndexed { index, message ->
                        reply("session.history_chunk", "sessionId" to id, "messageIndex" to index, "partIndex" to 0,
                            "last" to true, "data" to message.toString())
                    }
                    reply("session.attached", "sessionId" to id, "messageCount" to messages.size, "info" to info)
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

    private fun send(navigator: String, text: String): Record {
        compose.onNodeWithText("Message $navigator").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput(text)
        compose.onNodeWithContentDescription("Send message").performClick()
        return compose.runOnIdle { requests.single { it.kind == "message.send" } }
    }

    @Test
    fun ordinaryDrawerDoesNotOfferOrRequestNavigatorsWithoutCapability() = withDrawer(supported = false) {
        awaitRow(hasText("Keyboard mapping"))
        compose.onNodeWithText("Navigators").assertDoesNotExist()
        compose.onNodeWithContentDescription("New Navigator").assertDoesNotExist()
        compose.runOnIdle { assertFalse(requests.any { it.kind.startsWith("navigator.") }) }
    }

    @Test
    fun emptyCatalogKeepsBothFieldsUntilAnExplicitRetryOpensTheSavedNavigator() = withDrawer(empty = true) {
        compose.onNodeWithText("No Navigators yet.").assertIsDisplayed()
        compose.onNodeWithContentDescription("New Navigator").performClick()
        val create = action("Create Navigator")
        create.assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText("Name")).performTextInput("Release checks")
        compose.onNode(hasSetTextAction() and hasText("Description")).performScrollTo().performTextInput("Prepare releases.")
        create.performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Could not save this Navigator.").assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("Release checks")).assertExists()
        compose.onNode(hasSetTextAction() and hasText("Prepare releases.")).assertExists()
        compose.runOnIdle { assertEquals(1, requests.count { it.kind == "navigator.save" }) }
        action("Retry").performScrollTo().assertIsDisplayed().performClick()
        action("Voyages").assertIsDisplayed()
        compose.onNodeWithText("Prepare releases.").assertIsDisplayed()
        compose.runOnIdle {
            val saves = requests.filter { it.kind == "navigator.save" }
            assertEquals(2, saves.size)
            for (save in saves) {
                assertFalse("navigatorId" in save || "revision" in save)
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
        action("Voyages").assertIsDisplayed()
        compose.onNodeWithText("Catch regressions.").assertIsDisplayed()
        back()
        action("Product quality").assertIsDisplayed()
        action("Release checks").assertIsDisplayed()
    }

    @Test
    fun runningVoyageRemainsVisibleAcrossSearchAndLogbookWithoutHidingOtherSignals() = withDrawer {
        val running = hasContentDescription("Running")
        val attention = hasContentDescription("Waiting for you") and hasContentDescription("Unread completion")
        action("Release checks").assert(!running)
        action("Product quality").assert(running and attention).performClick()
        action("Voyages").assert(running and attention).performClick()
        action("Network calls").assert(running and hasText("Running"))
        action("Release checklist").assert(!running and hasText("Paused"))
        compose.onNodeWithContentDescription("Search voyages").performTextInput("startup")
        action("Network calls").assertDoesNotExist()
        action("Voyages").assertIsSelected().assert(running and attention)
        action("Logbook").performClick()
        action("Logbook").assertIsSelected()
        action("Voyages").assert(running and attention).performClick()
        compose.onNodeWithContentDescription("Search voyages").assert(hasText("startup"))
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
        compose.onNodeWithText("Voyage or session").assertIsDisplayed()
    }

    @Test
    fun emptySessionShowsNeitherMemoryShortcutNorLinkedVoyages() = withDrawer {
        action("Product quality").performClick()
        action("Product discussion").performClick()
        awaitRow(hasText("Message Product quality"))
        compose.onNodeWithText("View memory").assertDoesNotExist()
        action("Logbook").assertIsDisplayed()
        action("Startup latency").assertDoesNotExist()
        action("Loading screen").assertDoesNotExist()
    }

    @Test
    fun voyagePickerShowsLaunchAndKeepsDaemonOrderWhenSearching() = withDrawer {
        action("Product quality").performClick()
        action("Voyages").performClick()
        val date = navigatorDate(startupLaunch)
        action("Startup latency").assert(hasText("Product discussion"))
            .assert(hasText("Launched ${date.day} ${date.time}", substring = true))
        action("Release checklist").assert(hasText("Launch time unknown", substring = true))
        fun top(title: String) = action(title).fetchSemanticsNode().boundsInRoot.top
        assertTrue(top("Startup latency") < top("Loading screen"))
        compose.onNodeWithContentDescription("Search voyages").performTextInput("N")
        action("Release checklist").assertDoesNotExist()
        assertTrue(top("Startup latency") < top("Loading screen"))
    }

    @Test
    fun compactVoyagesKeepWaitingAndUnreadSignalsUntilEachConversationOpens() = withDrawer(compact = true) {
        val waiting = hasContentDescription("Waiting for you")
        val unread = hasContentDescription("Unread completion")
        action("Release checks").assert(!waiting and !unread)
        action("Product quality").assert(waiting and unread).performClick()
        action("Voyages").assert(waiting and unread).performClick()
        action("Release checklist").assert(waiting and hasText("Paused") and !hasContentDescription("Running"))
        action("Loading screen").assert(unread)
        compose.runOnIdle { assertFalse(requests.any { it.kind == "session.attach" }) }
        action("Startup latency").assert(unread).performClick()
        compose.onNodeWithText("Objective reached").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        back()
        action("Startup latency").assert(!unread)
        action("Loading screen").assert(unread)
        action("Release checklist").assert(waiting)
    }

    @Test
    fun completedVoyageOffersANewObjectiveUnderTheSameNavigator() = withDrawer(compact = true) {
        action("Product quality").performClick()
        action("Voyages").performClick()
        action("Startup latency").assert(hasText("Completed")).performClick()
        compose.onNodeWithContentDescription("Send message").assertDoesNotExist()
        action("Voyage memory").assertIsDisplayed()
        compose.onNodeWithText("View memory").assertDoesNotExist()
        action("New voyage").assertIsDisplayed().performClick()
        val request = send("Product quality", "Measure warm starts.")
        assertEquals("quality", request.str("navigatorId"))
        assertFalse("navigatorSession" in request)
    }

    @Test
    fun awaitingValidationKeepsTheReplyComposerInTheVoyage() = withDrawer(compact = true) {
        action("Product quality").performClick()
        action("Voyages").performClick()
        compose.onNodeWithContentDescription("Search voyages").performTextInput("Review release")
        compose.onNode(hasText("Review release") and hasClickAction() and !hasSetTextAction())
            .assert(hasText("Paused")).performClick()
        compose.onNodeWithText("Awaiting validation").assertIsDisplayed()
        compose.onNodeWithText("Reply to resume this voyage.").assertIsDisplayed()
        compose.onNodeWithText("Reply to Product quality").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("Looks good.")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle {
            val request = requests.single { it.kind == "message.send" }
            assertEquals("Looks good.", request.str("text"))
            assertFalse("navigatorId" in request || "navigatorSession" in request)
        }
    }

    @Test
    fun newSessionAddressesTheSecondNavigator() = withDrawer {
        action("Release checks").performClick()
        compose.onNodeWithText("Prepare releases.").assertIsDisplayed()
        action("Sessions").performClick()
        action("New").performClick()
        val request = send("Release checks", "What is our release policy?")
        assertEquals("release", request.str("navigatorId"))
        assertTrue(request.flag("navigatorSession"))
    }

    @Test
    fun newVoyageStartsInTheSelectedNavigatorWithoutASessionFlag() = withDrawer {
        action("Product quality").performClick()
        action("Voyages").performClick()
        compose.onNodeWithContentDescription("Search voyages").performTextInput("STARTUP")
        action("Startup latency").assertIsDisplayed()
        action("Loading screen").assertDoesNotExist()
        action("New voyage").performClick()
        val request = send("Product quality", "Check cold starts.")
        assertEquals("quality", request.str("navigatorId"))
        assertFalse("navigatorSession" in request)
    }

    @Test
    fun profileAndLogbookShowOnlyTheSelectedNavigatorWithoutStartingWork() = withDrawer {
        action("Product quality").performClick()
        action("Triggers").performScrollTo().performClick()
        compose.onNodeWithText("No triggers yet.").assertIsDisplayed()
        back()
        action("Profile").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Product quality")).assertExists()
        compose.onNode(hasSetTextAction() and hasText("Catch regressions.")).assertExists()
        action("Save changes").assertIsNotEnabled()
        action("Memory").performScrollTo().performClick()
        compose.onNodeWithText("Navigator notes").assertIsDisplayed()
        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        action("Co-Navigators").assertExists()
        action("Flows").performScrollTo().assertIsDisplayed()
        back()
        action("Logbook").performScrollTo().performClick()
        compose.onNodeWithText("Measure cold starts.").performScrollTo().assertIsDisplayed()
        action("Session: Product discussion").performScrollTo().assertIsDisplayed()
        val voyage = action("Voyage: Startup latency").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertFalse(requests.any { it.kind in setOf("session.attach", "message.send", "navigator.save") }) }
        voyage.performClick()
        compose.onNodeWithText("Startup latency").assertIsDisplayed()
        back()
        voyage.assertIsDisplayed()
    }
}
