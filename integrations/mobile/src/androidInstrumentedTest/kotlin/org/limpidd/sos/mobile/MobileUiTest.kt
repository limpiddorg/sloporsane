package org.limpidd.sos.mobile

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

@RunWith(AndroidJUnit4::class)
class MobileUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun explanationFooterWaitsForExplicitExpansionAndReusesTheAnswer() {
        val metadata = obj("model" to "Fixture", "explain_changes" to "saved")
        val row = MessageRow("reply", "Done", obj("role" to "assistant", "metadata" to metadata), mode = "slop")
        val state = mutableStateOf(MobileState(Endpoints(), connected = true, session = obj("id" to "s1")))
        var requests = 0
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    MessageCard(row, explanation = state.value.changeExplanation(row) { turn ->
                        requests++
                        state.value = state.value.copy(explainingTurn = turn)
                    })
                }
            }
        }
        val action = compose.onNodeWithText("Explain changes")
        val bounds = action.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top >= 48.dp)
        assertTrue(bounds.right <= compose.onNodeWithText("Fixture").getUnclippedBoundsInRoot().left)
        action.performClick()
        action.assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(explainingTurn = "", changeExplanations = mapOf("saved" to "**Explanation**"))
        }
        compose.onNodeWithText("Explanation").assertDoesNotExist()
        action.performClick()
        compose.onNodeWithText("Explanation").assertIsDisplayed()
        action.performClick()
        compose.onNodeWithText("Explanation").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test
    fun implementationSettingsExplainEachChoiceAndOnlySaveExplicitly() {
        var saved: ImplementationDefaults? = null
        val open = mutableStateOf(true)
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    if (open.value) ImplementationSettings(ImplementationDefaults(), { open.value = false }) { saved = it }
                }
            }
        }
        compose.onNodeWithText("Start construction automatically", substring = true).assertExists()
        compose.onNodeWithText("Build all steps", substring = true).assertExists()
        compose.onNodeWithText("Review plan first").performScrollTo().performClick()
        compose.onNodeWithText("Review and adjust", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertNull(saved); open.value = true }
        compose.onNodeWithText("Step by step").performScrollTo().performClick()
        compose.onNodeWithText("Wait for your validation", substring = true).assertExists()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle { assertEquals(ImplementationDefaults(stepByStep = true), saved) }
    }

    @Test
    fun fileToolbarKeepsPagesAndActionsOnOneLine() {
        val pages = PdfPages()
        var downloaded = false
        var closed = false
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Column(Modifier.widthIn(max = 344.dp)) {
                        FileToolbar("long-survey-report.pdf", pages, { downloaded = true }, false) { closed = true }
                    }
                }
            }
        }
        val next = compose.onNodeWithContentDescription("Next page")
        val previous = compose.onNodeWithContentDescription("Previous page")
        val download = compose.onNodeWithContentDescription("Download file")
        val close = compose.onNodeWithContentDescription("Close file viewer")
        compose.onNodeWithContentDescription("Next file").assertDoesNotExist()
        compose.onNodeWithContentDescription("Previous file").assertDoesNotExist()
        next.assertDoesNotExist()
        compose.runOnIdle { pages.update(0, 2) }
        previous.assertIsNotEnabled()
        next.assertIsDisplayed().performClick()
        next.assertIsNotEnabled()
        val counter = compose.onNodeWithText("2 / 2").getUnclippedBoundsInRoot()
        for (button in listOf(previous, next, download, close)) {
            val bounds = button.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(bounds.top <= counter.top && bounds.bottom >= counter.bottom)
        }
        previous.performClick()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        download.performClick()
        close.performClick()
        compose.runOnIdle { assertTrue(downloaded && closed) }
    }

    private fun showFiles(files: List<ViewerFile>, index: Int) {
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    val open = fileViewer()
                    LaunchedEffect(Unit) { open(ViewerSelection(files, index)) }
                }
            }
        }
    }

    @Test
    fun groupedViewerKeepsFileAndPageNavigationIndependentAcrossFailuresAndCancelledReads() {
        val pdf = PdfDocument()
        val report = try {
            for (page in 1..2) pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(100, 300, page).create()))
            ByteArrayOutputStream().also { pdf.writeTo(it) }.toByteArray()
        } finally {
            pdf.close()
        }
        var cancelled = false
        val files = listOf(
            ViewerFile("slow.txt") { try { awaitCancellation() } finally { cancelled = true } },
            ViewerFile("long-survey-report.pdf") { report },
            ViewerFile("missing.png") { error("File unavailable") },
        )
        showFiles(files, 1)
        val dialog = compose.onNode(isDialog())
        val previous = compose.onNodeWithContentDescription("Previous file")
        val next = compose.onNodeWithContentDescription("Next file")
        val download = compose.onNodeWithContentDescription("Download file")
        val close = compose.onNodeWithContentDescription("Close file viewer")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Page 1 / 2").fetchSemanticsNodes().isNotEmpty() }
        val counter = compose.onNodeWithText("2 / 3").getUnclippedBoundsInRoot()
        for (button in listOf(previous, next, download, close)) {
            val bounds = button.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot()
            assertTrue(bounds.top <= counter.top && bounds.bottom >= counter.bottom)
        }
        val page = compose.onNodeWithText("Page 1 / 2").getUnclippedBoundsInRoot()
        assertTrue(page.top > counter.bottom)
        assertEquals((counter.left + counter.right).value, (page.left + page.right).value, 2f)
        compose.onNodeWithContentDescription("Previous page").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Next page").performClick().assertIsNotEnabled()
        dialog.performTouchInput { swipeUp(height * .7f, height * .3f) }
        compose.onNodeWithText("Page 2 / 2").assertIsDisplayed()
        compose.onNodeWithText("2 / 3").assertIsDisplayed()
        dialog.performTouchInput { swipeLeft(width * .8f, width * .2f) }
        compose.onNodeWithText("3 / 3").assertIsDisplayed()
        compose.onNodeWithText("File unavailable").assertIsDisplayed()
        compose.onNodeWithContentDescription("Next page").assertDoesNotExist()
        next.assertIsNotEnabled()
        download.assertIsNotEnabled()
        dialog.performTouchInput { swipeLeft(width * .8f, width * .2f) }
        compose.onNodeWithText("3 / 3").assertIsDisplayed()
        dialog.performTouchInput { swipeRight(width * .2f, width * .8f) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Page 1 / 2").fetchSemanticsNodes().isNotEmpty() }
        previous.performClick().assertIsNotEnabled()
        compose.onNodeWithText("1 / 3").assertIsDisplayed()
        download.assertIsNotEnabled()
        next.performClick()
        compose.onNodeWithText("2 / 3").assertIsDisplayed()
        compose.runOnIdle { assertTrue(cancelled) }
        close.performClick()
        dialog.assertDoesNotExist()
    }

    @Test
    fun groupedImageSwipesOnlyChangeFilesWhenFitted() {
        val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="
        val files = listOf(ViewerFile("sunset.png") { android.util.Base64.decode(pixel, android.util.Base64.DEFAULT) },
            ViewerFile("notes.md") { byteArrayOf() })
        showFiles(files, 0)
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("sunset.png").fetchSemanticsNodes().isNotEmpty() }
        val image = compose.onNodeWithContentDescription("sunset.png")
        image.performTouchInput {
            down(0, center.copy(x = width * .4f))
            down(1, center.copy(x = width * .6f))
            moveTo(0, center.copy(x = width * .2f))
            moveTo(1, center.copy(x = width * .8f))
            up(0)
            up(1)
        }
        image.performTouchInput { swipeLeft(width * .8f, width * .2f) }
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        compose.onNodeWithText("Fit").performClick()
        image.performTouchInput { swipeLeft(width * .8f, width * .2f) }
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        compose.onNodeWithText("Empty file").assertIsDisplayed()
    }

    @Test
    fun markdownTableAlignsCellsAndExpandsWithoutShowingSource() {
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Markdown("- [x] Done\n  - **Nested**\n\n| Key | Detail |\n|---|---|\n| A | **One** |\n| B | `Two` |")
                }
            }
        }
        compose.onNodeWithText("Nested").assertIsDisplayed()
        val header = compose.onNodeWithText("Detail").getUnclippedBoundsInRoot()
        val cell = compose.onNodeWithText("Two").getUnclippedBoundsInRoot()
        assertEquals(header.left, cell.left)
        compose.onNodeWithText("Expand table").performClick()
        compose.onNodeWithText("Close").assertIsDisplayed().performClick()
        compose.onNodeWithText("One").assertIsDisplayed()
    }

    @Test
    fun deletingWorktreeSessionsIsOptInAndNeedsLossConfirmation() {
        val plan = obj("targets" to listOf(obj("path" to "/repo/test")), "primary" to obj("path" to "/repo"),
            "conversations" to listOf(obj("title" to "Search layout", "remove" to false)))
        var confirmed = false
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { DeletionSheet(plan, emptyRecord, false, {}) { loss, delete -> confirmed = loss && delete } }
            }
        }
        compose.onNodeWithText("Delete sessions on those worktrees").assertIsOff().performClick()
        compose.onNodeWithContentDescription("Confirm deletion").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(confirmed) }
        compose.onNodeWithText("Search layout").assertExists()
        compose.onNodeWithContentDescription("Confirm permanent deletion").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(confirmed) }
    }

    @Test
    fun cancelAfterConversationDeletionKeepsTheWorktrees() {
        val plan = obj("targets" to listOf(obj("path" to "/repo/test", "dirty" to true)), "requiresLoss" to true)
        var cancelled = false
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    DeletionSheet(plan, emptyRecord, false, { cancelled = true }, sessionDeleted = true) { _, _ ->
                        error("Cancel must not confirm deletion")
                    }
                }
            }
        }
        compose.onNodeWithText("The conversation was deleted. Cancel to keep its worktrees.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Confirm deletion").performScrollTo().performClick()
        compose.onNodeWithText("Discard uncommitted changes?").assertExists()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(cancelled) }
    }

    @Test
    fun markdownLaysOutMathButKeepsCodeAndInvalidLatexLiteral() {
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { Markdown("Value \\(x^2\\), `\$x\$`, \\(\\invalidcommand\\)\n\\[\n\\frac{1}{2}\n\\]") }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Value", substring = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val boxes = layouts.single().placeholderRects.filterNotNull()
        assertEquals(2, boxes.size)
        assertTrue(boxes[1].top > boxes[0].top)
    }

    @Test
    fun swipeOpensAndClosesConversationsWithoutTheMenuButton() {
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithText("Sessions").assertIsDisplayed()
        compose.onRoot().performTouchInput { swipeLeft() }
        compose.onNodeWithContentDescription("Open conversations").assertIsDisplayed()
    }

    @Test
    fun opensOnAnEmptyChatAndNewReturnsToIt() {
        val chatLogo = compose.onNode(hasContentDescription("SOS") and
            hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)))
        chatLogo.assertIsDisplayed()
        compose.onNodeWithContentDescription("Context usage unavailable").assertIsDisplayed()
        compose.onNodeWithText("Message SOS").assertIsDisplayed()
        compose.onNodeWithContentDescription("Composer tools").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send message").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Sane").assertIsDisplayed()
        compose.onNodeWithText("Slop").assertDoesNotExist()
        compose.onNodeWithContentDescription("Jump to latest messages").assertDoesNotExist()
        compose.onNodeWithText("Daemons").assertDoesNotExist()
        compose.onNodeWithText("Actions").assertDoesNotExist()
        compose.onNodeWithText("SOS").assertDoesNotExist()
        val menu = compose.onNodeWithContentDescription("Open conversations")
        val tools = compose.onNodeWithContentDescription("Composer tools")
        assertTrue(menu.getUnclippedBoundsInRoot().left <= tools.getUnclippedBoundsInRoot().left)
        menu.performClick()
        compose.onNodeWithText("Daemon", substring = false).assertIsDisplayed()
        val newChat = compose.onNodeWithText("New session").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("New temporary chat").assertDoesNotExist()
        assertTrue(compose.onNodeWithText("Sessions").assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= newChat.getUnclippedBoundsInRoot().top)
        newChat.performClick()
        chatLogo.assertIsDisplayed()
    }

    @Test
    fun chatActionsScrollUnderTheSessionsHeadingOnANarrowDrawer() {
        val wire = FixtureWire(obj("session_watch" to true, "session_pins" to true, "temporary_chats" to true))
        val controller = wire.controller
        val historyBusy = mutableStateOf(false)
        val fresh = mutableListOf<Boolean>()
        wire.respond = { request ->
            if (request.kind == "session.list") wire.replies.trySend(obj("type" to "session.listed",
                "requestId" to request.str("requestId"), "sessions" to emptyList<Record>()))
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    val state = controller.state.collectAsState().value.copy(agentFlows = true, historyBusy = historyBusy.value)
                    SosTheme {
                        Box(Modifier.requiredWidth(320.dp)) {
                            ConversationsDrawer(true, true, state, controller, false, {}, {}, { fresh += it }, {}, {})
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("No saved sessions").fetchSemanticsNodes().isNotEmpty() }
            val chat = compose.onNodeWithText("New session")
            val temporary = compose.onNodeWithContentDescription("New temporary chat")
            val sessions = compose.onNodeWithText("Sessions")
            compose.onNodeWithText("More").assertIsDisplayed()
            compose.onNodeWithText("Pinned sessions").assertDoesNotExist()
            assertTrue(sessions.getUnclippedBoundsInRoot().bottom <= chat.getUnclippedBoundsInRoot().top)
            assertTrue(chat.getUnclippedBoundsInRoot().bottom <= compose.onNodeWithText("No saved sessions").getUnclippedBoundsInRoot().top)
            compose.runOnIdle { historyBusy.value = true }
            chat.assertIsNotEnabled()
            temporary.assertIsNotEnabled()
            compose.runOnIdle { historyBusy.value = false }
            compose.onNodeWithContentDescription("Conversation actions").performClick()
            compose.onNodeWithText("Select").performClick()
            chat.assertDoesNotExist()
            temporary.assertDoesNotExist()
            compose.onNodeWithText("Cancel").performClick()

            val pins = List(24) { obj("id" to "p$it", "title" to "Pin $it", "pinned" to true) }
            wire.replies.trySend(obj("type" to "sessions.changed", "catalogChanged" to true,
                "sessions" to pins + listOf(obj("id" to "recent", "title" to "Latest"))))
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Pinned sessions").fetchSemanticsNodes().isNotEmpty() }
            val flows = compose.onNode(hasText("Flows") and hasClickAction()).getUnclippedBoundsInRoot()
            val pinned = compose.onNodeWithText("Pinned sessions").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(flows.bottom <= pinned.top)
            assertTrue(pinned.bottom <= compose.onNodeWithText("Pin 0").getUnclippedBoundsInRoot().top)
            val more = compose.onNodeWithText("More").assertIsDisplayed().getUnclippedBoundsInRoot()
            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToKey("p23")
            val heading = sessions.assertIsDisplayed().getUnclippedBoundsInRoot()
            val normal = chat.assertIsDisplayed().getUnclippedBoundsInRoot()
            val icon = temporary.assertIsDisplayed().getUnclippedBoundsInRoot()
            val latest = compose.onNodeWithText("Latest").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(compose.onNodeWithText("Pin 23").getUnclippedBoundsInRoot().bottom <= heading.top)
            assertTrue(heading.bottom <= minOf(normal.top, icon.top))
            assertTrue(normal.right <= icon.left && icon.top < normal.bottom && normal.top < icon.bottom)
            assertTrue(maxOf(normal.bottom, icon.bottom) <= latest.top && latest.bottom <= more.top)
            assertEquals(more, compose.onNodeWithText("More").assertIsDisplayed().getUnclippedBoundsInRoot())
            chat.assertIsEnabled().performClick()
            temporary.assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals(listOf(false, true), fresh) }
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun compactDrawerFadesBeforeCollapsingAndRestoresAReopenedSessionImmediately() {
        val wire = FixtureWire(obj("session_watch" to true))
        val controller = wire.controller
        val clock = compose.mainClock
        val initial = "XYABC".map { obj("id" to "$it", "title" to "$it") }
        wire.respond = { request ->
            if (request.kind == "session.list") wire.replies.trySend(obj("type" to "session.listed",
                "requestId" to request.str("requestId"), "sessions" to initial))
        }
        fun update(title: String, opened: Long? = null) {
            val catalog = listOf(obj("id" to "D", "title" to "D")) + initial.dropLast(1) +
                obj("id" to "C", "title" to title, "lastOpenedAt" to opened)
            wire.replies.trySend(obj("type" to "sessions.changed", "catalogChanged" to true, "sessions" to catalog))
        }
        fun await(title: String) = compose.waitUntil(5_000) {
            clock.advanceTimeByFrame()
            compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
        }
        fun top(title: String) = compose.onNodeWithText(title).getUnclippedBoundsInRoot().top
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    val state = controller.state.collectAsState()
                    CompositionLocalProvider(LocalReducedMotion provides false) {
                        SosTheme { ConversationsDrawer(true, true, state.value, controller, false, {}, {}, {}, {}, {}) }
                    }
                }
            }
            await("C")
            val settled = top("More")
            clock.autoAdvance = false
            update("C")
            await("D")
            val full = top("More")
            assertTrue(full > settled)
            assertTrue(listOf("D", "X", "Y", "A", "B", "C", "More").map(::top).zipWithNext().all { (a, b) -> a < b })
            clock.advanceTimeBy(600)
            update("Renamed")
            await("Renamed")
            clock.advanceTimeBy(400)
            assertEquals(full, top("More"))
            clock.advanceTimeBy(650)
            assertTrue(top("More") > settled && top("More") < full)
            update("Reopened", System.currentTimeMillis())
            await("Reopened")
            assertEquals(full, top("More"))
            clock.advanceTimeBy(3000)
            compose.onAllNodesWithText("Reopened").assertCountEquals(1)
            compose.onNodeWithText("Reopened").assertIsEnabled()
            assertEquals(full, top("More"))
        } finally {
            clock.autoAdvance = true
            compose.runOnIdle { controller.close() }
        }
    }

    private fun withConversationDrawer(catalog: List<Record>, test: (FixtureWire) -> Unit) {
        val wire = FixtureWire(obj("session_watch" to true, "session_pins" to true))
        val controller = wire.controller
        var sessions = catalog
        wire.respond = { request ->
            fun reply(kind: String, vararg fields: Pair<String, Any?>) {
                wire.replies.trySend(obj("type" to kind, "requestId" to request.str("requestId"), *fields))
            }
            when (request.kind) {
                "session.list" -> reply("session.listed", "sessions" to sessions)
                "session.set_pinned" -> {
                    val id = request.str("sessionId")
                    val pinned = request.flag("pinned")
                    sessions = sessions.map { if (it.str("id") == id) Record(it + obj("pinned" to pinned)) else it }
                    reply("session.pinned", "sessionId" to id, "pinned" to pinned)
                    wire.replies.trySend(obj("type" to "sessions.changed", "catalogChanged" to true, "sessions" to sessions))
                }
                "session.attach" -> {
                    val id = request.str("sessionId")
                    reply("session.attach_started", "sessionId" to id, "session" to obj("id" to id), "messageCount" to 0, "purpose" to "page")
                    reply("session.attached", "sessionId" to id, "messageCount" to 0)
                }
                "btw.list" -> reply("btw.listed")
            }
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent { CompositionLocalProvider(LocalReducedMotion provides true) { MobileApp(controller) } }
            }
            compose.waitUntil(5_000) { controller.state.value.connected }
            compose.onNodeWithContentDescription("Open conversations").performClick()
            test(wire)
        } finally {
            compose.runOnUiThread { controller.close() }
        }
    }

    private fun awaitRow(matcher: SemanticsMatcher) {
        compose.waitUntil(5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private val projects = listOf("A", "B", "C").mapIndexed { i, id ->
        obj("id" to id, "title" to "Projet $id", "pinned" to (id == "B"),
            "lastUserMessageAt" to (12 - i) * 3_600_000L, "updatedAt" to (13 + i) * 3_600_000L)
    }

    private fun assertProjectOrder() {
        val dialog = hasAnyAncestor(isDialog())
        awaitRow(hasText("Projet C") and dialog)
        compose.onNode(hasText("Pinned sessions") and dialog).assertDoesNotExist()
        compose.onNode(hasText("Sessions") and dialog).assertDoesNotExist()
        val tops = projects.map { compose.onNode(hasText(it.str("title")) and dialog).getUnclippedBoundsInRoot().top }
        assertTrue(tops[0] < tops[1] && tops[1] < tops[2])
    }

    @Test
    fun moreKeepsAllPinnedSessionsInOrderAndOpensRowActionsSeparately() {
        val pinned = projects.reversed().map { Record(it + obj("pinned" to true)) }
        withConversationDrawer(pinned) { wire ->
            awaitRow(hasText("Projet B"))
            compose.onNodeWithText("More").performClick()
            assertProjectOrder()
            compose.onNode(hasContentDescription("More actions: Projet B") and hasAnyAncestor(isDialog())).performClick()
            for (action in listOf("Rename", "Tags", "Delete")) compose.onNodeWithText(action).assertIsDisplayed()
            compose.onNodeWithText("All sessions").assertIsDisplayed()
            assertEquals("", wire.controller.state.value.sessionId)
        }
    }

    @Test
    fun moreKeepsOrderThroughSearchPinsAndSelectionAndOpensEitherKindOfRow() {
        withConversationDrawer(projects.reversed()) { wire ->
            val dialog = hasAnyAncestor(isDialog())
            val search = compose.onNodeWithContentDescription("Search sessions")
            awaitRow(hasText("Projet A"))
            compose.onNodeWithText("Pinned sessions").assertIsDisplayed()
            compose.onNodeWithText("Sessions").assertIsDisplayed()
            assertTrue(compose.onNodeWithText("Projet B").getUnclippedBoundsInRoot().top <
                compose.onNodeWithText("Projet A").getUnclippedBoundsInRoot().top)
            compose.onNodeWithText("More").performClick()
            assertProjectOrder()
            search.performClick().performTextInput("Projet")
            assertProjectOrder()
            for ((action, next) in listOf("Unpin" to "Pin", "Pin" to "Unpin")) {
                compose.onNode(hasContentDescription("$action session: Projet B") and dialog).performClick()
                awaitRow(hasContentDescription("$next session: Projet B") and dialog)
                assertProjectOrder()
            }
            compose.onNode(hasContentDescription("Conversation actions") and dialog).performClick()
            compose.onNodeWithText("Select").performClick()
            compose.onNode(hasText("0 selected") and dialog).assertIsDisplayed()
            compose.onNode(hasText("Projet B") and dialog).performClick().assertIsOn()
            compose.onNode(hasText("1 selected") and dialog).assertIsDisplayed()
            compose.onNode(hasText("Cancel") and dialog).performClick()
            assertEquals("", wire.controller.state.value.sessionId)
            fun open(id: String) {
                compose.onNode(hasText("Projet $id") and dialog).performClick()
                compose.waitUntil(5_000) { wire.controller.state.value.sessionId == id }
                compose.onNodeWithText("All sessions").assertDoesNotExist()
                compose.onNodeWithContentDescription("Open conversations").assertIsDisplayed()
            }
            open("B")
            compose.onNodeWithContentDescription("Open conversations").performClick()
            awaitRow(hasText("Projet B"))
            compose.onNodeWithText("More").performClick()
            search.assert(hasText(""))
            assertProjectOrder()
            open("A")
        }
    }

    @Test
    fun moreSearchesAndScrollsTheWholeCatalogAndHandlesEmptyResults() {
        val pinned = obj("id" to "pin", "title" to "Pinned notes", "pinned" to true, "updatedAt" to 101)
        val idle = List(36) { i -> obj("id" to "s$i", "title" to "Task $i", "updatedAt" to 100 - i) }
        val hidden = obj("id" to "cache", "title" to "Offline cache", "tags" to listOf("mobile"))
        val sessions = listOf(pinned) + idle.reversed() + hidden
        withConversationDrawer(sessions) { wire ->
            val controller = wire.controller
            awaitRow(hasText("Task 0"))
            val scrollable = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
            compose.onNode(scrollable and hasAnyDescendant(hasText("Task 0"))).performScrollToKey("s4")
            compose.onNodeWithText("Task 4").assertIsDisplayed()
            compose.onNodeWithText("Task 5").assertDoesNotExist()
            compose.onNodeWithText("Offline cache").assertDoesNotExist()
            val search = compose.onNodeWithContentDescription("Search sessions")
            search.assertDoesNotExist()
            val more = compose.onNodeWithText("More")
            more.performClick()
            val dialog = hasAnyAncestor(isDialog())
            compose.onNode(hasText("New session") and dialog).assertDoesNotExist()
            awaitRow(hasText("Task 0") and dialog)
            search.assertIsDisplayed().assert(hasText(""))
            compose.onNode(hasContentDescription("Unpin session: Pinned notes") and dialog).assertIsDisplayed()
            val list = compose.onNode(scrollable and dialog)
            list.performScrollToKey("s5")
            compose.onNode(hasText("Task 5") and dialog).assertIsDisplayed()
            list.performScrollToIndex(19)
            compose.waitUntil(5_000) {
                list.performScrollToIndex(sessions.lastIndex)
                compose.onAllNodes(hasText("Offline cache") and dialog).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasText("Offline cache") and dialog).assertIsDisplayed()
            compose.onNode(hasText("Task 0") and dialog).assertDoesNotExist()
            list.performScrollToIndex(0)
            awaitRow(hasText("Task 0") and dialog)
            search.performClick().assertIsFocused().performTextInput("cachex")
            awaitRow(hasText("No matching sessions"))
            compose.onNodeWithContentDescription("Clear search").performClick()
            awaitRow(hasText("Task 0") and dialog)
            compose.onNode(hasContentDescription("Conversation actions") and dialog).performClick()
            compose.onNodeWithText("Filter by tag").performClick()
            compose.onNodeWithContentDescription("Add tag: mobile").performClick()
            awaitRow(hasText("Offline cache") and dialog)
            compose.onNodeWithContentDescription("Close all sessions").performClick()
            compose.onNodeWithText("All sessions").assertDoesNotExist()
            assertEquals("", controller.state.value.sessionId)
            awaitRow(hasText("Offline cache"))
            compose.onNodeWithText("Task 0").assertDoesNotExist()
            compose.onNodeWithContentDescription("Remove filter: mobile").performClick()
            awaitRow(hasText("Task 0"))
            more.performClick()
            search.assertIsDisplayed().assert(hasText("")).performClick().performTextInput("cache")
            awaitRow(hasText("Offline cache") and dialog)
            wire.replies.trySend(obj("type" to "sessions.changed", "catalogChanged" to true, "sessions" to idle))
            awaitRow(hasText("No matching sessions"))
            compose.onNodeWithContentDescription("Clear search").performClick()
            awaitRow(hasText("Task 0") and dialog)
            wire.replies.trySend(obj("type" to "sessions.changed", "catalogChanged" to true, "sessions" to emptyList<Record>()))
            awaitRow(hasText("No saved sessions") and dialog)
            search.performTextInput("cache")
            awaitRow(hasText("No matching sessions") and dialog)
            wire.replies.trySend(obj("type" to "sessions.changed", "catalogChanged" to true, "sessions" to sessions))
            awaitRow(hasText("Offline cache") and dialog)
            compose.onNode(hasText("Offline cache") and dialog).performClick()
            compose.waitUntil(5_000) { controller.state.value.sessionId == "cache" }
            compose.onNodeWithText("All sessions").assertDoesNotExist()
            compose.onNodeWithContentDescription("Open conversations").assertIsDisplayed()
        }
    }

    @Test
    fun moreSelectsTheOldConversationWhileItsHistoryAndTheNextCatalogArePending() {
        val info = obj("session_watch" to true)
        val wire = FixtureWire(info)
        val controller = wire.controller
        val sessions = List(6) { i -> obj("id" to "s$i", "title" to "Task $i", "updatedAt" to 100 - i) }
        var pending = emptyRecord
        var refresh = emptyRecord
        fun reply(request: Record, kind: String, vararg fields: Pair<String, Any?>) {
            wire.replies.trySend(obj("type" to kind, "requestId" to request.str("requestId"), *fields))
        }
        fun complete(request: Record) {
            val id = request.str("sessionId")
            val message = obj("id" to "m1", "role" to "user", "content" to listOf(obj("type" to "text", "text" to "Message in $id")))
            reply(request, "session.attach_started", "sessionId" to id, "session" to sessions.single { it.str("id") == id },
                "messageCount" to 1, "purpose" to "page")
            reply(request, "session.history_chunk", "sessionId" to id, "messageIndex" to 0, "partIndex" to 0,
                "last" to true, "data" to message.toString())
            reply(request, "session.attached", "sessionId" to id, "messageCount" to 1, "info" to info, "live" to obj("executing" to (id == "s0")))
        }
        wire.respond = { request ->
            when (request.kind) {
                "session.list" -> if (pending.isEmpty()) reply(request, "session.listed", "sessions" to sessions) else refresh = request
                "session.attach" -> if (request.str("sessionId") == "s0") complete(request) else pending = request
                "btw.list" -> reply(request, "btw.listed")
            }
        }
        fun awaitText(text: String) {
            compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        }
        fun chooseOld() {
            compose.onNodeWithText("More").performClick()
            awaitText("Task 5")
            compose.onNodeWithText("Task 5").performScrollTo().performClick()
        }
        try {
            compose.runOnIdle { controller.connect("Fixture", "wss://daemon.test", "0".repeat(64)) }
            compose.waitUntil(5_000) { controller.state.value.connected }
            compose.runOnIdle {
                controller.task { controller.attach("s0"); controller.editDraft("Draft in s0") }
                compose.activity.setContent { CompositionLocalProvider(LocalReducedMotion provides true) { MobileApp(controller) } }
            }
            awaitText("Draft in s0")
            val menu = compose.onNodeWithContentDescription("Open conversations")
            menu.performClick()
            awaitText("Task 0")
            compose.onNodeWithText("Task 5").assertDoesNotExist()
            chooseOld()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Task 0").assertIsSelected()
            compose.runOnIdle { assertTrue(pending.isEmpty()) }
            chooseOld()
            compose.onNodeWithText("Switch").performClick()
            val loading = compose.onNodeWithContentDescription("Loading conversation…")
            loading.assertIsDisplayed()
            compose.onNodeWithText("All sessions").assertDoesNotExist()
            compose.onNodeWithText("Message in s0").assertDoesNotExist()
            compose.onNodeWithText("Draft in s0").assertDoesNotExist()
            menu.performClick()
            awaitText("Task 5")
            compose.onNodeWithText("Task 0").assertIsNotSelected()
            compose.onNodeWithText("Task 5").assertIsSelected().assertIsNotEnabled()
            compose.runOnIdle {
                complete(pending)
                val refreshed = sessions.dropLast(1) + obj("id" to "s5", "title" to "Renamed task", "updatedAt" to 95)
                reply(refresh, "session.listed", "sessions" to refreshed)
            }
            awaitText("Renamed task")
            compose.onNodeWithText("Renamed task").assertIsSelected().assertIsEnabled().performClick()
            loading.assertDoesNotExist()
            compose.onNodeWithText("Message in s5").assertIsDisplayed()
            compose.onNodeWithText("Draft in s0").assertDoesNotExist()
            // A second drawer opening must not depend on another session.list response.
            menu.performClick()
            compose.onNodeWithText("Renamed task").assertIsDisplayed().assertIsSelected()
            compose.onNodeWithText("Task 1").performClick()
            loading.assertIsDisplayed()
            compose.runOnIdle {
                assertEquals("s1", pending.str("sessionId"))
                reply(pending, "request.failed", "error" to "Session not found")
            }
            awaitText("Session not found")
            loading.assertDoesNotExist()
            compose.onNodeWithText("Message in s5").assertIsDisplayed()
            menu.performClick()
            compose.onNodeWithText("Task 1").assertIsNotSelected()
            // The compact list is rebuilt asynchronously, and the error banner can push s5 off screen.
            val list = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and hasAnyDescendant(hasText("Task 1")))
            compose.waitUntil(5_000) { list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("s5") >= 0 }
            list.performScrollToKey("s5")
            compose.onNodeWithText("Renamed task").assertIsDisplayed().assertIsSelected()
        } finally { compose.runOnIdle { controller.close() } }
    }

    @Test
    fun drawerShowsInstalledVersionOnceBeforeSelectingADaemon() {
        compose.onNodeWithContentDescription("Open conversations").performClick()
        val settings = compose.onNodeWithContentDescription("Settings").getUnclippedBoundsInRoot()
        val version = compose.onNodeWithText(BuildConfig.VERSION_NAME).assertIsDisplayed().assertHasNoClickAction()
            .getUnclippedBoundsInRoot()
        val daemon = compose.onNodeWithText("Daemon").getUnclippedBoundsInRoot()
        assertTrue(settings.bottom <= version.top && version.bottom <= daemon.top)
        compose.onNodeWithText("New session").performClick()
        compose.onNodeWithContentDescription("Open conversations").performClick()
        compose.onAllNodesWithText(BuildConfig.VERSION_NAME).assertCountEquals(1)
    }

    @Test
    fun drawerOffersTheOfficialApkOnlyAfterConfirmation() {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        val endpoint = Endpoint("Workstation", "wss://example.test")
        val state = MobileState(Endpoints(endpoint.id, listOf(endpoint)), endpoint = endpoint.id)
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent {
                CompositionLocalProvider(LocalAndroidRelease provides AndroidRelease("1.2.3", "1.2.4"),
                    LocalUriHandler provides handler) {
                    SosTheme { ConversationsDrawer(true, true, state, controller, false, {}, {}, {}, {}, {}) }
                }
            }
        }
        val version = compose.onNodeWithText("1.2.3").assertHasNoClickAction().getUnclippedBoundsInRoot()
        val offer = compose.onNodeWithText("[1.2.4 available]")
        val bounds = offer.getUnclippedBoundsInRoot()
        assertTrue(version.top == bounds.top && version.right < bounds.left)
        offer.performClick()
        compose.onNodeWithText("Download SOS 1.2.4?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Download APK").assertDoesNotExist()
        assertTrue(opened.isEmpty())
        offer.performClick()
        compose.onNodeWithText("Download APK").performClick()
        compose.onNodeWithText("Workstation").assertIsDisplayed()
        assertEquals(listOf("https://github.com/limpiddorg/sloporsane/releases/latest/download/sos-android.apk"), opened)
    }

    @Test
    fun daemonMenuAddsWithoutOpeningManagement() {
        compose.onNodeWithContentDescription("Open conversations").performClick()
        compose.onNodeWithText("Daemon").performClick()
        compose.onNodeWithText("Manage daemons").assertDoesNotExist()
        compose.onNodeWithText("Add daemon").performClick()
        compose.onNodeWithText("Daemon connections").assertDoesNotExist()
        compose.onNodeWithText("Portal URL", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Username", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Connection name", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Sign in").assertIsNotEnabled()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertIsDisplayed()
        compose.onNodeWithText("Direct").performClick()
        compose.onNodeWithText("Connection name").assertIsDisplayed()
        compose.onNodeWithText("Daemon URL").assertIsDisplayed()
        compose.onNodeWithText("Daemon token", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertIsDisplayed()
    }

    @Test
    fun localVoiceSettingsAreAvailableBeforeConnecting() {
        compose.onNodeWithContentDescription("Open conversations").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Voice").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Whisper", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Nemotron 3.5 Q4").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Automatic").assertHasNoClickAction()
        compose.onNodeWithText("Voice dictation").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithContentDescription("Close Voice").performScrollTo().performClick()
        compose.onNodeWithText("Dictation off").assertIsDisplayed()
        compose.onNodeWithText("Voice").performClick()
        compose.onNodeWithText("Voice dictation").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithContentDescription("Close Voice").performScrollTo().performClick()
        compose.onNodeWithText("Settings").assertIsDisplayed()
    }

    @Test
    fun liveDictationShowsTheWaveformOnlyWhileListening() {
        val live = Recording()
        var cancelled = false
        val dictation = Dictation(live, true, {}) { cancelled = true }
        compose.runOnIdle {
            compose.activity.setContent { SosTheme { dictation.LiveDraft(TextFieldValue()) } }
        }
        val waveform = compose.onNodeWithContentDescription("Microphone level")
        val stop = compose.onNodeWithContentDescription("Stop and transcribe")
        compose.onNodeWithText("Opening microphone…").assertIsDisplayed()
        waveform.assertDoesNotExist()
        stop.assertDoesNotExist()
        compose.runOnIdle {
            live.phase = Recording.Phase.Listening
            live.level = .8f
            live.transcript = Transcript(tentative = "Preview")
        }
        compose.onNodeWithText("Preview").assertIsDisplayed()
        val label = compose.onNodeWithText("Listening…").assertIsDisplayed().getUnclippedBoundsInRoot()
        val wave = waveform.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(wave.right <= label.left && wave.top < label.bottom && wave.bottom > label.top)
        stop.performClick()
        compose.runOnIdle {
            assertTrue(live.stop.isCompleted)
            live.phase = Recording.Phase.Finishing
        }
        compose.onNodeWithText("Finishing…").assertIsDisplayed()
        waveform.assertDoesNotExist()
        stop.assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertTrue(cancelled) }
    }

    @Test
    fun settingsAreAccessibleDuringExecutionButNotOfflineOrWhileLoading() {
        val info = obj("configuration_workspace" to "/repo/studio", "workspace" to "/repo/checkout",
            "permission_mode" to "auto", "permission_confidence" to 85, "permission_check_version" to 1,
            "provider" to "openai", "model" to "example-model")
        val state = mutableStateOf(MobileState(Endpoints(), info = info))
        var opened: Screen? = null
        var memoryOpened = false
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { SettingsSheet(state.value, {}, { opened = it }, { memoryOpened = true }) { _, _ -> emptyRecord } }
            }
        }
        compose.onNodeWithText("Memory").assertIsNotEnabled()
        for (page in listOf(Screen.MCPS, Screen.PERMISSIONS, Screen.PROVIDERS)) {
            compose.onNodeWithText(page.title).assertIsNotEnabled()
        }
        compose.runOnIdle { state.value = state.value.copy(connected = true, historyBusy = true) }
        compose.onNodeWithText("Permissions").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Loading conversation…").assertIsDisplayed()
        compose.onNodeWithText("Loading conversation…").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(historyBusy = false, work = Work.RUNNING) }
        compose.onNodeWithContentDescription("Loading conversation…").assertDoesNotExist()
        compose.onNodeWithText("Memory").performClick()
        compose.runOnIdle { assertTrue(memoryOpened) }
        for (page in listOf(Screen.MCPS, Screen.PERMISSIONS, Screen.PROVIDERS)) {
            compose.onNodeWithText(page.title).performClick()
            compose.runOnIdle { assertEquals(page, opened) }
        }
        compose.runOnIdle { state.value = state.value.copy(work = Work.IDLE) }
        compose.onNodeWithText("Tools for studio").assertIsDisplayed()
        compose.onNodeWithText("OpenAI · example-model").assertIsDisplayed()
        compose.onNodeWithText("AI Check · 85%").performClick()
        compose.runOnIdle { assertEquals(Screen.PERMISSIONS, opened) }
    }

    @Test
    fun subsessionSettingsKeepDepthWhenDisabled() {
        val state = mutableStateOf(MobileState(Endpoints(), connected = true,
            info = obj("subsessions_enabled" to true, "max_subsession_depth" to 1)))
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    SettingsSheet(state.value, {}, {}, {}) { field, value ->
                        val info = state.value.info
                        state.value = state.value.copy(info = obj(
                            "subsessions_enabled" to if (field == "enabled") value else info.flag("subsessions_enabled"),
                            "max_subsession_depth" to if (field == "max_depth") value else info.long("max_subsession_depth")))
                        emptyRecord
                    }
                }
            }
        }
        val depth = compose.onNode(hasSetTextAction())
        depth.performTextReplacement("0")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        depth.performTextReplacement("42")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        val toggle = compose.onNodeWithText("Subsessions")
        compose.onNodeWithText("50 parallel tasks per agent", substring = true).assertExists()
        toggle.performScrollTo().assertIsOn().performClick()
        depth.assertDoesNotExist()
        toggle.assertIsOff().performClick()
        depth.assert(hasText("42"))
    }

    @Test
    fun connectedMcpCanHaveDisabledToolsAndChangingThemDoesNotDisconnect() {
        val server = obj("name" to "Studio", "state" to "connected", "scope" to "workspace", "tool_count" to 1,
            "config" to obj("type" to "http", "enabled" to false))
        var disconnected = false
        var enabled = false
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { McpServer(server, interactive = true, onConnection = { disconnected = true }, onEnable = { enabled = it }) }
            }
        }
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithContentDescription("Tools for Studio").assertIsOff().performClick()
        compose.runOnIdle { assertTrue(enabled); assertFalse(disconnected) }
        compose.onNodeWithText("Disconnect").performClick()
        compose.runOnIdle { assertTrue(disconnected) }
    }

    @Test
    fun savedPortalShowsTheAccountAndOriginWithoutARenameField() {
        val activity = compose.activity
        val profile = Endpoint("", "wss://worker.test/sos", portal = PortalAccount("https://portal.test", "alice"))
        val state = MobileState(Endpoints(profile.id, listOf(profile)), endpoint = profile.id, connected = true)
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { ConnectionEditor(profile, state, controller, {}, {}) } }
        }
        compose.onNodeWithText("Alice").assertIsDisplayed()
        compose.onNodeWithText("https://portal.test").assertIsDisplayed()
        compose.onNodeWithText("Connection name", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Sign in").assertIsNotEnabled()
        compose.onNodeWithText("Disconnect").assertIsDisplayed()
    }

    private fun showDiscussion(
        state: MobileState, modifier: Modifier = Modifier, microphone: Microphone? = null,
        registryOwner: ActivityResultRegistryOwner = compose.activity, onFolders: () -> Unit = {},
    ): MobileController {
        val activity = compose.activity
        return compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent {
                val live = controller.state.collectAsState()
                MaterialTheme(colorScheme = SosColors) {
                    CompositionLocalProvider(LocalMicrophone provides microphone, LocalActivityResultRegistryOwner provides registryOwner) {
                        Box(modifier) {
                            DiscussionScreen(state, controller, command = { false }, onParent = {}, onSide = {},
                                onConnect = {}, onSessions = {}, locate = null, consumeLocate = {},
                                currentDraft = { live.value.draft }, onFolders = onFolders)
                        }
                    }
                }
            }
            controller
        }
    }

    @Test
    fun objectivePlanStillShowsItsStackAndSettingsOnlyWhenExpanded() {
        val answer = obj("id" to "answer", "role" to "assistant", "content" to listOf(obj("type" to "text", "text" to "Ready.")))
        val objective = obj("id" to "goal", "objective_stack" to "Kotlin", "content" to listOf(obj("type" to "text", "text" to "Improve search.")))
        val turn = obj("message_id" to "answer", "objective_id" to "goal", "updated" to true)
        showDiscussion(MobileState(Endpoints(), connected = true, session = obj("id" to "discussion"), records = listOf(answer),
            info = obj("objective_plans" to listOf(objective), "objective_plan_turns" to listOf(turn))))
        val fold = compose.onNodeWithText("Objective plan · updated")
        val settings = compose.onNodeWithContentDescription("Implementation settings")
        compose.onNodeWithText("Implementation plan").assertDoesNotExist()
        settings.assertDoesNotExist()
        fold.performClick()
        compose.onNodeWithText("Improve search.").assertExists()
        compose.onNodeWithText("Kotlin").assertExists()
        compose.onNodeWithText("Implement").assertIsEnabled()
        settings.assertExists()
        fold.performClick()
        settings.assertDoesNotExist()
    }

    private fun implementationPlan(id: String, markdown: String) = obj("id" to id, "role" to "assistant",
        "content" to listOf(obj("type" to "text", "text" to markdown)), "implementation_plan" to obj("steps" to emptyList<Record>()))

    @Test
    fun implementationPlanFoldsBelowItsAnswerWithoutTakingTheDraft() {
        val plan = implementationPlan("plan", "**Review the release**")
        val answer = obj("id" to "answer", "role" to "assistant", "content" to listOf(obj("type" to "text", "text" to "Ready for review.")))
        val next = obj("id" to "later", "role" to "user", "content" to listOf(obj("type" to "text", "text" to "A follow-up")))
        showDiscussion(MobileState(Endpoints(), connected = true, session = obj("id" to "branch"), records = listOf(answer, plan, next),
            info = obj("implementation_view" to true, "implementation_plan" to plan, "implementation_plan_ready" to false)),
            Modifier.requiredWidth(320.dp).imePadding())
        val fold = compose.onNodeWithText("Implementation plan")
        val header = fold.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(header.bottom - header.top >= 44.dp)
        assertTrue(header.right - header.left >= 250.dp)
        assertTrue(compose.onNodeWithText("Ready for review.").getUnclippedBoundsInRoot().bottom <= header.top)
        assertTrue(header.bottom <= compose.onNodeWithText("A follow-up").getUnclippedBoundsInRoot().top)
        compose.onNodeWithText("Read implementation plan").assertDoesNotExist()
        val body = compose.onNodeWithText("Review the release")
        val start = compose.onNodeWithText("Implement")
        body.assertDoesNotExist()
        start.assertDoesNotExist()
        val composer = compose.onNode(hasSetTextAction())
        composer.performClick().performTextInput("Keep this draft")
        composer.assertIsFocused().assertTextEquals("Keep this draft")
        // The system keyboard resizes the timeline outside Compose's test clock.
        val window = compose.activity.window.decorView
        if (window.resources.configuration.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_NO) {
            compose.waitUntil(5_000) {
                compose.runOnIdle { ViewCompat.getRootWindowInsets(window)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
            }
        }
        // With the keyboard open, Jump to latest messages can overlap the center of the row.
        fun tapChevron() = fold.performScrollTo().assertIsDisplayed().performTouchInput {
            click(center.copy(x = right - 12.dp.toPx()))
        }
        tapChevron()
        compose.onNode(isDialog()).assertDoesNotExist()
        body.assertExists()
        start.assertIsNotEnabled()
        composer.assertIsFocused().assertTextEquals("Keep this draft")
        tapChevron()
        body.assertDoesNotExist()
        start.assertDoesNotExist()
        composer.assertIsFocused().performTextInput(".")
        composer.assertTextEquals("Keep this draft.")
    }

    @Test
    fun longImplementationPlanScrollsWithHistoryAndArchivesStayReadOnly() {
        val plan = implementationPlan("plan", "**First step**\n\n" + "Describe the change.\n".repeat(100) + "\nFinal check")
        fun state(archive: Boolean) = MobileState(Endpoints(), connected = true, session = obj("id" to "branch"),
            info = obj("implementation_view" to true, "implementation_plan" to plan, "implementation_plan_ready" to true,
                "implementation_archive" to archive))
        val answer = obj("id" to "answer", "role" to "assistant", "content" to listOf(obj("type" to "text", "text" to "Ready for review.")))
        showDiscussion(state(false).copy(records = listOf(answer)), Modifier.requiredWidth(320.dp))
        val fold = compose.onNodeWithText("Implementation plan")
        val composer = compose.onNode(hasSetTextAction())
        val draft = composer.assertIsDisplayed().getUnclippedBoundsInRoot()
        fold.performTouchInput { click(center) }
        compose.onNodeWithText("First step").assertIsDisplayed()
        compose.onNodeWithContentDescription("Jump to latest messages").assertIsDisplayed().performClick()
        compose.onNodeWithText("Final check").assertIsDisplayed()
        val start = compose.onNodeWithText("Implement")
        assertTrue(start.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot().bottom <= draft.top)
        assertEquals(draft, composer.assertIsDisplayed().getUnclippedBoundsInRoot())

        showDiscussion(state(true).copy(records = listOf(plan)))
        fold.performClick()
        compose.onNodeWithText("First step").assertIsDisplayed()
        compose.onNodeWithText("Archived implementation · Read only").assertIsDisplayed()
        start.assertDoesNotExist()
        composer.assertDoesNotExist()
    }

    @Test
    fun onlyTheCurrentImplementationPlanCanStartWithTheSavedPace() {
        val wire = FixtureWire(emptyRecord)
        val controller = wire.controller
        val starts = mutableListOf<Record>()
        wire.respond = { request ->
            if (request.kind == "session.attach") {
                val id = request.str("requestId")
                wire.replies.trySend(obj("type" to "session.attach_started", "requestId" to id, "sessionId" to "branch",
                    "session" to obj("id" to "branch", "discussion_id" to "parent"), "purpose" to "page", "messageCount" to 0))
                wire.replies.trySend(obj("type" to "session.attached", "requestId" to id, "sessionId" to "branch",
                    "info" to obj("implementation_view" to true), "messageCount" to 0))
            } else if (request.kind == "implementation.start") starts.add(request)
        }
        fun publish(plan: Record) {
            wire.replies.trySend(obj("type" to "execution.completed", "messages" to listOf(plan),
                "info" to obj("implementation_plan" to plan, "implementation_plan_ready" to true)))
            compose.waitUntil(5_000) { controller.state.value.records.lastOrNull() == plan }
        }
        try {
            compose.runOnIdle { controller.connect("Fixture", "wss://daemon.test", "0".repeat(64)) }
            compose.waitUntil(5_000) { controller.state.value.connected }
            compose.runOnIdle {
                controller.saveImplementationDefaults(ImplementationDefaults(reviewFirst = true, stepByStep = true))
                controller.task { controller.attach("branch") }
                compose.activity.setContent {
                    SosTheme {
                        DiscussionScreen(controller.state.collectAsState().value, controller, command = { false }, onParent = {},
                            onSide = {}, onConnect = {}, onSessions = {}, locate = null, consumeLocate = {})
                    }
                }
            }
            compose.waitUntil(5_000) { controller.state.value.implementationView }
            val generate = compose.onNodeWithText("Generate implementation plan")
            generate.assertIsDisplayed().assertIsEnabled()
            val fold = compose.onNodeWithText("Implementation plan")
            fold.assertDoesNotExist()
            publish(implementationPlan("plan-1", "First version"))
            generate.assertDoesNotExist()
            fold.performClick()
            compose.onNodeWithText("First version").assertIsDisplayed()
            wire.replies.trySend(obj("type" to "message.accepted", "turnRequestId" to "revision"))
            compose.waitUntil(5_000) { controller.state.value.busy }
            compose.onNodeWithText("Implement").assertIsNotEnabled()
            publish(implementationPlan("plan-2", "**Revised version**"))
            compose.onAllNodesWithText("Implementation plan").assertCountEquals(1)
            compose.onNodeWithText("First version").assertDoesNotExist()
            compose.onNodeWithText("Revised version").assertDoesNotExist()
            fold.performClick()
            compose.onNodeWithText("Revised version").assertIsDisplayed()
            compose.runOnIdle { assertTrue(starts.isEmpty()) }
            compose.onNodeWithText("Implement").performClick()
            compose.runOnIdle {
                assertEquals("branch", starts.single().str("sessionId"))
                assertEquals("step_by_step", starts.single().str("pace"))
            }
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun composerOffersOnlyImageAndFilePickersAndCanRetryAfterCancellation() {
        val activity = compose.activity
        val launches = mutableListOf<Intent>()
        val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                launches += contract.createIntent(activity, input)
                assertTrue(dispatchResult(requestCode, Activity.RESULT_CANCELED, null))
            }
        }
        val controller = showDiscussion(MobileState(Endpoints(), connected = true), registryOwner = registry)
        val tools = compose.onNodeWithContentDescription("Composer tools")
        val actions = compose.onAllNodes(hasAnyAncestor(isPopup()) and hasClickAction())
        fun pick(index: Int, draft: Draft): Intent {
            tools.assertIsEnabled().performClick()
            actions.assertCountEquals(2)
            actions[0].assertTextEquals("Attach image")
            actions[1].assertTextEquals("Attach file")
            actions[index].assertIsDisplayed().performClick()
            actions.assertCountEquals(0)
            return compose.runOnIdle {
                assertEquals(draft, controller.state.value.draft)
                assertEquals("", controller.state.value.failure)
                launches.single().also { launches.clear() }
            }
        }
        val photoAction = if (PickVisualMedia.isPhotoPickerAvailable(activity)) {
            PickVisualMedia().createIntent(activity, PickVisualMediaRequest(PickVisualMedia.ImageOnly)).action
        } else Intent.ACTION_PICK
        fun checkPickers(draft: Draft) {
            compose.onNodeWithContentDescription("Draft actions", useUnmergedTree = true).assertDoesNotExist()
            val image = pick(0, draft)
            assertEquals(photoAction, image.action)
            assertEquals("image/*", image.type)
            val document = pick(1, draft)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, document.action)
            assertEquals("*/*", document.type)
            assertEquals(listOf("*/*"), document.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
        }
        compose.onNodeWithText("Message SOS").assertIsDisplayed()
        val send = compose.onNodeWithContentDescription("Send message")
        send.assertIsNotEnabled()
        checkPickers(Draft())
        val file = documentAsset("notes.txt", "text/plain", "Notes".encodeToByteArray())
        val draft = Draft("Keep this", listOf(file))
        val field = compose.onNode(hasSetTextAction())
        field.performClick().performTextInput(draft.text)
        field.assertTextEquals(draft.text)
        send.assertIsEnabled()
        compose.runOnIdle { controller.addAttachment(file) }
        checkPickers(draft)
    }

    @Test
    fun editingALongDraftFromItsPreviewUpdatesTheComposer() {
        showDiscussion(MobileState(Endpoints(), connected = true))
        val text = "Long draft. ".repeat(20)
        val field = compose.onNode(hasSetTextAction())
        field.performClick().performTextInput(text)
        compose.onNodeWithText("Preview draft · ${text.length} characters").performClick()
        compose.onNodeWithText("Draft preview").assertIsDisplayed()
        compose.onNodeWithText("Edit").performClick()
        compose.onNode(hasAnyAncestor(isDialog()) and hasSetTextAction())
            .assert(hasText(text)).performTextReplacement("Updated draft")
        compose.onNodeWithText("Keep draft").performClick()
        field.assertTextEquals("Updated draft")
    }

    @Test
    fun removingAnAttachmentFromItsChipKeepsTheRestOfTheDraft() {
        val activity = compose.activity
        val image = File(activity.cacheDir, "layout.png")
        val file = File(activity.cacheDir, "notes.txt")
        val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                val selection = if (contract is PickVisualMedia) image else file
                dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(Uri.fromFile(selection)))
            }
        }
        val controller = showDiscussion(MobileState(Endpoints(), connected = true), registryOwner = registry)
        compose.runOnIdle { controller.editDraft("Keep this") }
        try {
            image.writeBytes(android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAABAAAAAJCAIAAAC0SDtlAAAAFElEQVR4nGN4eSSLJMQwqmFQaAAAjQ4tAP4pe/sAAAAASUVORK5CYII=", 0))
            file.writeText("Notes")
            for ((index, label) in listOf("Attach image", "Attach file").withIndex()) {
                compose.onNodeWithContentDescription("Composer tools").performClick()
                compose.onNodeWithText(label).performClick()
                compose.waitUntil(5_000) { controller.state.value.draft.attachments.size == index + 1 }
            }
        } finally {
            image.delete()
            file.delete()
        }
        compose.onNodeWithText(file.name).assertIsDisplayed().performClick()
        compose.onNodeWithText("Annotate").assertDoesNotExist()
        compose.onNodeWithText("Notes").assertIsDisplayed()
        compose.onNodeWithText("Remove").performClick()
        compose.onNodeWithText(file.name).assertDoesNotExist()
        compose.runOnIdle { assertEquals(image.name, controller.state.value.draft.images.single().name) }
        compose.onNodeWithText(image.name).assertIsDisplayed().performClick()
        compose.onNodeWithText("Annotate").assertIsDisplayed().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(image.name, controller.state.value.draft.images.single().name) }
        compose.onNodeWithText("Remove").performClick()
        compose.onNodeWithText(image.name).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertTextEquals("Keep this")
        compose.runOnIdle { assertEquals(Draft("Keep this"), controller.state.value.draft) }
    }

    @Test
    fun conversationStackOpensSecondOfThreeWithoutExtraReadOrDuplicateLinks() {
        val wire = FixtureWire(obj("workspace" to "/fixture"))
        val controller = wire.controller
        val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="
        val paths = mutableListOf<String>()
        val text = "Before [One](one.png) ![Two](two.png) [Three](three.png) After"
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
            }
            compose.waitUntil(5_000) { controller.state.value.connected }
            compose.runOnIdle {
                controller.editDraft("Start")
                controller.submit()
                wire.replies.trySend(obj("type" to "message.accepted", "requestId" to wire.request.str("requestId"),
                    "session" to obj("id" to "s1")))
                val reply = obj("id" to "reply", "role" to "assistant", "content" to listOf(obj("type" to "text", "text" to text)))
                wire.replies.trySend(obj("type" to "harness.message_arrived", "messages" to listOf(reply)))
                wire.respond = { request ->
                    if (request.kind == "workspace.file") {
                        assertEquals("s1", request.str("sessionId"))
                        paths += request.str("path")
                        wire.replies.trySend(obj("type" to "workspace.file_chunk", "requestId" to request.str("requestId"),
                            "size" to 68, "device" to 1, "inode" to 2, "mtime" to 3, "data" to pixel))
                    }
                }
                compose.activity.setContent {
                    CompositionLocalProvider(LocalReducedMotion provides true) { MobileApp(controller) }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Two") and hasContentDescription("Image preview")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodesWithText("Two").assertCountEquals(1)
            compose.onNodeWithText("2 of 3").assertIsDisplayed()
            val first = compose.onNodeWithText("One").getUnclippedBoundsInRoot()
            val second = compose.onNodeWithText("Two").getUnclippedBoundsInRoot()
            assertTrue(first.top < second.top && first.bottom > second.top)
            assertTrue(compose.onNodeWithText("Before", substring = true).getUnclippedBoundsInRoot().bottom <= first.top)
            assertTrue(compose.onNodeWithText("After", substring = true).getUnclippedBoundsInRoot().top > second.bottom)
            compose.onNodeWithText("Two").performClick()
            compose.onNodeWithText("two.png").assertIsDisplayed()
            compose.onNodeWithText("2 / 3").assertIsDisplayed()
            compose.onNodeWithContentDescription("Next file").performClick()
            compose.onNodeWithText("3 / 3").assertIsDisplayed()
            compose.onNodeWithContentDescription("Close file viewer").performClick()
            compose.runOnIdle { controller.editDraft("Look here") }
            compose.onNodeWithText("Two").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Annotate").fetchSemanticsNodes().isNotEmpty() }
            // Both opens reuse the visible thumbnail. Focusing the draft later can scroll it out of the cache.
            compose.runOnIdle { assertEquals(1, paths.count { it == "two.png" }) }
            compose.onNodeWithText("Annotate").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Draw on two.png").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Draw on two.png").performTouchInput { click(center) }
            compose.onNodeWithText("Add to message").performClick()
            compose.waitUntil(5_000) { controller.state.value.draft.images.size == 1 }
            compose.onNodeWithContentDescription("Close file viewer").assertDoesNotExist()
            val composer = compose.onNode(hasSetTextAction() and hasText("Look here"))
            composer.assertIsFocused().assertTextEquals("Look here")
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Attached image thumbnail").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("two-annotated.png").performClick()
            compose.onNodeWithText("Edit annotation").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Draw on two.png").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Undo").assertIsEnabled().performClick()
            compose.onNodeWithText("Save changes").performClick()
            compose.waitUntil(5_000) { controller.state.value.draft.images.single().annotation?.previous?.strokes?.isEmpty() == true }
            compose.onNodeWithText("two-annotated.png").assertIsDisplayed()
            composer.assertIsFocused().assertTextEquals("Look here")
            compose.runOnIdle {
                val original = requireNotNull(controller.state.value.draft.images.single().annotation).bytes
                assertEquals(pixel, android.util.Base64.encodeToString(original, android.util.Base64.NO_WRAP))
            }
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun pendingPreviewExpandsAboveTheDraftAndHasASeparateRecallAction() {
        val image = ImageAsset("layout.png", "image/png", "AAAA", 3)
        val queued = Draft("Check landscape mode too.", listOf(image))
        showDiscussion(MobileState(Endpoints(), connected = true, work = Work.RUNNING, queued = queued, queueId = "q"))
        val banner = compose.onNodeWithText("Pending")
        val field = compose.onNode(hasSetTextAction())
        assertTrue(banner.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= field.getUnclippedBoundsInRoot().top)
        compose.onNodeWithContentDescription("Move pending message back to draft").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(image.name).assertDoesNotExist()
        banner.performClick()
        compose.onNodeWithText(image.name, useUnmergedTree = true).assertIsDisplayed()
        banner.performClick()
        compose.onNodeWithText(image.name).assertDoesNotExist()
        compose.onNodeWithText("Draft next message").assertIsDisplayed()
    }

    @Test
    fun liveDesktopFollowsMessagesAndExitsFullScreenBackToThePreview() {
        val wire = FixtureWire(obj("desktop_view" to true))
        val controller = wire.controller
        val png = "iVBORw0KGgoAAAANSUhEUgAAABAAAAAJCAIAAAC0SDtlAAAAFElEQVR4nGN4eSSLJMQwqmFQaAAAjQ4tAP4pe/sAAAAASUVORK5CYII="
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
            }
            compose.waitUntil(5_000) { controller.state.value.connected }
            compose.runOnIdle {
                controller.editDraft("Start")
                controller.submit()
                assertEquals("message.send", wire.request.kind)
                wire.replies.trySend(obj("type" to "message.accepted", "requestId" to wire.request.str("requestId"),
                    "session" to obj("id" to "s1")))
                compose.activity.setContent {
                    CompositionLocalProvider(LocalReducedMotion provides true) { MobileApp(controller) }
                }
            }
            fun reply(action: String) = compose.runOnIdle {
                assertEquals("desktop.view", wire.request.kind)
                assertEquals(action, wire.request.str("action"))
                wire.replies.trySend(obj("type" to "desktop.view", "requestId" to wire.request.str("requestId"),
                    "sessionId" to "s1", "active" to true, "desktopId" to "desk", "width" to 16, "height" to 9, "data" to png))
            }
            reply("status")
            val row = compose.onNodeWithText("Desktop is open")
            row.assertIsDisplayed().assert(withStatus("Collapsed"))
            compose.runOnIdle {
                controller.editDraft("Keep this")
                wire.replies.trySend(obj("type" to "harness.message_arrived", "messages" to listOf("First", "Second").map {
                    obj("id" to it, "role" to "assistant", "content" to listOf(obj("type" to "text", "text" to it)))
                }))
            }
            compose.onAllNodesWithText("Desktop is open").assertCountEquals(1)
            assertTrue(row.getUnclippedBoundsInRoot().top >= compose.onNodeWithText("Second").getUnclippedBoundsInRoot().bottom)
            row.performClick()
            reply("frame")
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Live desktop").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Full screen").performClick()
            compose.onNodeWithContentDescription("Exit full screen").performClick()
            compose.onNodeWithContentDescription("Live desktop").assertIsDisplayed()
            row.performClick()
            compose.onNodeWithContentDescription("Live desktop").assertDoesNotExist()
            compose.runOnIdle { assertEquals("Keep this", controller.state.value.draft.text) }
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun tappingSharedScreenshotOpensTheDownloadedPngWithoutAnotherRequest() {
        val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a6a0AAAAASUVORK5CYII="
        val rows = project(listOf(obj("id" to "group", "role" to "activity", "count" to 1, "desktopImages" to listOf("first"))))
        var requests = 0
        val load: suspend () -> ImageAsset = {
            requests++
            ImageAsset("Desktop screenshot.png", "image/png", pixel, 68)
        }
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    val open = fileViewer()
                    SharedScreenshot(1, enabled = true, load = load) { preview ->
                        rows.turnSelection("group", 0, MarkdownCache(), screenshot = { load() }, preview = preview)?.let(open)
                    }
                }
            }
        }
        compose.onNodeWithText("Desktop screenshot.png").assertDoesNotExist()
        compose.onNodeWithText("Open screenshot 1").assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText("Desktop screenshot.png").assertIsDisplayed()
        compose.onNodeWithContentDescription("Next file").assertDoesNotExist()
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Download file").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Close file viewer").performClick()
        compose.onNodeWithText("Open screenshot 1").assertIsDisplayed()
        assertEquals(1, requests)
    }

    @Test
    fun sharedExportsHaveThreeThumbnailTargetsAndNoExtraFilePagesLiveAndOnResume() {
        val ids = listOf("first", "second", "third")
        val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="
        val image = ImageAsset("Desktop screenshot.png", "image/png", pixel, 68)
        val live = obj("role" to "tool", "id" to "live", "content" to ids.map { id ->
            obj("type" to "tool_result", "callId" to id,
                "metadata" to obj("desktop_image" to id, "desktop_save_path" to "$id.png"))
        })
        val saved = obj("role" to "activity", "id" to "saved", "count" to 3, "desktopImages" to ids,
            "desktopSavePaths" to ids.map { "$it.png" })
        val reply = obj("role" to "assistant", "id" to "reply", "content" to listOf(obj("type" to "text",
            "text" to "Compare [first](first.png), ![second](second.png) and [third](third.png).")))
        val markdown = MarkdownCache()
        val loads = mutableListOf<String>()
        for (record in listOf(live, saved)) {
            val rows = project(listOf(record, reply))
            val activity = rows.first() as ActivityRow
            compose.runOnIdle {
                compose.activity.setContent {
                    SosTheme {
                        val open = fileViewer()
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            activity.desktopImages().forEachIndexed { index, _ ->
                                SharedScreenshot(index + 1, true, { image }) { preview ->
                                    rows.turnSelection(activity.key, index, markdown,
                                        workspace = { error("Unexpected workspace read: $it") },
                                        screenshot = { id -> loads.add(id); image }, preview = preview)?.let(open)
                                }
                            }
                            MessageCard(rows.last() as MessageRow, markdown, WorkspaceLinks(rows.turnExports(rows.lastIndex)) {
                                error("Unexpected link: ${it.path}")
                            })
                        }
                    }
                }
            }
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText("Compare first, second and third.").performScrollTo()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val text = layouts.single().layoutInput.text
            assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
            for (number in 1..3) {
                compose.onNodeWithText("Open screenshot $number").performScrollTo().assertIsEnabled().performClick()
                compose.onNodeWithText("$number / 3").assertIsDisplayed()
                if (number == 2) {
                    fun swipe(forward: Boolean) {
                        compose.waitUntil(5_000) {
                            compose.onAllNodesWithContentDescription(image.name).fetchSemanticsNodes().size == 1
                        }
                        compose.onNodeWithContentDescription(image.name).performTouchInput {
                            if (forward) swipeLeft(width * .8f, width * .2f) else swipeRight(width * .2f, width * .8f)
                        }
                    }
                    val previous = compose.onNodeWithContentDescription("Previous file")
                    swipe(true)
                    compose.onNodeWithText("3 / 3").assertIsDisplayed()
                    compose.onNodeWithContentDescription("Next file").assertIsNotEnabled()
                    swipe(false)
                    compose.onNodeWithText("2 / 3").assertIsDisplayed()
                    previous.performClick().assertIsNotEnabled()
                    compose.onNodeWithText("1 / 3").assertIsDisplayed()
                    compose.runOnIdle { assertEquals(listOf("third", "first"), loads); loads.clear() }
                }
                compose.onNodeWithContentDescription("Close file viewer").performClick()
            }
        }
    }

    @Test
    fun waitLabelIsVisibleOnlyInLiveActivityEvenWhenCollapsed() {
        val activity = compose.activity
        val active = mutableStateOf(true)
        val wait = obj("toolName" to "wait", "callId" to "ci", "arguments" to obj("status" to "Waiting for CI..."))
        val row = ActivityRow("group", items = listOf(wait))
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent {
                SosTheme {
                    Column { ActivityCard(row, MobileState(Endpoints()), controller, active = active.value) }
                }
            }
        }
        compose.onNodeWithText("Waiting for CI").assertIsDisplayed()
        compose.runOnIdle { active.value = false }
        compose.onNodeWithText("Waiting for CI").assertDoesNotExist()
        compose.onNodeWithText("Activity").assertIsDisplayed()
    }

    @Test
    fun discussionWaitsStackBelowActivityAndFollowNewMessages() {
        fun wait(id: String, label: String) = obj("type" to "tool_call", "toolName" to "wait", "callId" to id,
            "arguments" to obj("status" to label))
        fun message(id: String) = obj("role" to "assistant", "id" to id, "content" to listOf(obj("type" to "text", "text" to id)))
        val calls = obj("role" to "assistant", "id" to "calls", "content" to listOf(wait("ci", "Waiting for CI"), wait("build", "Checking build")))
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "waits"), work = Work.RUNNING,
            records = listOf(calls), liveShells = emptyMap<String, LiveShell>().withShellEvents(listOf(calls)))
        showDiscussion(state)
        val first = compose.onNodeWithText("Waiting for CI")
        val second = compose.onNodeWithText("Checking build")
        val activity = compose.onNodeWithText("Activity")
        assertTrue(activity.getUnclippedBoundsInRoot().bottom <= first.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        assertTrue(first.getUnclippedBoundsInRoot().bottom <= second.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        activity.performClick()
        val tools = compose.onAllNodesWithText("wait · Pending", useUnmergedTree = true)
        assertTrue(tools[1].getUnclippedBoundsInRoot().bottom <= first.getUnclippedBoundsInRoot().top)
        val steer = obj("role" to "user", "id" to "steer_1", "content" to listOf(obj("type" to "text", "text" to "Continue")))
        showDiscussion(state.copy(records = listOf(calls, steer)))
        compose.onAllNodesWithText("Activity").assertCountEquals(1)
        assertTrue(compose.onNodeWithText("Continue").getUnclippedBoundsInRoot().bottom <= first.getUnclippedBoundsInRoot().top)
        val records = List(25) { message("Earlier $it") } + calls + message("Latest update")
        showDiscussion(state.copy(records = records, liveShells = emptyMap()))
        assertTrue(compose.onNodeWithText("Latest update").getUnclippedBoundsInRoot().bottom <= first.getUnclippedBoundsInRoot().top)
        compose.onNodeWithText("Working…").assertDoesNotExist()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(0)
        first.assertDoesNotExist()
        second.assertDoesNotExist()
        compose.onNodeWithContentDescription("Cancel execution").assertIsEnabled()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithContentDescription("Jump to latest messages").performClick()
        second.assertIsDisplayed()
        showDiscussion(state.copy(work = Work.IDLE))
        first.assertDoesNotExist()
        second.assertDoesNotExist()
    }

    @Test
    fun subsessionReplacesTheComposerAndKeepsNavigationAndTheOpenDrawer() {
        val name = "Mobile rendering performance on long search result lists"
        val parent = obj("id" to "sub_1", "name" to "Rendering", "running" to true, "revision" to 1, "messages" to 1)
        val child = obj("id" to "sub_2", "name" to name, "parentId" to "sub_1", "running" to true, "revision" to 1, "messages" to 1)
        val summary = obj("turn" to "u", "running" to true, "messages" to 2, "items" to listOf(child, parent))
        val user = obj("role" to "user", "id" to "u", "subsessions" to summary)
        val group = obj("role" to "activity", "id" to "first", "count" to 1)
        showDiscussion(MobileState(Endpoints(), connected = true, records = listOf(user, group)), Modifier.requiredWidth(320.dp))
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithText("1 subsession •", substring = true).performClick()
        compose.onNodeWithText(name).assertDoesNotExist()
        compose.onNodeWithText("Rendering").performClick()
        val nested = compose.onNodeWithText(name).assertIsDisplayed().assertHasNoClickAction().getUnclippedBoundsInRoot()
        assertTrue(nested.left > compose.onNodeWithText("Rendering", useUnmergedTree = true).getUnclippedBoundsInRoot().left)
        val read = compose.onAllNodesWithText("Read")
        assertTrue(nested.right <= read[1].getUnclippedBoundsInRoot().left)
        read[1].performClick()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Open conversations").assertIsDisplayed()
        compose.onNodeWithContentDescription("Subsession running").assertIsDisplayed()
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText(name).assertIsDisplayed()
        read[0].performClick()
        compose.onNodeWithText("Rendering").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
    }

    private fun flowNode(name: String) = compose.onNode(hasText(name) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected))

    private fun switchLayout(direction: String) = compose.onNodeWithContentDescription("Switch to $direction layout")

    private fun withStatus(label: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)

    private val positive = Color.rgb(5, 176, 125)
    private val negative = Color.rgb(245, 29, 83)

    private fun assertLabelColor(label: String, expected: Int, matcher: SemanticsMatcher = hasText(label)) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(matcher, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(label, expected, layouts.single().layoutInput.style.color.toArgb())
    }

    private fun assertDecisionColor(label: String, expected: Int) {
        val button = compose.onNodeWithText(label).assertIsEnabled().captureToImage().asAndroidBitmap()
        val ink = Color.rgb(16, 18, 21)
        assertEquals(label, if (expected == positive) positive else ink, button.getPixel(button.width / 2, button.height / 10))
        assertLabelColor(label, if (expected == positive) ink else negative)
    }

    @Test
    fun agentAndValidationPortsKeepTheirVerdictInBothLayouts() {
        val vertical = mutableStateOf(false)
        val human = mutableStateOf(false)
        val linked = mutableStateOf(false)
        compose.runOnIdle {
            compose.activity.setContent {
                val source = FlowAgent(id = "source", name = "Source", humanValidation = human.value)
                val destination = FlowAgent(id = "destination", name = "Destination", rules = listOf(FlowRule(source.id, "finished")))
                val nodes = if (linked.value) listOf(source, destination) else listOf(source)
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SosTheme {
                        FlowGraph(Flow("f", "Fixture", listOf(nodes)), emptyList(), source.id, {},
                            onConnect = { _, _ -> }, vertical = vertical.value)
                    }
                }
            }
        }
        for (validation in listOf(false, true)) for (down in listOf(false, true)) for (connected in listOf(false, true)) {
            compose.runOnIdle { human.value = validation; vertical.value = down; linked.value = connected }
            for ((label, color) in listOf((if (validation) "Approved" else "Success") to positive,
                (if (validation) "Rejected" else "Failure") to negative)) {
                val port = compose.onNodeWithContentDescription("$label from Source").performScrollTo()
                assertLabelColor(label, color, hasText(label) and hasAnyAncestor(hasContentDescription("$label from Source")))
                val bitmap = port.captureToImage().asAndroidBitmap()
                // The socket is centered in the trailing 48 dp. Sample inside the rim but clear of the icon.
                fun px(dp: Int) = with(compose.density) { dp.dp.roundToPx() }
                val x = if (down) bitmap.width / 2 else bitmap.width - px(24)
                val y = if (down) bitmap.height - px(24) else bitmap.height / 2
                assertEquals("$label fill", if (connected) color else Slate.toArgb(), bitmap.getPixel(x + px(6), y + px(3)))
                fun hasTint(left: Int, top: Int, right: Int, bottom: Int) = (left until right).any { column ->
                    (top until bottom).any { row -> bitmap.getPixel(column, row) == color }
                }
                assertTrue("$label socket", hasTint(x - px(11), y - px(11), x + px(11), y + px(11)))
                // Only a connected edge continues beyond the socket's halo.
                val edge = if (down) hasTint(0, y + px(15), bitmap.width, bitmap.height)
                    else hasTint(x + px(15), 0, bitmap.width, bitmap.height)
                assertEquals("$label edge", connected, edge)
            }
        }
    }

    @Test
    fun discussionFlowOpensOneJobDirectlyAndReturnsToTheGraph() {
        fun node(name: String, status: String, vararg sources: String) = obj("id" to name, "name" to name,
            "status" to status, "dependsOn" to sources.toList(), "job" to if (status == "waiting") null else
                obj("id" to "sub_$name", "name" to "$name export", "running" to (status == "running"), "revision" to 1))
        val flow = obj("id" to "f", "name" to "CSV export", "after" to "a", "completed" to 1, "duration_ms" to 84000,
            "running" to true, "status" to "paused", "nodes" to listOf(node("Contract", "success"),
                node("Web", "running", "Contract"), node("Mobile", "blocked", "Contract"),
                node("Integration", "waiting", "Web", "Mobile"), node("Review", "waiting", "Integration")))
        val summary = obj("turn" to "u", "flows" to listOf(flow), "items" to emptyList<Record>(), "drawers" to emptyList<Record>())
        val records = listOf(obj("role" to "user", "id" to "u", "subsessions" to summary),
            obj("role" to "activity", "id" to "a", "count" to 1))
        showDiscussion(MobileState(Endpoints(), connected = true, records = records), Modifier.requiredWidth(320.dp))
        compose.onNodeWithText("Subsessions").assertDoesNotExist()
        compose.onNodeWithText("Contract").assertDoesNotExist()
        compose.onNodeWithText("Paused at Mobile", substring = true).assertIsDisplayed().performClick()
        compose.onNodeWithText("Add task").assertDoesNotExist()
        compose.onNodeWithText("Jobs").assertDoesNotExist()
        flowNode("Contract").assert(withStatus("Success"))
        flowNode("Web").assert(withStatus("Running"))
        flowNode("Integration").assert(withStatus("Waiting")).assertIsNotEnabled()
        val mobile = flowNode("Mobile").assert(withStatus("Blocked")).performScrollTo()
        val top = mobile.getUnclippedBoundsInRoot().top
        mobile.performClick()
        compose.onNodeWithText("Mobile export").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("Back").performClick()
        assertEquals(top, mobile.assertIsSelected().assertIsDisplayed().getUnclippedBoundsInRoot().top)
        flowNode("Web").performScrollTo().performClick()
        compose.onNodeWithText("Web export").assertIsDisplayed()
        compose.onNodeWithContentDescription("Subsession running").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        val toggle = switchLayout("vertical").assertIsDisplayed().getUnclippedBoundsInRoot()
        flowNode("Review").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        assertEquals(toggle.left, switchLayout("vertical").getUnclippedBoundsInRoot().left)
        switchLayout("vertical").performClick()
        assertTrue(flowNode("Contract").getUnclippedBoundsInRoot().bottom < flowNode("Web").assertIsSelected().getUnclippedBoundsInRoot().top)
        switchLayout("horizontal").performScrollTo().performClick()
        assertTrue(flowNode("Contract").getUnclippedBoundsInRoot().right < mobile.getUnclippedBoundsInRoot().left)
    }

    @Test
    fun nestedJobReturnsToTheOpenCallerGraphThenTheDiscussion() {
        val child = obj("id" to "sub_4", "name" to "Nested flow test", "revision" to 1)
        val main = obj("id" to "once_5", "name" to "Main flow test", "after" to "a", "nodes" to listOf(
            obj("id" to "main", "name" to "Main job", "status" to "success")))
        val job = obj("id" to "job_11", "name" to "Review result", "parentId" to "sub_4", "revision" to 2)
        val nested = obj("id" to "once_9", "name" to "Child graph", "after" to "a", "parentId" to "sub_4",
            "nodes" to listOf(obj("id" to "review", "name" to "Review", "status" to "success", "job" to job)))
        val summary = obj("turn" to "u", "items" to listOf(child), "flows" to listOf(main, nested),
            "drawers" to listOf(obj("after" to "a", "ids" to listOf("sub_4"))))
        val records = listOf(obj("role" to "user", "id" to "u", "subsessions" to summary),
            obj("role" to "activity", "id" to "a", "count" to 1))
        showDiscussion(MobileState(Endpoints(), connected = true, records = records))
        val parent = compose.onNodeWithText("Main flow test", substring = true)
        val graph = compose.onNodeWithText("Child graph", substring = true)
        parent.assertIsDisplayed()
        graph.assertDoesNotExist()
        compose.onNodeWithText("Subsessions").performClick()
        compose.onNodeWithText("Read").performClick()
        parent.assertDoesNotExist()
        graph.assertIsDisplayed().performClick()
        val review = flowNode("Review").performScrollTo()
        val top = review.getUnclippedBoundsInRoot().top
        review.performClick()
        compose.onNodeWithText("Review result").assertIsDisplayed()
        graph.assertDoesNotExist()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Nested flow test").assertIsDisplayed()
        assertEquals(top, review.assertIsSelected().assertIsDisplayed().getUnclippedBoundsInRoot().top)
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Read").assertIsDisplayed()
        graph.assertDoesNotExist()
        parent.assertIsDisplayed()
    }

    private fun checkActivity(heading: String, running: Int) {
        compose.onNodeWithText(heading).assert(withStatus("$running running"))
        compose.onNodeWithText("$running running").assertDoesNotExist()
    }

    @Test
    fun flowJobsFollowTheSelectedInputOrAgent() {
        val source = FlowAgent(id = "start", name = "Requests", input = true)
        val build = FlowAgent(id = "a", name = "Build", rules = listOf(FlowRule(source.id, "input")))
        val review = FlowAgent(id = "b", name = "Review", rules = build.rules)
        val flow = Flow("f", "Delivery", listOf(listOf(source, build, review)), graph = true)
        val run = FlowRun(id = "r", flowId = "f", taskId = "1", agentId = "a", agentName = "Build", status = "success")
        val queued = run.copy(id = "q", agentId = "b", agentName = "Review", status = "queued")
        val running = queued.copy(id = "r2", runNumber = 2, status = "running")
        val empty = flow.copy(id = "other", name = "Empty")
        val state = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow, empty),
            listOf(FlowTask("1", "f", "Check the release", "running")), listOf(run, queued, running)))
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { FlowsScreen(state, controller, flow.id, {}) {} } }
        }
        compose.onNodeWithText("Input").assertDoesNotExist()
        val input = flowNode("Requests")
        val add = compose.onNodeWithText("Add task")
        val back = compose.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()
        val toggle = switchLayout("vertical").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(back.left, toggle.left)
        assertTrue(back.bottom <= toggle.top && toggle.top <= back.bottom + 8.dp)
        fun checkDirection(vertical: Boolean) {
            val bounds = input.assertIsSelected().getUnclippedBoundsInRoot()
            val first = flowNode("Build").getUnclippedBoundsInRoot()
            val second = flowNode("Review").getUnclippedBoundsInRoot()
            if (vertical) {
                assertTrue(bounds.bottom < first.top && first.right < second.left)
            } else {
                assertTrue(bounds.right < first.left && first.bottom < second.top)
            }
        }
        checkDirection(false)
        switchLayout("vertical").performTouchInput { click() }
        checkDirection(true)
        switchLayout("horizontal").performTouchInput { click() }
        checkDirection(false)
        add.assertIsEnabled()
        compose.onNodeWithText("All Jobs", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Delivery").assertHasNoClickAction()
        compose.onNodeWithText("Tasks 1").assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("Jobs 1").assertDoesNotExist()
        add.performClick()
        compose.onNodeWithText("Requests · Slop").assertDoesNotExist()
        compose.onNodeWithText("Build · Slop").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        input.assertIsSelected()
        checkActivity("Tasks 1", 1)
        val task = compose.onNodeWithText("#1 Check the release")
        task.assertIsDisplayed().assert(hasText("3 jobs") and withStatus("Running"))
        compose.onNodeWithText("Build #1").assertDoesNotExist()
        task.performClick()
        compose.onNodeWithText("Review #2").assert(withStatus("Running"))
        compose.onNodeWithContentDescription("Previous step").performClick()
        compose.onNodeWithText("Build #1").assertExists()
        compose.onNodeWithText("Review #1").assert(withStatus("Queued")).assertIsNotEnabled()
        task.performClick()

        flowNode("Build").performScrollTo().performClick().assertIsSelected()
        input.assertIsNotSelected()
        add.assertDoesNotExist()
        compose.onNodeWithText("Jobs 1").assertIsDisplayed()
        checkActivity("Jobs 1", 0)
        compose.onNodeWithText("Running 0").assertIsSelected()
        compose.onNodeWithText("No jobs in this tab.").assertIsDisplayed()
        compose.onNodeWithText("Success 1").performClick().assertIsSelected()
        val success = compose.onNode(withStatus("Success"))
        success.assertIsDisplayed().assert(hasText("Success"))
        compose.onNodeWithText("Queued").assertDoesNotExist()
        compose.onNodeWithText("Running").assertDoesNotExist()

        flowNode("Review").performClick().assertIsSelected()
        add.assertDoesNotExist()
        compose.onNodeWithText("Jobs 2").assertIsDisplayed()
        checkActivity("Jobs 2", 1)
        compose.onNodeWithText("Running 1").assertIsSelected()
        compose.onNodeWithText("Queued").assertDoesNotExist()
        compose.onNode(withStatus("Running")).assertIsDisplayed().assert(hasText("Running"))
        compose.onNodeWithText("All 2").performClick().assertIsSelected()
        compose.onNodeWithText("Queued").assertIsDisplayed().assert(withStatus("Queued"))
        success.assertDoesNotExist()
        input.performScrollTo().performClick().assertIsSelected()
        add.assertIsEnabled()
        compose.onNodeWithText("Tasks 1").assertIsDisplayed()
        checkActivity("Tasks 1", 1)
        compose.onNodeWithText("All 2").assertDoesNotExist()
        task.assert(hasText("3 jobs"))
        compose.onNodeWithText("Build #1").assertDoesNotExist()

        flowNode("Review").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performTouchInput { click() }
        compose.onNodeWithText("Empty").performClick()
        input.assertIsSelected()
        add.assertIsEnabled()
        compose.onNodeWithText("Tasks 0").assertIsDisplayed()
        checkActivity("Tasks 0", 0)
        compose.onNodeWithText("No tasks yet.").assertIsDisplayed()
        compose.onNodeWithText("Build #1").assertDoesNotExist()
    }

    @Test
    fun tasksWithTheSameNumberOpenTheirOwnJobs() {
        val a = FlowAgent(id = "drafts", name = "A", input = true)
        val b = FlowAgent(id = "notes", name = "B", input = true)
        val build = FlowAgent(id = "build", name = "Build", rules = listOf(FlowRule(a.id, "input"), FlowRule(b.id, "input")))
        val flow = Flow("f", "Delivery", listOf(listOf(a, b, build)), graph = true)
        val tasks = listOf(FlowTask("7", flow.id, "Restore draft history", "success", a.id, 1, a.name),
            FlowTask("12", flow.id, "Check the release notes", "success", b.id, 1, b.name))
        val runs = tasks.mapIndexed { index, task -> FlowRun("r${task.id}", flow.id, task.id, build.id, build.name,
            "s${task.id}", status = "success", runNumber = index + 1L) }
        val state = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow), tasks, runs))
        var opened = ""
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { FlowsScreen(state, controller, flow.id, {}) { opened = it } } }
        }
        compose.onNodeWithText("B #1 Check the release notes").performScrollTo().performClick()
        compose.onNodeWithText("Build #1").assertDoesNotExist()
        compose.onNodeWithText("Build #2").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("s12", opened) }
        compose.onNodeWithText("A #1 Restore draft history").performScrollTo().performClick()
        compose.onNodeWithText("Build #2").assertDoesNotExist()
        compose.onNodeWithText("Build #1").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("s7", opened) }
    }

    @Test
    fun inputTasksEllipsizeLongRequestsAndBrowseParallelJobsByTrigger() {
        val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build"))))
        val task = FlowTask("1", "f", "Check the release ".repeat(20) + "\nReport any errors.", "success")
        val build = FlowRun("build", "f", "1", "a", "Build\nApp", "s1", status = "success", runNumber = 3)
        val review = FlowRun("review", "f", "1", "b", "Review", "s2", status = "success", parents = listOf("build"))
        val tests = review.copy(id = "tests", agentId = "c", agentName = "Tests", sessionId = "s3", status = "failure", output = "Tests failed.")
        val fix = build.copy(id = "fix", sessionId = "s4", runNumber = 4, parents = listOf("tests"))
        val live = FlowState(listOf(flow), listOf(task), listOf(build, review, tests, fix))
        val state = mutableStateOf(MobileState(Endpoints(), connected = true, agentFlows = true, flowState = live))
        var opened = ""
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { Box(Modifier.requiredWidth(320.dp)) { FlowsScreen(state.value, controller, flow.id, {}) { opened = it } } } }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("#1 ${task.request}", useUnmergedTree = true).performScrollTo()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(1, layouts.single().lineCount)
        assertTrue(layouts.single().isLineEllipsized(0))
        val summary = compose.onNodeWithText("#1 ${task.request}")
        summary.assert(hasText("4 jobs"))
        compose.onNodeWithText("Success").assertDoesNotExist()
        compose.onNodeWithText("Build App #4").assertDoesNotExist()
        summary.performClick()
        compose.runOnIdle { assertEquals("", opened) }
        compose.onNodeWithText("3 of 3").assertIsDisplayed()
        compose.onNodeWithText("Build App #4").assertIsDisplayed()
        val first = compose.onNodeWithContentDescription("First step")
        val previous = compose.onNodeWithContentDescription("Previous step")
        val next = compose.onNodeWithContentDescription("Next step")
        val last = compose.onNodeWithContentDescription("Latest step")
        last.assertIsNotEnabled()
        next.assertIsNotEnabled()
        previous.performClick()
        compose.onNodeWithText("2 of 3").assertIsDisplayed()
        val upper = compose.onNodeWithText("Review #1").assert(withStatus("Success")).getUnclippedBoundsInRoot()
        val lower = compose.onNodeWithText("Tests #1").assert(withStatus("Failure") and hasText("Tests failed."))
        assertTrue(upper.bottom <= lower.getUnclippedBoundsInRoot().top)
        lower.performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals("s3", opened)
            val retry = tests.copy(id = "retry", runNumber = 2, parents = listOf("fix"))
            state.value = state.value.copy(flowState = live.copy(runs = live.runs + retry))
        }
        compose.onNodeWithText("2 of 4").assertIsDisplayed()
        first.performClick().assertIsNotEnabled()
        previous.assertIsNotEnabled()
        compose.onNodeWithText("Build App #3").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("s1", opened) }
        next.performClick()
        lower.assertExists()
        last.performClick()
        compose.onNodeWithText("Tests #2").assertIsDisplayed()
        first.performClick()
        summary.performClick()
        first.assertDoesNotExist()
        summary.performClick()
        compose.onNodeWithText("4 of 4").assertIsDisplayed()
    }

    @Test
    fun agentJobFlagsKeepTheExactResultAndStayStillWithReducedMotion() {
        val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build"))))
        val run = FlowRun("r", "f", "1", "a", "Build", "s1", status = "running")
        val status = mutableStateOf(run.status)
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent {
                val live = FlowState(listOf(flow), runs = listOf(run.copy(status = status.value)))
                val state = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = live)
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SosTheme { FlowsScreen(state, controller, flow.id, {}) {} }
                }
            }
        }
        switchLayout("vertical").performClick()
        flowNode("Build").performClick().assertIsSelected()
        compose.onNodeWithText("Jobs 1").assertIsDisplayed()
        compose.onNode(withStatus("Running")).assertIsDisplayed().assert(hasText("Running"))
        compose.onNodeWithText("All 1").performClick().assertIsSelected()
        for (result in listOf("Success", "Failure", "Error")) {
            compose.runOnIdle { status.value = result.lowercase() }
            compose.onNodeWithText("All 1").assertIsSelected()
            switchLayout("horizontal").assertIsDisplayed()
            val description = withStatus(result)
            compose.onNode(hasText("Build") and description).assertIsEnabled().assert(hasText(result))
            val flag = compose.onNode(description, useUnmergedTree = true).assertIsDisplayed()
            val bounds = flag.getUnclippedBoundsInRoot()
            val summary = compose.onNodeWithText("#1 ", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(bounds.right < summary.left)
            val still = flag.captureToImage().asAndroidBitmap()
            val cloth = still.getPixel(still.width / 5, still.height / 3)
            val expected = if (result == "Success") positive else negative
            assertEquals(result, expected, cloth)
            assertLabelColor(result, expected)
            if (result != "Error") assertLabelColor("$result 1", expected)
            compose.mainClock.advanceTimeBy(600)
            assertTrue(still.sameAs(flag.captureToImage().asAndroidBitmap()))
        }
    }

    @Test
    fun savingAndSubmittingReturnsToFirstInput() {
        val first = FlowAgent(id = "start", name = "Input", input = true)
        val other = first.copy(id = "other", name = "Other")
        val build = FlowAgent(id = "a", name = "Build", instructions = "Build the app.",
            rules = listOf(FlowRule(first.id, "input"), FlowRule(other.id, "input")))
        val flow = Flow("f", "Delivery", listOf(listOf(first, other, build)), graph = true)
        val wire = FixtureWire(obj("agent_flows" to true))
        val controller = wire.controller
        val tasks = mutableListOf<Record>()
        val runs = mutableListOf<Record>()
        var revision = 0
        fun reply(kind: String) = compose.runOnIdle {
            assertEquals(kind, wire.request.kind)
            val state = obj("flows" to listOf(flow.payload()), "tasks" to tasks, "runs" to runs, "queues" to emptyList<Record>())
            wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                "flowId" to flow.id, "flowRevision" to ++revision, "state" to state))
        }
        fun submit(request: String, status: String) {
            flowNode("Other").performClick().assertIsSelected()
            compose.onNodeWithText("Add task").performClick()
            compose.onNode(hasSetTextAction()).performTextInput(request)
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("Add task") and hasClickAction()).performClick()
            val id = (tasks.size + 1).toString()
            tasks.add(obj("id" to id, "flowId" to flow.id, "request" to request, "status" to status))
            runs.add(obj("id" to "r$id", "flowId" to flow.id, "taskId" to id, "agentId" to build.id, "agentName" to build.name, "status" to status))
            reply("flow.submit")
            flowNode("Input").assertIsSelected()
            compose.onNodeWithText("Tasks $id").assertIsDisplayed()
            compose.onNodeWithText("#$id $request").assertIsDisplayed().assert(hasText("1 job"))
            compose.onNodeWithText("Build #$id").assertDoesNotExist()
            compose.onNodeWithText("All Jobs", substring = true).assertDoesNotExist()
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { FlowsScreen(controller.state.collectAsState().value, controller, flow.id, {}) {} }
                }
            }
            reply("flow.list")
            flowNode("Build").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithText("Edit flow").performClick()
            compose.onNodeWithText("Save flow").performClick()
            reply("flow.save")
            flowNode("Input").assertIsSelected()
            compose.onNodeWithText("No tasks yet.").assertIsDisplayed()
            submit("Build now", "running")
            checkActivity("Tasks 1", 1)
            compose.onNodeWithText("Pause flow").assertDoesNotExist()
            compose.onNodeWithText("Resume flow").assertDoesNotExist()
            submit("Build later", "queued")
            compose.onNodeWithText("#2 Build later").assert(withStatus("Queued"))
            checkActivity("Tasks 2", 1)
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun sharingFlowsSupportsCancelRetryAndEditingTheNewFlowFromAnEmptyList() {
        val wire = FixtureWire(obj("agent_flows" to true, "flow_sharing" to true))
        val controller = wire.controller
        val flow = Flow("copy", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build"))))
        val blueprint = "SOSF1:abc-_XYZ"
        fun reply(kind: String) = compose.runOnIdle {
            assertEquals(kind, wire.request.kind)
            val empty = kind == "flow.list"
            val state = obj("flows" to if (empty) emptyList() else listOf(flow.payload()),
                "tasks" to emptyList<Record>(), "runs" to emptyList<Record>(), "queues" to emptyList<Record>())
            wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                "flowId" to if (empty) "" else flow.id, "flowRevision" to if (empty) 1 else 2, "state" to state,
                "blueprint" to blueprint.takeIf { kind == "flow.export" }))
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { FlowsScreen(controller.state.collectAsState().value, controller, "", {}) {} }
                }
            }
            reply("flow.list")
            compose.onNodeWithText("No flows yet.").assertIsDisplayed()
            compose.onNodeWithText("Import").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("cancelled")
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle { assertEquals("flow.list", wire.request.kind) }
            compose.onNodeWithText("Import").performClick()
            val submit = compose.onNode(hasAnyAncestor(isDialog()) and hasText("Import") and hasClickAction())
            submit.assertIsNotEnabled()
            compose.onNode(hasSetTextAction()).performTextInput("partial")
            submit.performClick().assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals("flow.import", wire.request.kind)
                wire.replies.trySend(obj("type" to "request.failed", "requestId" to wire.request.str("requestId"),
                    "error" to "Incomplete flow string."))
            }
            compose.onNodeWithText("Incomplete flow string.").assertExists()
            compose.onNodeWithText("partial").performTextReplacement(blueprint)
            compose.onNodeWithText("Incomplete flow string.").assertDoesNotExist()
            submit.performClick()
            reply("flow.import")
            flowNode("Input").assertIsSelected()
            compose.onNodeWithText("No tasks yet.").assertIsDisplayed()
            compose.onNodeWithText("Export").performClick()
            reply("flow.export")
            compose.onNodeWithText("This string includes instructions and settings. It is not encrypted.").assertIsDisplayed()
            compose.onNodeWithText(blueprint).assertIsDisplayed()
            compose.onNodeWithText("Copy").performClick()
            compose.onNodeWithText("Copied").assertIsDisplayed()
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithText("Edit flow").performClick()
            compose.onNodeWithText("Save flow").assertIsEnabled()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun flowMonitorOpensTheEditorAndNavigatesToTheSelectedSession() {
        val source = FlowAgent(id = "a", name = "Build", instructions = "Build the app.")
        val review = FlowAgent(id = "b", name = "Review", mode = "sane", instructions = "Review the app.", rules = listOf(FlowRule("a")))
        val flow = Flow("f", "Delivery", listOf(listOf(source), listOf(review)), version = 3)
        val run = FlowRun(id = "r", flowId = "f", taskId = "9", runNumber = 1, flowVersion = 1,
            agentId = "a", agentName = "Build", sessionId = "s1", status = "success")
        val state = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow),
            listOf(FlowTask("9", "f", "Check the release", "running")), listOf(run), listOf(FlowQueue("f", "b", "a", listOf("r")))))
        var opened = ""
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { FlowsScreen(state, controller, "", {}) { opened = it } } }
        }
        compose.onNodeWithText("Import").assertDoesNotExist()
        compose.onNodeWithText("Delivery").performClick()
        compose.onNodeWithText("Export").assertDoesNotExist()
        compose.onNodeWithText("v3").assertIsDisplayed()
        compose.onNodeWithText("#9 Check the release").assertIsDisplayed()
        flowNode("Build").performClick()
        compose.onNodeWithText("Success 1").performClick()
        compose.onNodeWithText("#1 · Flow v1 Check the release").assertIsDisplayed()
        flowNode("Input").performClick()
        compose.onNodeWithText("Edit flow").performClick()
        compose.onNodeWithText("Input").assertExists()
        compose.onNodeWithText("Save flow").assertIsEnabled()
        compose.onNodeWithText("Node settings").assertDoesNotExist()
        compose.onNodeWithText("Build").performScrollTo().performClick()
        compose.onNodeWithText("Start rules").assertDoesNotExist()
        compose.onNodeWithText("Input node").assertDoesNotExist()
        compose.onNodeWithText("Slop").performScrollTo().assertIsSelected()
        compose.onNodeWithText("Sane").performClick().assertIsSelected()
        compose.onNodeWithText("This agent has read-only access.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Build").performClick()
        compose.onNodeWithText("Sane").assertIsSelected()
        compose.onNodeWithText("Done").performClick()
        fun option(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(androidx.compose.ui.test.isPopup()))
        compose.onNodeWithText("Add node").performClick()
        option("Input").assertIsDisplayed()
        option("Agent").assertIsDisplayed()
        option("Human validation").assertDoesNotExist()
        compose.onNodeWithText("Node settings").assertDoesNotExist()
        option("Cancel").performClick()
        compose.onNodeWithText("Build").assertIsSelected()
        compose.onAllNodesWithContentDescription("Output from Input").assertCountEquals(1)
        compose.onNodeWithText("New agent").assertDoesNotExist()
        compose.onNodeWithText("Add node").performClick()
        option("Input").performClick()
        compose.onNodeWithText("Node settings").assertIsDisplayed()
        compose.onNodeWithText("Input node").assertDoesNotExist()
        compose.onNode(hasSetTextAction() and hasText("Input")).assertIsFocused()
        compose.onNodeWithText("Mode").assertDoesNotExist()
        compose.onNodeWithText("Instructions").assertDoesNotExist()
        compose.onNodeWithText("Push notifications").assertDoesNotExist()
        compose.onNodeWithText("Receive in Inbox").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove node").performClick()
        compose.onNodeWithText("Add node").performClick()
        option("Agent").performClick()
        compose.onNodeWithText("Node settings").assertIsDisplayed()
        compose.onNodeWithText("Input node").assertDoesNotExist()
        compose.onNode(hasSetTextAction() and hasText("New agent")).assertIsFocused()
        compose.onNodeWithText("Slop").assertIsSelected()
        assertFailureDefaults()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Save flow").performClick()
        compose.onNodeWithText("Enter instructions for New agent.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove node").performClick()
        compose.onNodeWithText("Node settings").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Add task").performClick()
        compose.onNodeWithText("What needs to be done?").assertExists()
        compose.onNodeWithText("Build · Slop").assertDoesNotExist()
        compose.onNodeWithText("Review · Sane").assertDoesNotExist()
        compose.onNodeWithText("Sane agents have read-only access", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        val list = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        list.performScrollToIndex(1)
        compose.onNodeWithText("Tasks 1").assertIsDisplayed()
        compose.onNodeWithText("#9 Check the release").performClick()
        compose.onNodeWithText("Build #1 · Flow v1").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("s1", opened); opened = "" }
        list.performScrollToIndex(0)
        compose.onNodeWithText("Review").performScrollTo().performClick()
        list.performScrollToIndex(1)
        compose.onNodeWithText("Jobs 0").assertIsDisplayed()
        compose.onNodeWithText("Results waiting for Review").assertIsDisplayed()
        list.performScrollToIndex(0)
        flowNode("Input").performScrollTo().performClick()
        compose.onNodeWithText("Results waiting for Review").assertDoesNotExist()
        flowNode("Review").performScrollTo().performClick()
        list.performScrollToIndex(1)
        compose.onNodeWithText("Results waiting for Review").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("#1 · Flow v1").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("s1", opened) }
    }

    @Test
    fun agentMemorySharesTheDraftBetweenTheBookAndSettingsWithoutChangingLinks() {
        val build = FlowAgent(id = "a", name = "Build", instructions = "Build it.")
        val review = build.copy(id = "b", name = "Review", mode = "sane", memoryMode = MemoryMode.OFF)
        val flow = Flow("f", "Delivery", listOf(listOf(build, review))).asGraph()
        val editing = mutableStateOf(true)
        var saved: Flow? = null
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Box(Modifier.requiredWidth(320.dp)) {
                        if (editing.value) FlowEditor(flow, emptyList(), false, true, null, { saved = it },
                            { editing.value = false }, flowTriggers = true, defaultMemoryMode = MemoryMode.READ_ONLY)
                    }
                }
            }
        }
        fun book(label: String) = compose.onNodeWithContentDescription("Memory for Build: $label")
        compose.onAllNodesWithContentDescription("Memory for ", substring = true).assertCountEquals(2)
        book("Read only").performScrollTo().performTouchInput { click() }
        compose.onNodeWithText("New jobs for Build").assertIsDisplayed()
        compose.onNodeWithText("Node settings").assertDoesNotExist()
        compose.onNodeWithText("Applies to this chat and new chats.").assertDoesNotExist()
        compose.onNodeWithText("Read only").assertIsSelected()
        compose.onNodeWithText("Read & Write").performScrollTo().performClick()
        book("Read & Write").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertNull(saved); editing.value = true }
        switchLayout("vertical").performClick()
        compose.onNodeWithContentDescription("Output from Input").performClick()
        val bounds = book("Read only").performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(bounds.top >= compose.onNodeWithContentDescription("Input to Build").getUnclippedBoundsInRoot().bottom)
        assertTrue(bounds.bottom <= compose.onNodeWithContentDescription("Failure from Build").getUnclippedBoundsInRoot().top)
        book("Read only").performTouchInput { click() }
        compose.onNodeWithText("Read only").performClick()
        flowNode("Build").performScrollTo().performClick()
        compose.onNode(hasText("Memory") and hasText("Read only")).performScrollTo().performClick()
        compose.onNodeWithText("Off").performScrollTo().performClick()
        compose.onNode(hasText("Memory") and hasText("Off")).assertExists()
        compose.onNodeWithText("Done").performClick()
        book("Off").assertExists()
        compose.onNodeWithContentDescription("Memory for Review: Off").assertExists()
        compose.runOnIdle { assertNull(saved) }
        compose.onNodeWithText("Save flow").performClick()
        compose.runOnIdle {
            val (_, a, b) = requireNotNull(saved).stages.single()
            assertEquals(flow.stages.single()[1].copy(memoryMode = MemoryMode.OFF), a)
            assertEquals(flow.stages.single()[2], b)
        }
    }

    @Test
    fun agentModelAndThinkingStayInTheDraftUntilTheFlowIsSaved() {
        val info = obj("agent_flows" to true, "flow_model_selection" to true, "provider" to "openai",
            "model" to "shared", "reasoning" to "low", "reasoning_levels" to listOf("low"))
        val wire = FixtureWire(info)
        val controller = wire.controller
        val build = FlowAgent(id = "a", name = "Build", instructions = "Build it.")
        val review = FlowAgent(id = "b", name = "Review", instructions = "Review it.", rules = listOf(FlowRule(build.id)),
            selection = ModelSelection("openai", "other"))
        val flow = Flow(name = "Delivery", stages = listOf(listOf(build, review)))
        var saved: Flow? = null
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { FlowEditor(flow, emptyList(), false, true, null, { saved = it }, {}, flowTriggers = false,
                        modelController = controller) }
                }
            }
            compose.onNodeWithText("Input").performClick()
            compose.onNodeWithText("Model & reasoning").assertDoesNotExist()
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText("Save flow").performClick()
            compose.runOnIdle { assertNull(saved) }
            compose.onNodeWithText("Select a model for Build.").assertIsDisplayed()
            compose.onNodeWithText("Model required").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Same as input node").assertDoesNotExist()
            compose.onNodeWithText("Select model").performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals("model.list", wire.request.kind)
                wire.replies.trySend(obj("type" to "model.listed", "requestId" to wire.request.str("requestId"),
                    "models" to listOf(obj("provider" to "custom-fixture", "model" to "shared", "max_context" to 65_536))))
            }
            compose.onNodeWithText("shared").performClick()
            compose.onNodeWithText("65536").performTextReplacement("50000")
            compose.onNodeWithText("Save").performClick()
            compose.runOnIdle {
                assertEquals("reasoning.list", wire.request.kind)
                assertEquals("custom-fixture", wire.request.str("provider"))
                assertEquals("shared", wire.request.str("model"))
                wire.replies.trySend(obj("type" to "reasoning.listed", "requestId" to wire.request.str("requestId"),
                    "provider" to "custom-fixture", "model" to "shared", "levels" to listOf("none", "high")))
            }
            compose.onNodeWithText("Same as input node").assertDoesNotExist()
            val slider = compose.onNodeWithContentDescription("Thinking")
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Inherit from task"))
            slider.performScrollTo().performTouchInput { click(center) }
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "No reasoning"))
            compose.onNodeWithText("No reasoning").assertIsDisplayed()
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText("Save flow").performClick()
            compose.runOnIdle {
                val (_, first, second) = requireNotNull(saved).stages.single()
                assertEquals(ModelSelection("custom-fixture", "shared", 50_000, "none"), first.selection)
                assertEquals(review.selection, second.selection)
                assertEquals("reasoning.list", wire.request.kind)
                assertEquals(info, controller.state.value.info)
            }
            compose.onNodeWithText("Review").performScrollTo().performClick()
            compose.onNodeWithText("Model required").assertDoesNotExist()
            compose.onNodeWithText("Same as input node").performScrollTo().performClick()
            compose.onNodeWithText("Same as input node").assertIsDisplayed()
            compose.onNodeWithText("other").assertDoesNotExist()
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText("Save flow").performClick()
            compose.runOnIdle { assertNull(requireNotNull(saved).stages.single().last().selection) }
            fun toggleInput() {
                compose.onNodeWithContentDescription("Output from Input").performScrollTo().performClick()
                compose.onNodeWithContentDescription("Input to Review").performScrollTo().performClick()
            }
            compose.runOnIdle { saved = null }
            toggleInput()
            compose.onNodeWithText("Save flow").performClick()
            compose.runOnIdle { assertNull(saved) }
            compose.onNodeWithText("Select a model for Review.").assertIsDisplayed()
            compose.onNodeWithText("Same as input node").assertDoesNotExist()
            compose.onNodeWithText("Done").performClick()
            toggleInput()
            compose.onNodeWithText("Review").performScrollTo().performClick()
            compose.onNodeWithText("Same as input node").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText("Save flow").performClick()
            compose.runOnIdle { assertNull(requireNotNull(saved).stages.single().last().selection) }
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    private fun assertFailureDefaults() {
        val checks = compose.onAllNodes(hasText("Failure") and SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        checks.assertCountEquals(2)
        checks[0].assertIsOn()
        checks[1].assertIsOn()
    }

    @Test
    fun newFlowRequiresManualWiringAndSettingsNeverOfferTypeConversion() {
        val initial = mutableStateOf(Flow(name = "Delivery"))
        var saved: Flow? = null
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { FlowEditor(initial.value, emptyList(), false, true, null, { saved = it }, {}, flowTriggers = true) }
            }
        }
        fun settings(name: String, input: Boolean) {
            compose.onNodeWithText(name).performScrollTo().performClick()
            compose.onNodeWithText("Node settings").assertIsDisplayed()
            compose.onNodeWithText("Input node").assertDoesNotExist()
            compose.onNodeWithText("Disconnect this node to change its type.").assertDoesNotExist()
            compose.onNodeWithContentDescription("Choose icon and color").assertIsEnabled()
            if (input) compose.onNodeWithText("Mode").assertDoesNotExist()
            else {
                compose.onNodeWithText("Slop").assertIsSelected()
                assertFailureDefaults()
            }
            compose.onNodeWithText("Done").performClick()
        }
        fun toggleLink() {
            compose.onNodeWithContentDescription("Output from Input").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Input to New agent").performScrollTo().performClick()
        }
        fun checkSettings() {
            settings("Input", input = true)
            settings("New agent", input = false)
        }
        compose.onNodeWithText("New agent").performClick()
        compose.onNodeWithText("Instructions").performScrollTo().performTextInput("Build the app.")
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Save flow").performClick()
        compose.onNodeWithText("Connect an input node to an agent to start the flow.").assertIsDisplayed()
        compose.runOnIdle { assertNull(saved) }
        checkSettings()
        toggleLink()
        checkSettings()
        compose.onNodeWithText("Save flow").performClick()
        compose.runOnIdle {
            val flow = requireNotNull(saved)
            val (input, agent) = flow.stages.single()
            assertTrue(input.input)
            assertFalse(agent.input)
            assertEquals(listOf(FlowRule(input.id, "input")), agent.rules)
            initial.value = flow.copy(id = "delivery")
            saved = null
        }
        compose.onNodeWithText("Edit flow").assertIsDisplayed()
        checkSettings()
        toggleLink()
        checkSettings()
        compose.onNodeWithText("Save flow").performClick()
        compose.onNodeWithText("Connect an input node to an agent to start the flow.").assertIsDisplayed()
        compose.runOnIdle { assertNull(saved) }
    }

    private fun assertNoTriggerScope() {
        compose.onNodeWithText("When to trigger").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Trigger scope", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Same task").assertDoesNotExist()
        compose.onNodeWithText("Across tasks").assertDoesNotExist()
    }

    @Test
    fun flowEditorHighlightsEveryInputAndAnnouncesActivityWithoutNotifications() {
        val build = FlowAgent(id = "a", name = "Build", instructions = "Build the app.")
        val review = FlowAgent(id = "b", name = "Review", instructions = "Review the app.")
        val flow = Flow("f", "Delivery", listOf(listOf(build, review)))
        val run = FlowRun(flowId = "f", agentId = "b", status = "running")
        val runs = mutableStateOf(listOf(run, run.copy(flowId = "other")))
        var saved: Flow? = null
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { FlowEditor(flow, runs.value, false, true, null, { saved = it }, {}, flowTriggers = true) }
            }
        }
        compose.onNodeWithContentDescription("1 running").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Success from Input").assertDoesNotExist()
        compose.onNodeWithContentDescription("Failure from Input").assertDoesNotExist()
        compose.onNodeWithContentDescription("Output from Input").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithContentDescription("Input to Input").assertDoesNotExist()
        compose.onNodeWithContentDescription("Input to Review").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Failure from Review").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithContentDescription("Input to Build").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { runs.value = listOf(run, run.copy(id = "second")) }
        compose.onNodeWithContentDescription("2 running").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("2").assertDoesNotExist()
        compose.onNodeWithContentDescription("Input to Review").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Input to Build").assertDoesNotExist()
        compose.onNodeWithText("Node settings").assertDoesNotExist()
        compose.onNodeWithText("Review").performScrollTo().performClick()
        assertNoTriggerScope()
        compose.onNodeWithContentDescription("Add condition").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove condition: Review").assertDoesNotExist()
        compose.onNodeWithContentDescription("Verdict for Review: Failure").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Decrease required results for Review").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Increase required results for Review").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Save flow").performClick()
        compose.runOnIdle {
            val edited = requireNotNull(saved).stages.single().last()
            assertEquals(listOf(FlowRule("b", "failure")), edited.rules)
            assertEquals("flow", edited.payload().str("scope"))
            assertEquals(listOf(TriggerCondition("b", "failure", 2)), edited.trigger?.children)
        }
    }

    @Test
    fun timerDraftUsesPresetsAndValidatesCustomSecondsInNodeSettings() {
        val build = FlowAgent(id = "a", name = "Build", instructions = "Build the app.")
        val ship = FlowAgent(id = "b", name = "Ship", instructions = "Ship the app.", rules = listOf(FlowRule("a"))).replacePolicy()
        val flow = Flow(name = "Delivery", stages = listOf(listOf(build, ship)))
        var saved: Flow? = null
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { FlowEditor(flow, emptyList(), false, true, null, { saved = it }, {}, flowTriggers = true, flowTimers = true) }
            }
        }
        compose.onNodeWithText("Ship").performScrollTo().performClick()
        assertNoTriggerScope()
        compose.onNodeWithContentDescription("Remove condition: Build").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add condition").performScrollTo().performClick()
        compose.onNodeWithText("Build / Success").assertDoesNotExist()
        compose.onNodeWithText("Timer").performClick()
        compose.onNodeWithContentDescription("Timer duration: 1 min").performScrollTo().performClick()
        compose.onNodeWithText("5 min").performClick()
        compose.onNodeWithContentDescription("Timer duration: 5 min").performClick()
        compose.onNodeWithText("Custom…").performClick()
        compose.onNodeWithText("Duration in seconds").performTextReplacement("0")
        compose.onNodeWithText("Apply").assertIsNotEnabled()
        compose.onNodeWithText("Duration in seconds").performTextReplacement("45")
        compose.onNodeWithText("Apply").performClick()
        compose.onNodeWithContentDescription("Operator between Build and Timer: OR").performScrollTo().performClick()
        compose.onNodeWithText("Group both").performClick()
        compose.onNodeWithContentDescription("Remove timer: 45 sec").assertExists()
        compose.onNodeWithContentDescription("Remove condition: Build").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Remove timer: 45 sec").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Ship").performClick()
        compose.onNodeWithContentDescription("Timer duration: 45 sec").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Add condition").performScrollTo().performClick()
        compose.onNodeWithText("Build / Success").performClick()
        compose.onNodeWithContentDescription("Remove timer: 45 sec").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove condition: Build").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Save flow").performClick()
        compose.runOnIdle {
            val edited = saved!!.stages.single().last()
            assertEquals("flow", edited.payload().str("scope"))
            val (timer, condition) = edited.trigger!!.children
            assertEquals(45, (timer as TriggerTimer).durationSeconds)
            assertEquals(TriggerCondition("a", "success"), condition)
            assertEquals(ship.rules, edited.rules)
        }
    }

    @Test
    fun triggerMenuWithoutTimersRestoresMissingSwitchAndHumanOutputs() {
        val areas = FlowAgent("s", "Areas", switchNode = true, conditions = listOf(
            SwitchCondition("ui", "Frontend"), SwitchCondition("api", "Backend")))
        val review = FlowAgent("r", "Review", humanValidation = true)
        val rules = areas.conditions.map { FlowRule("s", "condition", conditionId = it.id) } + FlowRule("r", "failure")
        val tree = mutableStateOf(TriggerGroup().addCondition(rules.first()))
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Column(Modifier.requiredWidth(320.dp).verticalScrollCompat()) {
                        FlowTriggerTree(tree.value, listOf(areas, review).associateBy { it.id }, rules) { tree.value = it }
                    }
                }
            }
        }
        val add = compose.onNodeWithContentDescription("Add condition")
        add.performScrollTo().performClick()
        compose.onNodeWithText("Timer").assertDoesNotExist()
        compose.onAllNodesWithText("Areas / Frontend").assertCountEquals(1)
        compose.onNodeWithText("Areas / Backend").performClick()
        add.performScrollTo().performClick()
        compose.onNodeWithText("Review / Rejected").performClick()
        add.assertDoesNotExist()
        compose.runOnIdle { assertEquals(rules.map { it.triggerCondition() }, tree.value.children) }
    }

    @Test
    fun narrowDragPreviewCancelsOrMovesBothKindsOfRowsAcrossBrackets() {
        val names = listOf("Build", "Review", "Audit")
        val sources = names.associateWith { FlowAgent(id = it, name = it) }
        val rules = names.map { FlowRule(it) }
        val leaves = names.map { TriggerCondition(it, "success") }
        val timer = TriggerTimer("delay", 300)
        val initial = TriggerGroup("or", leaves + timer)
        val tree = mutableStateOf(initial)
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Column(Modifier.requiredWidth(320.dp).verticalScrollCompat()) {
                        FlowTriggerTree(tree.value, sources, rules) { tree.value = it }
                    }
                }
            }
        }
        fun handle(name: String) = compose.onNodeWithContentDescription("Reorder $name")
        fun move(from: String, to: String, drop: Boolean = true) {
            val start = handle(from).performScrollTo()
            val delta = handle(to).fetchSemanticsNode().boundsInRoot.center - start.fetchSemanticsNode().boundsInRoot.center
            start.performTouchInput {
                down(center)
                moveBy(delta / 2f)
                moveBy(delta / 2f)
                if (drop) up() else cancel()
            }
        }
        move("Timer", "Audit", drop = false)
        compose.runOnIdle { assertEquals(initial, tree.value) }
        move("Timer", "Audit")
        compose.onNodeWithContentDescription("Operator between Review and Timer: OR").performClick()
        compose.onNodeWithText("Group both").performClick()
        compose.onNodeWithContentDescription("Operator between Build and Review: OR").performClick()
        compose.onNodeWithText("AND").performClick()
        move("Audit", "Timer")
        val nested = TriggerGroup("or", listOf(leaves[1], leaves[2], timer))
        compose.runOnIdle { assertEquals(TriggerGroup("and", listOf(leaves[0], nested)), tree.value) }
        val duration = compose.onNodeWithContentDescription("Timer duration: 5 min").getUnclippedBoundsInRoot()
        assertEquals(compose.onNodeWithContentDescription("Verdict for Audit: Success").getUnclippedBoundsInRoot().left, duration.left)
        compose.onNodeWithContentDescription("Remove timer: 5 min").performClick()
        compose.runOnIdle { assertEquals(TriggerGroup("and", listOf(leaves[0], nested.copy(children = leaves.drop(1)))), tree.value) }
    }

    @Test
    fun narrowTriggerTreeGroupsNeighborsAndChangesOneLevelAtATime() {
        val names = listOf("Build", "Review", "Tests", "Audit")
        val sources = names.associateWith { FlowAgent(id = it, name = it) }
        val rules = names.map { FlowRule(it, "finished") }
        val leaves = names.map { TriggerCondition(it, "finished") }
        val tree = mutableStateOf(TriggerGroup("or", leaves))
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Column(Modifier.requiredWidth(320.dp).verticalScrollCompat()) {
                        FlowTriggerTree(tree.value, sources, rules) { tree.value = it }
                    }
                }
            }
        }
        fun pick(index: Int) = compose.onNodeWithContentDescription("Operator between ${names[index]} and ${names[index + 1]}: OR")
            .performScrollTo().performClick()
        fun choice(value: String) = compose.onNode(hasText(value) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected))
        pick(2)
        choice("OR").assertIsSelected()
        compose.onNodeWithText("Group both").performClick()
        pick(2)
        choice("AND").performClick()
        pick(1)
        compose.onNodeWithText("Group both").performClick()
        pick(0)
        choice("AND").performClick()
        val pair = TriggerGroup("and", leaves.takeLast(2))
        compose.runOnIdle {
            assertEquals(TriggerGroup("and", listOf(leaves[0], TriggerGroup("or", listOf(leaves[1], pair)))), tree.value)
        }
        val plus = compose.onNodeWithContentDescription("Increase required results for Audit").performScrollTo()
        val bounds = plus.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(bounds.right <= compose.onRoot().getUnclippedBoundsInRoot().right)
        pick(1)
        compose.onNodeWithText("Ungroup").performClick()
        compose.runOnIdle { assertEquals(TriggerGroup("and", listOf(leaves[0], leaves[1], pair)), tree.value) }
        compose.onNodeWithContentDescription("Verdict for Review: Either").performScrollTo().performClick()
        choice("Failure").performClick()
        compose.onNodeWithContentDescription("Verdict for Review: Failure").assertIsEnabled()
    }

    @Test
    fun flowListKeepsConversationMenuWhileLoadingEmptyOrInError() {
        val ready = MobileState(Endpoints(), connected = true, agentFlows = true)
        val state = mutableStateOf(ready.copy(flowOperation = "flow.list"))
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { FlowsScreen(state.value, controller, "", {}) {} } }
        }
        fun assertList() {
            compose.onNodeWithText("Flows").assertIsDisplayed().assertHasNoClickAction()
            compose.onNodeWithContentDescription("Open conversations").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        }
        assertList()
        compose.onNodeWithContentDescription("Loading flows…").assertIsDisplayed()
        compose.onNodeWithText("New flow").assertIsNotEnabled()
        compose.runOnIdle { state.value = ready.copy(flowError = "Could not load flows.") }
        assertList()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.runOnIdle { state.value = ready }
        assertList()
        compose.onNodeWithText("No flows yet.").assertIsDisplayed()
        compose.onNodeWithText("New flow").performClick()
        compose.onNodeWithText("Save flow").assertIsDisplayed()
        compose.onNodeWithContentDescription("Open conversations").assertDoesNotExist()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        assertList()
    }

    @Test
    fun narrowSwitchJobTabsWrapAndOpenTheSameJobFromBothMatches() {
        val input = FlowAgent(id = "start", name = "Input", input = true)
        val conditions = listOf("Web", "Mobile", "Backend", "Docs").map { SwitchCondition(it, it) }
        val router = FlowAgent(id = "switch", name = "Route", switchNode = true, conditions = conditions,
            rules = listOf(FlowRule(input.id, "input")))
        val flow = Flow("f", "Delivery", listOf(listOf(input, router)), graph = true)
        val job = FlowRun("r", "f", "1", router.id, router.name, "s1", status = "success", switchNode = true,
            results = conditions.map { SwitchResult(it.id, it.name, it.id in setOf("Web", "Backend"), "Evaluated") })
        val state = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow), runs = listOf(job)))
        val opened = mutableListOf<String>()
        compose.runOnIdle {
            val controller = ViewModelProvider(compose.activity)[MobileViewModel::class.java].controller
            compose.activity.setContent {
                SosTheme { Box(Modifier.requiredWidth(320.dp)) { FlowsScreen(state, controller, flow.id, {}) { opened.add(it) } } }
            }
        }
        flowNode("Route").performScrollTo().performClick()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(1)
        val first = compose.onNodeWithText("Running 0").assertIsSelected().getUnclippedBoundsInRoot()
        val last = compose.onNodeWithText("All 1").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(last.top >= first.bottom && last.bottom - last.top >= 48.dp)
        for (name in listOf("Web 1", "Backend 1")) {
            compose.onNodeWithText(name).performTouchInput { click() }
            compose.onNodeWithText(name).assertIsSelected()
            compose.onNodeWithText("Evaluated").performScrollTo().performClick()
        }
        compose.runOnIdle { assertEquals(listOf("s1", "s1"), opened) }
        compose.onNodeWithText("Mobile 0").performClick().assertIsSelected()
        compose.onNodeWithText("No jobs in this tab.").assertIsDisplayed()
    }

    @Test
    fun switchEditorSupportsModelThinkingAndFourPortsOnANarrowScreen() {
        val input = FlowAgent(id = "start", name = "Input", input = true)
        val agent = FlowAgent(id = "build", name = "Build", instructions = "Build it.", selection = ModelSelection("openai", "build"))
        val rows = listOf("Code", "Docs", "Tests", "Other").map { SwitchCondition(it, it, "Includes $it.") }
        val node = FlowAgent(id = "route", name = "Route", switchNode = true, conditions = rows, mode = "sane", policy = "any",
            rules = listOf(FlowRule(input.id, "input")),
            criterion = "", onSuccess = "", onFailure = "")
        val flow = Flow("f", "Delivery", listOf(listOf(input, node, agent)), graph = true)
        val width = mutableStateOf(320.dp)
        val info = obj("agent_flows" to true, "flow_model_selection" to true, "flow_switch" to true,
            "provider" to "openai", "model" to "chat", "reasoning" to "low")
        val wire = FixtureWire(info)
        val controller = wire.controller
        var saved: Flow? = null
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Box(Modifier.requiredWidth(width.value)) {
                        FlowEditor(flow, emptyList(), false, true, null, { saved = it }, {}, flowTriggers = true,
                            flowTimers = true, modelController = controller, flowSwitch = true)
                    }
                }
            }
        }
        compose.onNodeWithContentDescription("Success from Route").assertDoesNotExist()
        compose.onNodeWithContentDescription("Failure from Route").assertDoesNotExist()
        fun checkPorts(vertical: Boolean) {
            val card = flowNode("Route").getUnclippedBoundsInRoot()
            val side = card.right - card.left
            assertEquals(side.value, (card.bottom - card.top).value, 1f)
            rows.forEachIndexed { index, row ->
                val port = compose.onNodeWithContentDescription("${row.name} from Route").getUnclippedBoundsInRoot()
                val label = compose.onNodeWithText(row.name, useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue(label.left >= card.left && label.right <= card.right && label.top >= card.top && label.bottom <= card.bottom)
                val center = side * ((index + .5f) / rows.size)
                if (vertical) {
                    assertEquals(card.bottom.value, (port.bottom - 24.dp).value, 1f)
                    assertEquals((card.left + center).value, ((port.left + port.right) / 2).value, 1f)
                } else {
                    assertEquals(card.right.value, (port.right - 24.dp).value, 1f)
                    assertEquals((card.top + center).value, ((port.top + port.bottom) / 2).value, 1f)
                }
            }
        }
        fun toggle(name: String) {
            val port = compose.onNodeWithContentDescription("$name from Route").performScrollTo().assertIsDisplayed()
            val bounds = port.getUnclippedBoundsInRoot()
            assertTrue(bounds.right - bounds.left >= 48.dp)
            port.performClick().assertIsSelected()
            compose.onNodeWithContentDescription("Input to Build").performScrollTo().performClick()
        }
        checkPorts(false)
        rows.forEach { toggle(it.name) }
        toggle("Docs")
        compose.onNodeWithContentDescription("Docs from Route").performScrollTo().performClick()
        switchLayout("vertical").performScrollTo().performClick()
        compose.runOnIdle { width.value = 300.dp }
        checkPorts(true)
        // performScrollTo targets the graph's horizontal scroll, not the editor's vertical scroll.
        compose.onRoot().performTouchInput { swipeUp() }
        val docs = compose.onNodeWithContentDescription("Docs from Route").assertIsSelected()
        compose.onNodeWithContentDescription("Input to Build").performScrollTo().assertIsDisplayed().performClick()
        docs.assertIsNotSelected()
        toggle("Docs")
        switchLayout("horizontal").performScrollTo().performClick()
        checkPorts(false)
        try {
            compose.runOnIdle { controller.connect("Fixture", "wss://daemon.test", "0".repeat(64)) }
            // The right-hand ports start at the center of the square. Tap the node title instead.
            compose.onNodeWithText("Route", useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
            for (setting in listOf("Mode", "Instructions", "What counts as success?", "Push notifications", "Receive in Inbox", "When to trigger")) {
                compose.onNodeWithText(setting).assertDoesNotExist()
            }
            compose.onNodeWithContentDescription("Choose icon and color").assertDoesNotExist()
            compose.onNodeWithText("Model & reasoning").performScrollTo().assertIsDisplayed()
            val slider = compose.onNodeWithContentDescription("Thinking")
            slider.assertDoesNotExist()
            compose.onNodeWithText("Select model").performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals("model.list", wire.request.kind)
                wire.replies.trySend(obj("type" to "model.listed", "requestId" to wire.request.str("requestId"),
                    "models" to listOf(obj("provider" to "openai", "model" to "router", "max_context" to 65_536))))
            }
            compose.onNodeWithText("router").performClick()
            compose.onNodeWithText("Context budget").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals("reasoning.list", wire.request.kind)
                assertEquals("openai", wire.request.str("provider"))
                assertEquals("router", wire.request.str("model"))
                wire.replies.trySend(obj("type" to "reasoning.listed", "requestId" to wire.request.str("requestId"),
                    "provider" to "openai", "model" to "router", "levels" to listOf("high", "xhigh")))
            }
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Inherit from task"))
            slider.performScrollTo().performTouchInput { click(center) }
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "High"))
            slider.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Inherit from task"))
            slider.performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "High"))
            compose.onNodeWithText("Conditions").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("4/4").assertIsDisplayed()
            compose.onNodeWithContentDescription("Increase conditions").assertIsNotEnabled()
            compose.onAllNodesWithText("Satisfied when").assertCountEquals(4)
            compose.onNodeWithContentDescription("Remove condition 3").performScrollTo().performClick()
            compose.onNodeWithText("3/4").performScrollTo().assertIsDisplayed()
            compose.onNode(hasSetTextAction() and hasText("Other")).performScrollTo().performTextReplacement("Misc")
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithContentDescription("Misc from Route").assertExists()
            compose.onNodeWithText("Save flow").performClick()
            compose.runOnIdle {
                val (_, route, destination) = requireNotNull(saved).stages.single()
                assertEquals(ModelSelection("openai", "router", reasoning = "high"), route.selection)
                assertEquals(listOf("Code", "Other"), destination.rules.map { it.conditionId })
                assertEquals("reasoning.list", wire.request.kind)
                assertEquals(info, controller.state.value.info)
            }
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun evaluatedSwitchOpensFromAllAndReevaluatesInTheSameJob() {
        val input = FlowAgent(id = "start", name = "Input", input = true)
        val router = FlowAgent(id = "route", name = "Switch", switchNode = true, mode = "sane",
            conditions = listOf(SwitchCondition("web", "Web")), rules = listOf(FlowRule(input.id, "input")))
        val flow = Flow("f", "Delivery", listOf(listOf(input, router)), graph = true)
        val info = obj("agent_flows" to true, "flow_switch" to true, "model" to "router", "reasoning" to "high")
        val wire = FixtureWire(info)
        val controller = wire.controller
        val message = "Restore drafts on web."
        val initial = listOf(obj("id" to "web", "name" to "Web", "satisfied" to false, "reason" to "No web changes."))
        val matched = listOf(obj("id" to "web", "name" to "Web", "satisfied" to true, "reason" to "Restore web drafts."))
        val session = obj("id" to "s")
        var revision = 1
        fun snapshot(): Record {
            val job = obj("id" to "r", "flowId" to "f", "agentId" to "route", "agentName" to "Switch", "taskId" to "1",
                "sessionId" to "s", "anchor" to "work", "runNumber" to 1, "switchNode" to true,
                "status" to if (revision == 2) "running" else "success", "canReevaluate" to (revision != 2),
                "switchActivation" to if (revision == 1) "a1" else "a2", "switchMessage" to if (revision == 1) "" else message,
                "results" to when (revision) { 1 -> initial; 2 -> emptyList(); else -> matched },
                "switchHistory" to if (revision == 1) emptyList() else listOf(obj("id" to "a1", "status" to "success", "results" to initial)))
            return obj("flows" to listOf(flow.payload()), "tasks" to listOf(obj("id" to "1", "flowId" to "f", "request" to "Restore drafts.")),
                "runs" to listOf(job), "queues" to emptyList<Record>())
        }
        wire.respond = { request ->
            fun reply(type: String, vararg fields: Pair<String, Any?>) {
                wire.replies.trySend(obj("type" to type, "requestId" to request.str("requestId"), *fields))
            }
            when (request.kind) {
                "flow.list" -> reply("flow.state", "state" to snapshot(), "flowRevision" to revision)
                "session.attach" -> {
                    reply("session.attach_started", "sessionId" to "s", "session" to session, "purpose" to "page", "messageCount" to 0)
                    reply("session.attached", "sessionId" to "s", "info" to info, "messageCount" to 0)
                }
                "btw.list" -> reply("btw.listed")
                "flow.resume" -> {
                    assertEquals(message, request.str("text"))
                    assertEquals("a1", request.str("switchActivation"))
                    reply("message.accepted", "session" to session)
                    revision = 2
                    controller.listFlows()
                }
            }
        }
        try {
            compose.runOnIdle { controller.connect("Fixture", "wss://daemon.test", "0".repeat(64)) }
            compose.waitUntil(5_000) { controller.state.value.flowState.runs.isNotEmpty() }
            compose.runOnIdle {
                compose.activity.setContent {
                    val state = controller.state.collectAsState().value
                    SosTheme {
                        if (state.sessionId.isBlank()) FlowsScreen(state, controller, flow.id, {}) { controller.task { controller.attach(it) } }
                        else DiscussionScreen(state, controller, command = { false }, onParent = {}, onSide = {},
                            onConnect = {}, onSessions = {}, locate = null, consumeLocate = {})
                    }
                }
            }
            flowNode("Switch").performScrollTo().performClick()
            compose.onNodeWithText("Web 0").assertExists()
            compose.onNodeWithText("All 1").performScrollTo().performClick()
            compose.onNodeWithText("Evaluated").performScrollTo().performClick()
            compose.onNodeWithText("Web · Not satisfied").assertIsDisplayed()
            compose.onNodeWithText("Same job").assertIsDisplayed()
            compose.onNodeWithText("router").assertHasNoClickAction()
            val send = compose.onNodeWithContentDescription("Re-evaluate Switch")
            send.assertIsNotEnabled()
            compose.onNode(hasSetTextAction()).performTextInput(message)
            send.assertIsEnabled().performClick()
            compose.waitUntil(5_000) { controller.state.value.flowRun?.status == "running" }
            send.assertDoesNotExist()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("Evaluating conditions…").assertIsDisplayed()
            compose.onNodeWithText("Cancel execution").assertIsEnabled()
            compose.runOnIdle {
                revision = 3
                wire.replies.trySend(obj("type" to "execution.completed"))
                controller.listFlows()
            }
            compose.waitUntil(5_000) { controller.state.value.resumableFlowRun != null }
            compose.onNodeWithText(message).assertIsDisplayed()
            compose.onNodeWithText("Restore web drafts.").assertIsDisplayed()
            compose.onNodeWithText("No web changes.").performScrollTo().assertIsDisplayed()
            send.assertIsNotEnabled()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun switchHistoryShowsFactsWithoutAssistantOrSuccessFlag() {
        val source = FlowRun(id = "source", agentName = "Implement", status = "success", output = "Updated files.")
        val run = FlowRun(id = "check", agentName = "Route", sessionId = "s", anchor = "work", status = "success", switchNode = true,
            parents = listOf(source.id), previousContext = listOf(source.id),
            results = listOf(SwitchResult("a", "Code", true, "Two files changed."), SwitchResult("b", "Docs", false, "No document changed.")))
        fun row(id: String, role: String, text: String) = obj("id" to id, "role" to role,
            "content" to listOf(obj("type" to "text", "text" to text)))
        showDiscussion(MobileState(Endpoints(), connected = true, session = obj("id" to "s"), agentFlows = true,
            info = obj("model" to "router", "reasoning" to "high"),
            flowState = FlowState(runs = listOf(source, run)), records = listOf(row("work", "user", "Review this."),
                row("reply", "assistant", "Provider response"))))
        compose.onNodeWithText("Evaluated").assertIsDisplayed()
        compose.onNodeWithText("Code · Satisfied").assertIsDisplayed()
        compose.onNodeWithText("Docs · Not satisfied").assertIsDisplayed()
        compose.onNodeWithText("No document changed.").assertIsDisplayed()
        compose.onNodeWithText("router").assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("High").assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("Provider response").assertDoesNotExist()
        compose.onNodeWithText("Success").assertDoesNotExist()
        compose.onNode(withStatus("Success")).assertDoesNotExist()
        compose.onNodeWithContentDescription("Re-evaluate Switch").assertDoesNotExist()
        compose.onNodeWithText("Review this.").assertIsDisplayed()
        compose.onNodeWithText(source.output).assertDoesNotExist()
        compose.onNodeWithText("Previous context").performClick()
        compose.onNodeWithText(source.output).assertIsDisplayed()
        compose.onNodeWithText("Evaluated").assertIsDisplayed()
    }

    @Test
    fun interruptedSwitchShowsOnlyTheDaemonMessage() {
        for ((status, message) in listOf("cancelled" to "Switch evaluation cancelled.", "error" to "Invalid or incomplete Switch evaluation.")) {
            val run = FlowRun(id = "check", agentName = "Route", sessionId = "s", anchor = "work", status = status,
                switchNode = true, output = message)
            fun row(id: String, role: String, text: String) = obj("id" to id, "role" to role,
                "content" to listOf(obj("type" to "text", "text" to text)))
            showDiscussion(MobileState(Endpoints(), connected = true, session = obj("id" to "s"), agentFlows = true,
                flowState = FlowState(runs = listOf(run)), records = listOf(row("work", "user", "Review this."),
                    row("reply", "assistant", "Provider response"))))
            compose.onNodeWithText(message).assertIsDisplayed()
            compose.onNodeWithText("Provider response").assertDoesNotExist()
        }
    }

    @Test
    fun agentEditorKeepsRunningActivityAndBothNotificationChannelsIndependent() {
        val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build"))))
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { FlowEditor(flow, emptyList(), false, true, null, {}, {}, flowTriggers = false) }
            }
        }
        flowNode("Build").performScrollTo().performClick()
        compose.onNodeWithText("Push notifications").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Receive in Inbox").performScrollTo().assertIsDisplayed()
        for (label in listOf("Running", "Success", "Failure")) {
            val checks = compose.onAllNodes(hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
            checks.assertCountEquals(2)
            checks[0].performScrollTo().assertIsOff().performClick().assertIsOn()
            checks[1].performScrollTo().assertIsOff().performClick().assertIsOn()
            checks[0].performScrollTo().performClick().assertIsOff()
            checks[1].assertIsOn()
        }
        compose.onNodeWithText("Show activity while running").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText("Done").performClick()
        flowNode("Build").performClick()
        compose.onAllNodesWithText("Running")[0].performScrollTo().assertIsOff()
        compose.onAllNodesWithText("Running")[1].performScrollTo().assertIsOn()
        compose.onNodeWithText("Show activity while running").performScrollTo().assertIsOn()
    }

    @Test
    fun validationEditorShowsItsSourceAndOnlyArrivalNotification() {
        val source = FlowAgent(id = "a", name = "Implement")
        val input = FlowAgent(id = "i", name = "Input", input = true)
        val flow = Flow("f", "Delivery", listOf(listOf(input, source)), graph = true)
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    FlowEditor(flow, emptyList(), false, true, null, {}, {}, flowTriggers = true, flowHumanValidation = true)
                }
            }
        }
        compose.onNodeWithText("Add node").performClick()
        compose.onNodeWithText("Human validation").performClick()
        compose.onNode(hasSetTextAction() and hasText("Human validation")).assertIsFocused()
        compose.onNodeWithContentDescription("Add condition").assertDoesNotExist()
        for (setting in listOf("Mode", "Model", "Instructions", "What counts as success?", "Receive in Inbox", "Show activity while running")) {
            compose.onNodeWithText(setting).assertDoesNotExist()
        }
        compose.onNodeWithText("When a decision is needed, it appears in Inbox even if push is off.").performScrollTo().assertIsDisplayed()
        val notification = compose.onNodeWithText("Push notifications")
        notification.performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithContentDescription("Approved from Human validation").assertExists()
        compose.onNodeWithContentDescription("Rejected from Human validation").assertExists()
        compose.onNodeWithContentDescription("Success from Implement").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Input to Human validation").performScrollTo().performClick()
        flowNode("Human validation").performScrollTo().performClick()
        compose.onNodeWithText("Implement / Success").performScrollTo().assertIsDisplayed()
        notification.performScrollTo().assertIsOn()
    }

    @Test
    fun validationHandsDisappearDuringChatAndReturnWithoutUnreadAnchorsAtNarrowWidths() {
        val validation = FlowAgent(id = "v", name = "Human validation", humanValidation = true)
        val flow = Flow("f", "Delivery", listOf(listOf(validation, FlowAgent(id = "a"))))
        val run = mutableStateOf(FlowRun(flowId = "f", agentId = "v", humanValidation = true,
            status = "waiting", awaitingDecision = true, unread = true))
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    Column(Modifier.requiredWidth(320.dp)) {
                        InboxSignals(FlowState(listOf(flow), runs = listOf(run.value)))
                        JobSignal(run.value)
                        FlowSignals(listOf(run.value), listOf(flow))
                        FlowGraph(flow, listOf(run.value), null, {})
                    }
                }
            }
        }
        val hands = compose.onAllNodesWithContentDescription("Awaiting decision", useUnmergedTree = true)
        val anchors = compose.onAllNodesWithContentDescription("Unread results", useUnmergedTree = true)
        hands.assertCountEquals(2)
        anchors.assertCountEquals(0)
        repeat(2) { hands[it].assertIsDisplayed() }
        compose.runOnIdle { run.value = run.value.copy(status = "running") }
        hands.assertCountEquals(0)
        anchors.assertCountEquals(0)
        compose.runOnIdle { run.value = run.value.copy(status = "waiting", unread = false) }
        hands.assertCountEquals(2)
        anchors.assertCountEquals(0)
        compose.runOnIdle { run.value = run.value.copy(status = "success", awaitingDecision = false) }
        hands.assertCountEquals(0)
        compose.onNode(withStatus("Approved")).assertIsDisplayed()
    }

    @Test
    fun narrowFlowHeadingShowsActivityButNotPendingDecisions() {
        val source = FlowAgent(id = "a", name = "Implement", notify = true)
        val flow = Flow("f", "A very long flow name for a small screen", listOf(listOf(source)), version = 123)
        // A removed validation still has jobs in an earlier flow version, but no matching node.
        val runs = listOf(FlowRun(id = "running", flowId = "f", agentId = "a", status = "running"),
            FlowRun(id = "pending", flowId = "f", agentId = "v", status = "waiting", humanValidation = true,
                awaitingDecision = true, unread = true))
        val state = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow), runs = runs))
        compose.runOnIdle {
            val controller = ViewModelProvider(compose.activity)[MobileViewModel::class.java].controller
            compose.activity.setContent {
                SosTheme { Box(Modifier.requiredWidth(280.dp)) { FlowsScreen(state, controller, flow.id, {}) {} } }
            }
        }
        compose.onNodeWithContentDescription("Awaiting decision").assertDoesNotExist()
        val buoy = compose.onNodeWithContentDescription("Running").assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithContentDescription("Unread results").assertDoesNotExist()
        assertTrue(buoy.right - buoy.left >= 27.dp)
        assertTrue(compose.onNodeWithText("v123").assertIsDisplayed().getUnclippedBoundsInRoot().right <= buoy.left)
        compose.onNodeWithText("Flow Inbox").assertDoesNotExist()
        compose.onNodeWithText("Add task").assertIsDisplayed()
    }

    @Test
    fun agentActivityWrapsAndStaysBetweenPorts() {
        val runs = listOf(FlowRun(flowId = "f", agentId = "a", status = "running"),
            FlowRun(flowId = "f", agentId = "a", status = "success", unread = true))
        val name = mutableStateOf("QA")
        val edit = mutableStateOf(false)
        compose.runOnIdle {
            compose.activity.setContent {
                val agent = FlowAgent(id = "a", name = name.value)
                val flow = Flow("f", "Delivery", listOf(listOf(agent, FlowAgent(id = "b"))))
                SosTheme {
                    Box(Modifier.requiredWidth(320.dp)) {
                        FlowGraphViewport(flow.id) { vertical ->
                            FlowGraph(flow, runs, null, {}, onConnect = if (edit.value) ({ _, _ -> }) else null,
                                pendingCounts = if (edit.value) emptyMap() else mapOf("a" to 2), vertical = vertical)
                        }
                    }
                }
            }
        }
        val buoy = compose.onNodeWithContentDescription("1 running", useUnmergedTree = true)
        compose.onNodeWithContentDescription("Unread results", useUnmergedTree = true).assertDoesNotExist()
        fun checkLayout(wrapped: Boolean, sidePorts: Boolean = false) {
            val label = compose.onNodeWithText(name.value, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val first = buoy.assertIsDisplayed().getUnclippedBoundsInRoot()
            val card = flowNode(name.value).getUnclippedBoundsInRoot()
            assertTrue(label.top >= card.top + 16.dp)
            if (wrapped) {
                assertTrue(label.bottom <= first.top)
                if (!sidePorts) assertEquals((first.left - card.left).value, (card.right - first.right).value, 1f)
            } else assertTrue(label.right <= first.left && label.bottom > first.top)
            val next = if (edit.value) compose.onNodeWithContentDescription("Success from ${name.value}")
                else compose.onNodeWithText("2 pending", useUnmergedTree = true)
            val bounds = next.getUnclippedBoundsInRoot()
            if (sidePorts) assertTrue(first.right <= bounds.left && label.right <= bounds.left)
            else assertTrue(first.bottom <= bounds.top)
        }
        checkLayout(wrapped = false)
        compose.runOnIdle { name.value = "A very long agent name that cannot fit on one line" }
        checkLayout(wrapped = true)
        compose.runOnIdle { edit.value = true }
        checkLayout(wrapped = true, sidePorts = true)
        switchLayout("vertical").performClick()
        checkLayout(wrapped = true)
    }

    private fun showFlowDrawer(live: FlowState): androidx.compose.runtime.MutableState<MobileState> {
        val state = mutableStateOf(MobileState(Endpoints(), connected = true, agentFlows = true, flowState = live))
        val drawer = mutableStateOf(true)
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent {
                SosTheme {
                    if (drawer.value) ConversationsDrawer(true, true, state.value, controller, false, {}, {}, {}, {}) {
                        if (it == Screen.FLOWS) drawer.value = false
                    } else FlowsScreen(state.value, controller, "", { drawer.value = true }) {}
                }
            }
        }
        return state
    }

    @Test
    fun flowListAndDrawerShowActivityUntilTheLastAgentStops() {
        val first = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", notify = false))))
        val second = first.copy(id = "other", name = "Other")
        val running = FlowRun(id = "r1", flowId = first.id, agentId = "a", status = "running")
        val other = running.copy(id = "r2", flowId = second.id)
        val waiting = FlowRun(id = "r3", flowId = first.id, status = "waiting", humanValidation = true, awaitingDecision = true)
        val live = FlowState(listOf(first, second), runs = listOf(running, other, waiting))
        val state = showFlowDrawer(live)
        val active = hasContentDescription("Running")
        val hand = hasContentDescription("Awaiting decision")
        val buoys = compose.onAllNodes(active, useUnmergedTree = true)
        fun checkBuoy(index: Int, label: String, drawer: Boolean = false) {
            val icon = buoys[index].assertIsDisplayed().getUnclippedBoundsInRoot()
            val text = if (drawer) hasText(label) and hasAnyAncestor(hasClickAction()) else hasText(label)
            val title = compose.onNode(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(icon.right <= title.left && icon.bottom > title.top && icon.top < title.bottom)
        }
        checkBuoy(0, "Flows", drawer = true)
        compose.onNodeWithText("Flow Inbox").assert(hand)
        compose.onNode(hasText("Flows") and hasClickAction()).assert(active and !hand).performClick()
        buoys.assertCountEquals(3)
        compose.onAllNodes(hand, useUnmergedTree = true).assertCountEquals(0)
        checkBuoy(0, "Flows")
        checkBuoy(1, "Delivery")
        checkBuoy(2, "Other")
        compose.onNodeWithText("Delivery").assert(active and !hand)
        compose.onNodeWithText("Deletion locked", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete flow Other").assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(flowState = live.copy(runs = listOf(other, waiting))) }
        buoys.assertCountEquals(2)
        checkBuoy(0, "Flows")
        compose.onNodeWithText("Delivery").assert(!active and !hand)
        compose.onNodeWithText("Other").assert(active)
        compose.runOnIdle { state.value = state.value.copy(flowState = live.copy(runs = listOf(other.copy(status = "queued"), waiting))) }
        buoys.assertCountEquals(0)
        compose.onAllNodes(hand, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithContentDescription("Delete flow Other").assertIsNotEnabled()
        compose.onNodeWithText("Update the daemon to delete flows.").assertDoesNotExist()
        compose.onNodeWithContentDescription("Open conversations").performClick()
        compose.onNode(hasText("Flows") and hasClickAction()).assert(!active and !hand)
        compose.onNodeWithText("Flow Inbox").assert(hand)
    }

    @Test
    fun unreadResultsShowOnlyInInboxAndKeepTheirJobStatusThroughFlows() {
        val build = FlowAgent(id = "a", name = "Build", notify = true, notifyFailure = true, notifySuccess = true)
        val review = FlowAgent(id = "b", name = "Review")
        val flow = Flow("f", "Delivery", listOf(listOf(build, review)), version = 3)
        val failure = FlowRun("r1", "f", "1", "a", "Build", "s1", status = "failure", unread = true)
        val quiet = FlowRun("r2", "f", "1", "b", "Review", "s2", status = "success")
        val running = FlowRun("r3", "f", "2", "a", "Build", "s3", status = "running")
        val success = failure.copy(id = "r4", runNumber = 3, sessionId = "s4", status = "success")
        val queued = running.copy(id = "r5", runNumber = 4, sessionId = "", status = "queued")
        val live = FlowState(listOf(flow, flow.copy(id = "other", name = "Other")),
            listOf(FlowTask("1", "f", "Check the release")), listOf(quiet, queued, success, failure, running))
        val state = showFlowDrawer(live)
        val unread = hasContentDescription("Unread results")
        val active = hasContentDescription("Running")
        val inbox = compose.onNodeWithText("Flow Inbox")
        val heading = compose.onNode(hasText("Flows") and !hasClickAction())
        val flows = compose.onNode(hasText("Flows") and hasClickAction())
        val newChat = compose.onNodeWithText("New session").assertIsDisplayed().getUnclippedBoundsInRoot()
        val sessions = compose.onNodeWithText("Sessions").assertIsDisplayed().getUnclippedBoundsInRoot()
        val hand = hasContentDescription("Awaiting decision")
        val headingBounds = heading.assertIsDisplayed().getUnclippedBoundsInRoot()
        val inboxBounds = inbox.assertIsDisplayed().assert(unread and !hand).getUnclippedBoundsInRoot()
        val flowBounds = flows.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(headingBounds.bottom <= inboxBounds.top)
        assertTrue(inboxBounds.bottom <= flowBounds.top)
        assertTrue(flowBounds.bottom <= sessions.top)
        assertTrue(sessions.bottom <= newChat.top)
        compose.onNodeWithContentDescription("Conversation actions").performClick()
        compose.onNodeWithText("Select").performClick()
        heading.assertDoesNotExist()
        inbox.assertDoesNotExist()
        flows.assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        val pending = FlowRun(id = "v", flowId = "f", humanValidation = true, status = "waiting", awaitingDecision = true)
        compose.runOnIdle { state.value = state.value.copy(flowState = live.copy(runs = live.runs + pending)) }
        inbox.assert(unread and hand)
        flows.assert(active and !unread and !hand).performClick()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.onNodeWithText("Other").assert(!unread and !active)
        compose.onNodeWithText("Delivery").assert(active and !unread and !hand).performClick()
        compose.runOnIdle { state.value = state.value.copy(flowState = live) }
        val version = compose.onNodeWithText("v3").getUnclippedBoundsInRoot()
        val buoy = compose.onNode(active).getUnclippedBoundsInRoot()
        assertTrue(version.right <= buoy.left)
        compose.onNodeWithContentDescription("Open conversations").assertDoesNotExist()
        val node = compose.onNodeWithContentDescription("1 running")
        val clear = compose.onNodeWithText("Clear all")
        node.assert(hasText("Build")).assert(!unread)
        inbox.assertDoesNotExist()
        val task = compose.onNodeWithText("#1 Check the release")
        task.assert(hasText("3 jobs")).performClick()
        compose.onNode(hasText("Build #1", substring = true) and withStatus("Failure")).assertExists()
        compose.onNodeWithContentDescription("Previous step").performClick()
        compose.onNode(hasText("Build #3", substring = true) and withStatus("Success")).assertExists()
        compose.onAllNodes(unread, useUnmergedTree = true).assertCountEquals(0)
        clear.assertDoesNotExist()
        task.performClick()
        flowNode("Review").assert(!unread).performScrollTo().performClick()
        compose.onNodeWithText("Success 1").performClick()
        clear.assertDoesNotExist()
        compose.onNode(hasText("Review") and withStatus("Success")).assert(!unread)
        node.performClick()
        clear.assertDoesNotExist()
        checkActivity("Jobs 4", 1)
        val list = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        list.performScrollToIndex(1)
        compose.onNodeWithText("All 4").performClick()
        list.performScrollToKey(queued.id)
        compose.onNode(withStatus("Queued")).assertIsDisplayed()
        val failedJob = hasText("Build") and withStatus("Failure")
        val successfulJob = hasText("Build") and withStatus("Success")
        compose.onNode(failedJob).assert(!unread)
        compose.onNode(successfulJob).assert(!unread)
        val summary = compose.onNodeWithText("#1 Check the release", useUnmergedTree = true)
        val left = summary.getUnclippedBoundsInRoot().left
        val inFailedRow = hasAnyAncestor(hasClickAction() and hasAnyDescendant(hasText("#1 Check the release")))
        val flagNode = compose.onNode(withStatus("Failure") and inFailedRow, useUnmergedTree = true)
        val flag = flagNode.getUnclippedBoundsInRoot()
        assertTrue(flag.right < left)
        fun read(job: FlowRun) = compose.runOnIdle {
            val current = state.value.flowState
            state.value = state.value.copy(flowState = current.copy(runs = current.runs.map {
                if (it.id == job.id) it.copy(unread = false) else it
            }))
        }
        read(failure)
        compose.onNode(failedJob).assert(!unread)
        assertEquals(left, summary.getUnclippedBoundsInRoot().left)
        assertEquals(flag.left, flagNode.getUnclippedBoundsInRoot().left)
        compose.onNode(successfulJob).assert(!unread)
        list.performScrollToIndex(0)
        node.assert(!unread)
        read(success)
        flowNode("Build").assertIsSelected().assert(hasContentDescription("1 running")).assertIsDisplayed()
        clear.assertDoesNotExist()
        compose.onAllNodes(unread).assertCountEquals(0)
        list.performScrollToIndex(1)
        compose.onNode(successfulJob).assert(!unread)
        compose.onNode(failedJob).assert(!unread).assertIsEnabled()
        compose.onNode(withStatus("Running")).assertIsDisplayed()
        list.performScrollToIndex(0)
        flowNode("Input").performClick()
        task.performClick()
        compose.onNodeWithText("Build #1").assert(!unread).assertIsEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Delivery").assert(!unread)
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.onNodeWithContentDescription("Open conversations").performClick()
        assertEquals(newChat.top, compose.onNodeWithText("New session").assertIsDisplayed().getUnclippedBoundsInRoot().top)
        compose.onNodeWithText("New flow").assertDoesNotExist()
        assertEquals(headingBounds.top, heading.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        assertEquals(inboxBounds.top, inbox.assertIsDisplayed().assert(!unread and !hand).getUnclippedBoundsInRoot().top)
        flows.assertIsDisplayed().assert(!unread)
    }

    @Test
    fun drawerInboxReturnsToThePreviousScreenWithoutReadingJobs() {
        val wire = FixtureWire(obj("agent_flows" to true))
        val controller = wire.controller
        val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build", notifyFailure = true))))
        val task = obj("id" to "1", "flowId" to "f", "request" to "Check")
        val job = obj("id" to "r", "flowId" to "f", "taskId" to "1", "agentId" to "a", "agentName" to "Build",
            "status" to "error", "unread" to true)
        val snapshot = obj("flows" to listOf(flow.payload()), "tasks" to listOf(task), "runs" to listOf(job),
            "queues" to emptyList<Record>())
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent { MobileApp(controller) }
            }
            compose.runOnIdle {
                assertEquals("flow.list", wire.request.kind)
                wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                    "flowRevision" to 1, "state" to snapshot))
            }
            val menu = compose.onNodeWithContentDescription("Open conversations")
            val inbox = compose.onNodeWithText("Flow Inbox")
            menu.performClick()
            inbox.assertIsDisplayed().performClick()
            inbox.assertIsDisplayed().assertHasNoClickAction()
            compose.onNodeWithText("Build #1").assertIsDisplayed()
            compose.onNodeWithText("Clear all").assertIsEnabled()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Message SOS").assertIsDisplayed()
            openDrawerPage("Flows")
            menu.performClick()
            inbox.performClick()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText("New flow").assertIsDisplayed()
            compose.onNodeWithText("Delivery").assert(!hasContentDescription("Unread results")).performClick()
            val taskRow = compose.onNodeWithText("#1 Check")
            taskRow.performClick()
            val related = compose.onNodeWithText("Build #1")
            val failedJob = compose.onNode(hasText("Build") and withStatus("Error"))
            related.assertIsEnabled()
            taskRow.performClick()
            flowNode("Build").performClick()
            compose.onNodeWithText("All 1").performClick()
            failedJob.assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals("flow.read", wire.request.kind)
                val read = Record(job + obj("unread" to false))
                wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                    "flowRevision" to 2, "state" to Record(snapshot + obj("runs" to listOf(read)))))
            }
            failedJob.assertIsNotEnabled()
            flowNode("Input").performClick()
            taskRow.performClick()
            related.assertIsNotEnabled()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    private class InboxJobs(val otherUnread: Boolean) {
        private val wire = FixtureWire(obj("agent_flows" to true, "flow_human_validation" to true))
        val controller = wire.controller
        val requests = mutableListOf<Record>()
        var holdAttach = false
        private var revision = 0
        private var status = "waiting"
        private val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build")),
            listOf(FlowAgent(id = "v", name = "Review", humanValidation = true))))

        private fun reply(request: Record, type: String, vararg fields: Pair<String, Any?>) {
            wire.replies.trySend(obj("type" to type, "requestId" to request.str("requestId"), *fields))
        }

        private fun snapshot(request: Record) {
            val read = requests.filter { it.kind == "flow.read" }.map { it.str("runId") }
            val jobs = listOf(
                obj("id" to "build", "flowId" to "f", "taskId" to "1", "agentId" to "a", "agentName" to "Build",
                    "status" to "success", "sessionId" to "build-chat", "unread" to (otherUnread && "build" !in read)),
                obj("id" to "review", "flowId" to "f", "taskId" to "1", "agentId" to "v", "agentName" to "Review",
                    "status" to status, "sessionId" to "review-chat", "unread" to ("review" !in read),
                    "humanValidation" to true, "sourceName" to "Build", "awaitingDecision" to (status == "waiting")))
            val task = obj("id" to "1", "flowId" to "f", "request" to "Check", "status" to "running")
            reply(request, "flow.state", "flowRevision" to ++revision, "state" to obj("flows" to listOf(flow.payload()),
                "tasks" to listOf(task), "runs" to jobs, "queues" to emptyList<Record>()))
        }

        fun answer(approved: Boolean, error: String? = null) {
            val request = requests.last { it.kind == "flow.decide" }
            assertEquals(approved, request.flag("approved"))
            if (error != null) reply(request, "request.failed", "error" to error)
            else {
                status = if (approved) "success" else "failure"
                snapshot(request)
            }
        }

        fun finishAttach(error: String? = null) {
            val request = requests.last { it.kind == "session.attach" }
            if (error != null) return reply(request, "request.failed", "error" to error)
            val id = request.str("sessionId")
            reply(request, "session.attach_started", "sessionId" to id, "session" to obj("id" to id),
                "messageCount" to 0, "purpose" to "page")
            reply(request, "session.attached", "sessionId" to id, "messageCount" to 0)
        }

        init {
            wire.respond = { request ->
                requests.add(request)
                when (request.kind) {
                    "flow.list", "flow.read" -> snapshot(request)
                    "session.list" -> reply(request, "session.listed")
                    "session.new" -> reply(request, "session.reset")
                    "btw.list" -> reply(request, "btw.listed")
                    "session.attach" -> if (!holdAttach) finishAttach()
                    else -> Unit
                }
            }
        }
    }

    private fun withInboxJobs(otherUnread: Boolean = false, test: InboxJobs.() -> Unit) {
        val jobs = InboxJobs(otherUnread)
        try {
            compose.runOnIdle {
                jobs.controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent { MobileApp(jobs.controller) }
            }
            jobs.test()
        } finally {
            compose.runOnIdle { jobs.controller.close() }
        }
    }

    private fun openDrawerPage(name: String) {
        compose.onNodeWithContentDescription("Open conversations").performClick()
        compose.onNode(hasText(name) and hasClickAction()).performClick()
    }

    @Test
    fun inboxApprovalWaitsForSuccessThenReturnsToEmptyInboxAndOriginalDraft() = withInboxJobs {
        compose.runOnIdle { controller.editDraft("Unsent draft") }
        openDrawerPage("Flow Inbox")
        assertDecisionColor("Reject", negative)
        assertDecisionColor("Approve", positive)
        compose.onNodeWithText("Review #1").performClick()
        compose.onNodeWithContentDescription("Back to Inbox").assertIsDisplayed()
        val approve = compose.onNodeWithText("Approve")
        approve.performClick()
        approve.assertIsNotEnabled()
        compose.runOnIdle { answer(true, "Not saved") }
        compose.onNodeWithText("Not saved").assertIsDisplayed()
        approve.assertIsEnabled().performClick()
        compose.runOnIdle { answer(true) }
        compose.onNodeWithText("No notifications.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNode(hasSetTextAction() and hasText("Unsent draft")).assertIsDisplayed()
    }

    @Test
    fun inboxRejectionKeepsRemainingJobAndReturnsToOriginalConversation() = withInboxJobs(otherUnread = true) {
        compose.runOnIdle { controller.task { controller.attach("original") } }
        openDrawerPage("Flow Inbox")
        val review = compose.onNodeWithText("Review #1")
        review.performClick()
        compose.onNodeWithText("Reject").performClick()
        compose.runOnIdle { answer(false) }
        review.assertDoesNotExist()
        compose.onNodeWithText("Build #1").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Back to Inbox").performClick()
        compose.onNodeWithText("No notifications.").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Message SOS").assertIsDisplayed()
        compose.runOnIdle { assertEquals("original", controller.state.value.sessionId) }
    }

    @Test
    fun missingOriginalSessionDoesNotTrapBackInInbox() = withInboxJobs {
        compose.runOnIdle { controller.task { controller.attach("original") } }
        openDrawerPage("Flow Inbox")
        compose.onNodeWithText("Review #1").performClick()
        compose.onNodeWithContentDescription("Back to Inbox").performClick()
        compose.runOnIdle { holdAttach = true }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { finishAttach("Session not found") }
        compose.onNodeWithText("Message SOS").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("", controller.state.value.sessionId)
            assertEquals(1, requests.count { it.kind == "session.new" })
        }
    }

    @Test
    fun leavingInboxDuringAttachmentDoesNotShowOrReadTheJob() = withInboxJobs {
        openDrawerPage("Flow Inbox")
        compose.runOnIdle { holdAttach = true }
        compose.onNodeWithText("Review #1").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { finishAttach() }
        compose.onNodeWithText("Message SOS").assertIsDisplayed()
        compose.runOnIdle { assertFalse(requests.any { it.kind == "flow.read" }) }
    }

    @Test
    fun inboxBackWithoutDecidingRestoresFlowsAndReopeningThereUsesJobs() = withInboxJobs {
        openDrawerPage("Flows")
        openDrawerPage("Flow Inbox")
        val job = compose.onNodeWithText("Review #1")
        compose.runOnIdle { holdAttach = true }
        job.performClick()
        compose.runOnIdle { finishAttach("Unavailable") }
        compose.onNodeWithText("Unavailable").assertIsDisplayed()
        compose.runOnIdle { holdAttach = false }
        job.performClick()
        compose.onNodeWithText("Approve").assertIsEnabled()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        job.assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Delivery").performClick()
        compose.onNodeWithText("#1 Check").assert(withStatus("Awaiting decision") and !hasContentDescription("Awaiting decision")).performClick()
        compose.onNodeWithText("Review #1").performClick()
        compose.onNodeWithContentDescription("Back to flow").assertIsDisplayed()
        compose.runOnIdle { assertFalse(requests.any { it.kind == "flow.decide" }) }
        compose.onNodeWithText("Approve").performClick()
        compose.runOnIdle { answer(true) }
        compose.onNodeWithText("Back to jobs").assertIsDisplayed()
    }

    @Test
    fun alreadyAttachedInboxJobDoesNotHijackNavigationWhenDecisionArrivesLate() = withInboxJobs {
        openDrawerPage("Flows")
        compose.runOnIdle { controller.task { controller.attach("review-chat") } }
        openDrawerPage("Flow Inbox")
        compose.onNodeWithText("Review #1").performClick()
        compose.onNodeWithText("Reject").performClick()
        compose.onNodeWithContentDescription("Back to Inbox").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle {
            assertEquals(1, requests.count { it.kind == "session.attach" })
            answer(false)
        }
        compose.onNodeWithText("New flow").assertIsDisplayed()
    }

    @Test
    fun clearAllCoversAllFlowsAndLeavesPendingDecisionsInTheDrawer() {
        val wire = FixtureWire(obj("agent_flows" to true, "flow_human_validation" to true))
        val controller = wire.controller
        fun reply(revision: Int) = compose.runOnIdle {
            val first = obj("id" to "a", "flowId" to "f", "status" to "success", "unread" to (revision == 1))
            val second = obj("id" to "b", "flowId" to "g", "status" to "failure", "unread" to (revision < 3))
            val pending = obj("id" to "v", "flowId" to "g", "agentName" to "Validation", "taskId" to "3",
                "status" to "waiting", "humanValidation" to true, "awaitingDecision" to true, "unread" to false)
            val snapshot = obj("flows" to listOf(Flow("f", "Build").payload(), Flow("g", "Review").payload()),
                "runs" to listOf(first, second, pending), "tasks" to emptyList<Record>(), "queues" to emptyList<Record>())
            wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                "flowRevision" to revision, "state" to snapshot))
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent { MobileApp(controller) }
            }
            reply(1)
            val menu = compose.onNodeWithContentDescription("Open conversations")
            menu.performClick()
            compose.onNodeWithText("Flow Inbox").performClick()
            val clearAll = compose.onNodeWithText("Clear all")
            clearAll.assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals("a", wire.request.str("runId")) }
            reply(2)
            clearAll.assertIsNotEnabled()
            compose.runOnIdle { assertEquals("b", wire.request.str("runId")) }
            reply(3)
            clearAll.assertIsNotEnabled()
            compose.onNodeWithText("Clear").assertDoesNotExist()
            compose.onNodeWithText("Validation #3").assertIsNotEnabled()
            compose.onNodeWithText("Approve").assertIsNotEnabled()
            compose.onNodeWithContentDescription("Back").performClick()
            menu.performClick()
            compose.onNodeWithText("Flow Inbox").assertIsDisplayed()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun inboxKeepsSwipesClearAndSessionNavigationSeparate() {
        val build = FlowAgent(id = "a", name = "Build", notifyFailure = true)
        val review = FlowAgent(id = "b", name = "Review", notifySuccess = true)
        val flow = Flow("f", "Delivery", listOf(listOf(build, review)))
        val wire = FixtureWire(obj("agent_flows" to true))
        val controller = wire.controller
        var opened = ""
        fun reply(revision: Int) = compose.runOnIdle {
            val runs = listOf(
                obj("id" to "r1", "flowId" to "f", "taskId" to "1", "agentId" to "a", "agentName" to "Build",
                    "status" to "error", "output" to "Runner unavailable", "unread" to (revision == 1)),
                obj("id" to "r2", "flowId" to "f", "taskId" to "1", "agentId" to "b", "agentName" to "Review",
                    "status" to "running", "sessionId" to "s2", "unread" to (revision < 3)),
                obj("id" to "r3", "flowId" to "other", "taskId" to "2", "agentId" to "a", "agentName" to "Build",
                    "status" to "failure", "unread" to (revision < 4)))
            val task = obj("id" to "1", "flowId" to "f", "request" to "Check")
            val snapshot = obj("flows" to listOf(flow.payload(), flow.copy(id = "other", name = "Other").payload()),
                "tasks" to listOf(task), "runs" to runs, "queues" to emptyList<Record>())
            wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                "flowRevision" to revision, "state" to snapshot))
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { FlowInbox(controller.state.collectAsState().value, controller) { opened = it } }
                }
            }
            reply(1)
            val clear = compose.onAllNodesWithText("Clear")
            val alert = compose.onNodeWithText("Build #1")
            val reviewJob = compose.onNodeWithText("Review #1")
            val other = compose.onNodeWithText("Build #2")
            val delivery = compose.onNodeWithText("Delivery")
            val otherTitle = compose.onNodeWithText("Other")
            clear.assertCountEquals(3)
            assertTrue(delivery.getUnclippedBoundsInRoot().bottom <= alert.getUnclippedBoundsInRoot().top)
            assertTrue(alert.getUnclippedBoundsInRoot().bottom <= otherTitle.getUnclippedBoundsInRoot().top)
            assertTrue(otherTitle.getUnclippedBoundsInRoot().bottom <= other.getUnclippedBoundsInRoot().top)
            compose.onAllNodesWithContentDescription("Unread results", useUnmergedTree = true).assertCountEquals(0)
            compose.onNodeWithText("Runner unavailable").assertIsDisplayed()
            alert.assert(hasText("No session", substring = true))
            alert.assert(withStatus("Error")).assertIsNotEnabled()
            reviewJob.assert(withStatus("Running")).performClick()
            compose.runOnIdle { assertEquals("s2", opened); opened = "" }
            reviewJob.performTouchInput {
                down(centerRight)
                moveTo(centerLeft)
                cancel()
            }
            reviewJob.performTouchInput { swipeUp() }
            compose.runOnIdle {
                assertEquals("flow.list", wire.request.kind)
                assertEquals("", opened)
            }
            assertTrue(clear[1].getUnclippedBoundsInRoot().left >= alert.getUnclippedBoundsInRoot().right)
            clear[1].performClick()
            compose.runOnIdle {
                assertEquals("flow.read", wire.request.kind)
                assertEquals("r1", wire.request.str("runId"))
            }
            clear[0].assertIsNotEnabled()
            reply(2)
            alert.assertDoesNotExist()
            reviewJob.performTouchInput { swipeLeft() }
            compose.runOnIdle {
                assertEquals("flow.read", wire.request.kind)
                assertEquals("r2", wire.request.str("runId"))
                assertEquals("", opened)
            }
            reply(3)
            delivery.assertDoesNotExist()
            other.assert(withStatus("Failure"))
            clear.assertCountEquals(1)
            clear[0].performClick()
            compose.runOnIdle { assertEquals("r3", wire.request.str("runId")) }
            reply(4)
            compose.onNodeWithText("No notifications.").assertIsDisplayed()
            clear.assertCountEquals(0)
            otherTitle.assertDoesNotExist()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun inboxHidesRunningValidationsAndKeepsWaitingDecisionsUntilConfirmed() {
        val wire = FixtureWire(obj("agent_flows" to true, "flow_human_validation" to true))
        val controller = wire.controller
        var opened = ""
        fun reply(revision: Int, status: String) = compose.runOnIdle {
            val run = obj("id" to "v", "flowId" to "f", "agentName" to "Human validation", "taskId" to "4",
                "humanValidation" to true, "sourceName" to "Review", "awaitingDecision" to (status != "failure"),
                "status" to status, "sessionId" to "validator", "unread" to false)
            val task = obj("id" to "4", "flowId" to "f", "request" to "Restore chat drafts")
            val snapshot = obj("flows" to listOf(Flow("f", "Delivery").payload()), "tasks" to listOf(task),
                "runs" to listOf(run), "queues" to emptyList<Record>())
            wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                "flowRevision" to revision, "state" to snapshot))
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { Box(Modifier.requiredWidth(320.dp)) {
                        FlowInbox(controller.state.collectAsState().value, controller) { opened = it }
                    } }
                }
            }
            reply(1, "running")
            val reject = compose.onNodeWithText("Reject")
            val approve = compose.onNodeWithText("Approve")
            val body = compose.onNodeWithText("Human validation #4")
            body.assertDoesNotExist()
            reject.assertDoesNotExist()
            approve.assertDoesNotExist()
            compose.onNodeWithText("No notifications.").assertIsDisplayed()
            compose.runOnIdle { controller.listFlows() }
            reply(2, "waiting")
            body.assert(hasContentDescription("Awaiting decision")).assert(hasText("Awaiting decision"))
            compose.onNodeWithText("Clear").assertDoesNotExist()
            compose.onNodeWithText("Review · Restore chat drafts").assertIsDisplayed()
            body.performClick()
            compose.runOnIdle { assertEquals("validator", opened); opened = "" }
            body.performTouchInput { swipeLeft() }
            compose.runOnIdle { assertEquals("flow.list", wire.request.kind) }
            for (action in listOf(reject, approve)) {
                val bounds = action.assertIsEnabled().getUnclippedBoundsInRoot()
                assertTrue(bounds.bottom - bounds.top >= 47.dp)
            }
            approve.performClick()
            approve.assertIsNotEnabled()
            reject.assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals("flow.decide", wire.request.kind)
                assertTrue(wire.request.flag("approved"))
                assertTrue(wire.request.flag("inbox"))
                assertEquals("validator", wire.request.str("sessionId"))
                assertEquals("v", wire.request.str("runId"))
                wire.replies.trySend(obj("type" to "request.failed", "requestId" to wire.request.str("requestId"), "error" to "Busy"))
            }
            compose.runOnIdle { assertEquals("flow.list", wire.request.kind) }
            reply(3, "waiting")
            compose.onNodeWithText("Busy").assertIsDisplayed()
            reject.assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals("flow.decide", wire.request.kind)
                assertFalse(wire.request.flag("approved"))
                assertEquals("", opened)
            }
            reply(4, "failure")
            body.assertDoesNotExist()
            compose.onNodeWithText("No notifications.").assertIsDisplayed()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun flowHistoryKeepsTheAgentSelectedUntilRemoved() {
        val build = FlowAgent(id = "a", name = "Build")
        val review = FlowAgent(id = "b", name = "Review", rules = listOf(FlowRule("a")))
        val flow = Flow("f", "Delivery", listOf(listOf(build), listOf(review)))
        val source = FlowRun("r1", "f", "1", "a", "Build", "s1", status = "success", unread = true)
        val child = FlowRun("r2", "f", "1", "b", "Review", "s2", status = "running", parents = listOf("r1"))
        val state = mutableStateOf(MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow),
            listOf(FlowTask("1", "f", "Check the release", "running")), listOf(source, child))))
        var opened = ""
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { Box(Modifier.requiredWidth(320.dp)) { FlowsScreen(state.value, controller, "f", {}) { opened = it } } } }
        }
        flowNode("Input").assertIsSelected()
        flowNode("Build").performScrollTo().performClick().assertIsSelected()
        val list = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        list.performScrollToIndex(1)
        compose.onNodeWithText("Jobs 1").assertIsDisplayed()
        checkActivity("Jobs 1", 0)
        compose.onNodeWithText("Success 1").performClick()
        compose.onNodeWithText("Triggered").assertDoesNotExist()
        compose.onNodeWithText("Review #1").assertDoesNotExist()
        compose.onNodeWithText("#1 Check the release").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("s1", opened) }
        list.performScrollToIndex(0)
        flowNode("Build").performClick().performClick().assertIsSelected()
        checkActivity("Jobs 1", 0)
        flowNode("Review").performScrollTo().performClick().assertIsSelected()
        checkActivity("Jobs 1", 1)
        compose.onNodeWithText("Build #1 · success").assertDoesNotExist()
        compose.onNodeWithText("Flow Inbox").assertDoesNotExist()
        compose.onNodeWithText("Triggered by").assertDoesNotExist()
        compose.onNodeWithText("Triggered").assertDoesNotExist()
        compose.runOnIdle {
            val edited = flow.copy(stages = listOf(listOf(build)))
            state.value = state.value.copy(flowState = state.value.flowState.copy(flows = listOf(edited)))
        }
        flowNode("Input").assertIsSelected()
        compose.onNodeWithText("Add task").assertIsEnabled()
        list.performScrollToIndex(1)
        compose.onNodeWithText("Tasks 1").assertIsDisplayed()
        compose.onNodeWithText("#1 Check the release").assert(hasText("2 jobs")).performClick()
        compose.onNodeWithText("Review #1").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("s2", opened) }
    }

    @Test
    fun timerInJobsUsesTheVerdictColumnAndDoesNotTriggerOrConsumeResultsOnItsOwn() {
        val clock = TestTimeSource()
        val timer = TriggerTimer("delay", 300, clock.markNow() + 300.seconds)
        val rule = TriggerCondition("a", "success", name = "Build", received = 1, satisfied = true)
        val tree = mutableStateOf(TriggerGroup("and", listOf(rule, timer)))
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { Box(Modifier.requiredWidth(320.dp)) { FlowTriggerTree(tree.value) } }
            }
        }
        val verdict = compose.onNodeWithText("Success").getUnclippedBoundsInRoot()
        assertLabelColor("Success", positive)
        assertEquals(verdict.left, compose.onNodeWithText("05:00").getUnclippedBoundsInRoot().left)
        compose.onNodeWithText("5 min").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove timer: 5 min").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove condition: Build").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add condition").assertDoesNotExist()
        compose.runOnIdle { clock += 300.seconds }
        compose.mainClock.advanceTimeBy(1100)
        compose.onNodeWithText("00:00").assertIsDisplayed()
        compose.onNodeWithText("1/1 · Satisfied").assertIsDisplayed()
        compose.runOnIdle { tree.value = tree.value.replace(1, timer.copy(satisfied = true)) }
        compose.onNodeWithText("00:00").assert(hasAnyAncestor(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Satisfied")))
    }

    @Test
    fun pendingJobsShowUncappedProgressAndRequireFreshConfirmation() {
        val source = FlowAgent(id = "a", name = "Build")
        val receiver = FlowAgent(id = "b", name = "Ship", rules = listOf(FlowRule("a")))
        val flow = Flow("f", "Delivery", listOf(listOf(source, receiver)))
        val run = FlowRun("r1", "f", "1", "a", "Build", "s1", status = "success", output = "Built.", runNumber = 4)
        val trigger = TriggerGroup("and", listOf(TriggerCondition("a", "success", name = "Build", received = 2, satisfied = true),
            TriggerCondition("c", "failure", name = "Review")))
        val batch = FlowBatch("f", "b", "Ship", 2, "codex", "", listOf("r1", "r2"), trigger, "Need Review.", true)
        val live = FlowState(listOf(flow), runs = listOf(run, run.copy(id = "r2", taskId = "2", runNumber = 5)), batches = listOf(batch))
        val state = mutableStateOf(MobileState(Endpoints(), connected = true, agentFlows = true, flowTriggers = true, flowState = live))
        val activity = compose.activity
        var opened = ""
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { Box(Modifier.requiredWidth(320.dp)) { FlowsScreen(state.value, controller, "f", {}) { opened = it } } } }
        }
        compose.onNodeWithText("2 pending").performScrollTo().performClick().assertIsSelected()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(2)
        compose.onNodeWithText("Across tasks · Version 2 · codex").assertIsDisplayed()
        compose.onNodeWithText("2/1 · Satisfied").assertIsDisplayed()
        compose.onNodeWithText("Need Review.").assertIsDisplayed()
        compose.onNodeWithText("Build #4").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("s1", opened) }
        compose.onAllNodesWithText("Output")[0].performClick()
        compose.onNodeWithText("Built.").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        val action = compose.onNodeWithText("Trigger now with 2 results")
        action.performScrollTo().performClick()
        compose.onNodeWithText("Trigger Ship now?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Trigger Ship now?").assertDoesNotExist()
        action.performClick()
        compose.runOnIdle { state.value = state.value.copy(flowState = live.copy(batches = emptyList())) }
        compose.onNodeWithText("Trigger now").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        action.assertDoesNotExist()
    }

    @Test
    fun agentJobSelectionCancelsOnNodeChangeAndDeletesOnlyConfirmedRows() {
        val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build"))))
        val wire = FixtureWire(obj("agent_flows" to true))
        val controller = wire.controller
        var opened = ""
        fun reply(revision: Int, vararg jobs: Int) = compose.runOnIdle {
            val runs = jobs.map { number ->
                obj("id" to "r$number", "flowId" to flow.id, "taskId" to "1", "agentId" to "a", "agentName" to "Build",
                    "sessionId" to "s$number", "runNumber" to number, "canDelete" to (number != 3),
                    "status" to if (number == 3) "running" else "success")
            }
            val task = obj("id" to "1", "flowId" to flow.id, "request" to "Check")
            val snapshot = obj("flows" to listOf(flow.payload()), "tasks" to listOf(task), "runs" to runs, "queues" to emptyList<Record>())
            wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                "flowRevision" to revision, "state" to snapshot))
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { FlowsScreen(controller.state.collectAsState().value, controller, flow.id, {}) { opened = it } }
                }
            }
            reply(1, 1, 2, 3)
            val select = compose.onNodeWithText("Select")
            val trash = compose.onNodeWithContentDescription("Delete selected jobs")
            val first = compose.onNodeWithText("#1 Check")
            select.assertDoesNotExist()
            flowNode("Build").performClick()
            select.assertIsNotEnabled()
            compose.onNodeWithText("All 3").performClick()
            select.performClick()
            trash.assertIsNotEnabled()
            compose.onNodeWithText("#3 Check").assertIsNotEnabled()
            compose.onNodeWithContentDescription("More actions: Build #1").assertDoesNotExist()
            first.performScrollTo().assertIsNotSelected().performClick().assertIsSelected()
            compose.onNodeWithText("Cancel").performClick()
            select.performClick()
            trash.assertIsNotEnabled()
            first.performClick()
            compose.onNodeWithText("Success 2").performClick()
            trash.assertDoesNotExist()
            select.performClick()
            first.assertIsNotSelected().performClick()
            flowNode("Input").performClick()
            trash.assertDoesNotExist()
            flowNode("Build").performClick()
            compose.onNodeWithText("Success 2").performClick()
            select.performClick()
            first.assertIsNotSelected().performClick()
            compose.onNodeWithText("#2 Check").performClick()
            compose.onNodeWithText("2 selected").assertIsDisplayed()
            trash.performClick()
            compose.onNodeWithText("Delete 2 jobs?").assertIsDisplayed()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("Cancel")).performClick()
            compose.runOnIdle {
                assertEquals("", opened)
                assertEquals("flow.list", wire.request.kind)
            }
            trash.performClick()
            compose.onNodeWithContentDescription("Delete 2 jobs").performClick()
            compose.runOnIdle { assertEquals("r1", wire.request.str("runId")) }
            reply(2, 2, 3)
            compose.runOnIdle { assertEquals("r2", wire.request.str("runId")) }
            reply(3, 3)
            trash.assertDoesNotExist()
            select.assertIsNotEnabled()
            compose.onNodeWithText("Jobs 1").assertIsDisplayed()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun retentionSeparatesAutomaticEditsFromConfirmedOneTimeDeletion() {
        val wire = FixtureWire(obj("agent_flows" to true, "flow_retention" to true))
        val controller = wire.controller
        val off = obj("amount" to 30, "unit" to "days", "automatic" to false)
        val on = obj("amount" to 3, "unit" to "months", "automatic" to true)
        fun reply(revision: Int, policy: Record, deleted: Int? = null) = compose.runOnIdle {
            val snapshot = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(), "runs" to emptyList<Record>(),
                "queues" to emptyList<Record>(), "retention" to policy)
            wire.replies.trySend(obj("type" to "flow.state", "requestId" to wire.request.str("requestId"),
                "flowRevision" to revision, "state" to snapshot, "deleted" to deleted))
        }
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { FlowsScreen(controller.state.collectAsState().value, controller, "", {}) {} }
                }
            }
            reply(1, off)
            val open = compose.onNodeWithText("Retention")
            val save = compose.onNodeWithText("Save")
            val toggle = compose.onNodeWithText("Delete automatically older than")
            val manual = compose.onNodeWithContentDescription("Manual amount")
            val delete = compose.onNodeWithContentDescription("Delete job conversations")
            open.performClick()
            toggle.assertIsOff().performClick()
            delete.assertIsEnabled()
            compose.onNodeWithText("Cancel").performClick()
            open.performClick()
            toggle.assertIsOff()
            save.assertIsNotEnabled()
            manual.performTextReplacement("0")
            delete.assertIsNotEnabled()
            manual.performTextReplacement("7")
            delete.performClick()
            compose.onNodeWithText("more than 7 days", substring = true).assertExists()
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle { assertEquals("flow.list", wire.request.kind) }
            toggle.performClick()
            compose.onNodeWithContentDescription("Automatic amount").performTextReplacement("3")
            compose.onNodeWithContentDescription("Automatic unit").performClick()
            compose.onNodeWithText("Months").performClick()
            save.performClick()
            compose.onNodeWithText("Saved: Off").assertExists()
            compose.runOnIdle { assertEquals("flow.retention", wire.request.kind) }
            reply(2, on)
            compose.onNodeWithText("Saved: On · 3 months").assertExists()
            save.assertIsNotEnabled()
            delete.performClick()
            compose.onNodeWithContentDescription("Confirm deletion of job conversations").performClick()
            compose.runOnIdle {
                assertEquals("flow.purge", wire.request.kind)
                assertEquals(7, wire.request.int("amount"))
                assertEquals("days", wire.request.str("unit"))
            }
            reply(3, on, 0)
            compose.onNodeWithText("No conversations to delete.").assertExists()
            compose.onNodeWithText("Close").performClick()
            open.performClick()
            delete.performClick()
            compose.onNodeWithText("more than 3 months", substring = true).assertExists()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun deletingAFlowConfirmsFromTheListAndTracksRemoteChanges() {
        val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build"))), canDelete = true)
        val ready = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow)))
        val state = mutableStateOf(ready)
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { FlowsScreen(state.value, controller, "", {}) {} } }
        }
        compose.onNodeWithText("Retention").assertDoesNotExist()
        val trash = compose.onNodeWithContentDescription("Delete flow Delivery")
        val confirm = compose.onNodeWithContentDescription("Confirm deletion of flow Delivery")
        val cancel = compose.onNodeWithText("Cancel")
        trash.performClick()
        compose.onNodeWithText("Delete flow?").assertIsDisplayed()
        compose.onNodeWithText("This permanently deletes “Delivery” and all its jobs, tasks and pending triggers. Conversations are kept.").assertIsDisplayed()
        cancel.performClick()
        confirm.assertDoesNotExist()
        trash.performClick()
        compose.runOnIdle { state.value = ready.copy(flowOperation = "flow.remove") }
        confirm.assertIsNotEnabled()
        cancel.assertIsNotEnabled()
        compose.runOnIdle { state.value = ready.copy(flowError = "Flow is in use") }
        compose.onNodeWithText("Flow is in use").assertIsDisplayed()
        confirm.assertIsEnabled()
        compose.runOnIdle {
            state.value = ready.copy(flowState = FlowState(listOf(flow.copy(canDelete = false)),
                runs = listOf(FlowRun(flowId = flow.id, status = "waiting", humanValidation = true))))
        }
        confirm.assertDoesNotExist()
        trash.assertIsNotEnabled()
        compose.onNodeWithText("Deletion locked", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Delivery").assert(!hasContentDescription("Awaiting decision"))
        compose.onNodeWithText("Delivery").performClick()
        compose.onNodeWithText("Edit flow").performClick()
        compose.onNodeWithText("Save flow").assertExists()
        compose.runOnIdle { state.value = ready.copy(flowState = FlowState()) }
        compose.onNodeWithText("Save flow").assertDoesNotExist()
        compose.onNodeWithText("No flows yet.").assertIsDisplayed()
        compose.onNodeWithText("New flow").assertIsEnabled()
    }

    @Test
    fun deletingAJobRequiresConfirmationAndDismissesStaleSelections() {
        val flow = Flow("f", "Delivery", listOf(listOf(FlowAgent(id = "a", name = "Build"))))
        val run = FlowRun(id = "r", flowId = "f", taskId = "1", agentId = "a", agentName = "Build", sessionId = "s1",
            status = "success", canDelete = true)
        val ready = MobileState(Endpoints(), connected = true, agentFlows = true, flowState = FlowState(listOf(flow), runs = listOf(run)))
        val state = mutableStateOf(ready.copy(flowOperation = "flow.list"))
        var opened = ""
        val activity = compose.activity
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { FlowsScreen(state.value, controller, flow.id, {}) { opened = it } } }
        }
        flowNode("Build").performClick().assertIsSelected()
        val select = compose.onNodeWithText("Select")
        val job = compose.onNode(withStatus("Success"))
        val trash = compose.onNodeWithContentDescription("Delete selected jobs")
        select.performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state.value = ready }
        compose.onNodeWithText("Success 1").performClick()
        job.performScrollTo().assertIsEnabled()
        compose.onNodeWithContentDescription("More actions: Build #1").assertDoesNotExist()
        trash.assertDoesNotExist()
        select.performClick()
        job.assertIsNotSelected().performClick().assertIsSelected()
        trash.performClick()
        compose.onNodeWithText("Delete job?").assertIsDisplayed()
        compose.onNodeWithContentDescription("Delete job").assertIsEnabled()
        compose.onNode(hasAnyAncestor(isDialog()) and hasText("Cancel")).performClick()
        compose.onNodeWithText("Delete job?").assertDoesNotExist()
        compose.runOnIdle { assertEquals("", opened) }
        job.assertIsSelected()
        trash.performClick()
        compose.runOnIdle { state.value = ready.copy(flowOperation = "flow.delete") }
        compose.onNodeWithContentDescription("Delete job").assertIsNotEnabled()
        compose.runOnIdle { state.value = ready.copy(flowError = "Job is in use") }
        compose.onNodeWithText("Job is in use").assertIsDisplayed()
        compose.runOnIdle { state.value = ready.copy(flowState = ready.flowState.copy(runs = listOf(run.copy(canDelete = false)))) }
        compose.onNodeWithText("Delete job?").assertDoesNotExist()
        job.assertIsNotSelected().assertIsNotEnabled()
        trash.assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        select.assertIsNotEnabled()
        job.performClick()
        compose.runOnIdle {
            assertEquals("s1", opened)
            state.value = ready.copy(flowState = FlowState(listOf(flow), listOf(FlowTask("1", "f", "Check the release", "no runs"))))
        }
        compose.onNodeWithText("Jobs 0").assertIsDisplayed()
        compose.onNodeWithText("No jobs yet.").assertIsDisplayed()
        flowNode("Input").performClick()
        compose.onNodeWithText("Tasks 1").assertIsDisplayed()
        compose.onNodeWithText("No jobs").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun jobFooterUsesOnlyTheAttachedModelAndReasoningAndHasNoAction() {
        val run = FlowRun(id = "tests", agentName = "Tests", sessionId = "s2", status = "running")
        val node = FlowAgent(id = "a", selection = ModelSelection("other", "edited-model", reasoning = "low"))
        val flow = Flow(stages = listOf(listOf(node)))
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s2"), agentFlows = true,
            flowState = FlowState(flows = listOf(flow), runs = listOf(run)), work = Work.RUNNING,
            info = obj("model" to "job-model", "reasoning" to "none"))
        for (job in listOf(state, state.copy(work = Work.IDLE, flowState = state.flowState.copy(runs = listOf(run.copy(status = "success")))))) {
            showDiscussion(job)
            val model = compose.onNodeWithText("job-model").assertIsDisplayed().assertHasNoClickAction().getUnclippedBoundsInRoot()
            val effort = compose.onNodeWithText("No reasoning").assertIsDisplayed().assertHasNoClickAction().getUnclippedBoundsInRoot()
            val bounds = compose.onRoot().getUnclippedBoundsInRoot()
            assertTrue(model.top > bounds.bottom / 2 && model.left > bounds.right / 2 && effort.top >= model.bottom)
            compose.onNodeWithText("edited-model").assertDoesNotExist()
        }
        showDiscussion(state.copy(info = emptyRecord))
        compose.onNodeWithText("job-model").assertDoesNotExist()
        compose.onNodeWithText("edited-model").assertDoesNotExist()
        compose.onNodeWithText("No model").assertDoesNotExist()
        compose.onNodeWithText("Default").assertDoesNotExist()
    }

    @Test
    fun liveRunShowsPendingAboveTheDraftAndKeepsCancellationSeparateFromSend() {
        val run = FlowRun(id = "tests", agentName = "Tests", sessionId = "s2", status = "running")
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s2"), agentFlows = true,
            flowState = FlowState(runs = listOf(run)), work = Work.RUNNING,
            info = obj("message_queue" to true, "flow_message_queue" to true),
            queued = Draft("Check mobile too.", commands = false), queueId = "q")
        showDiscussion(state)
        compose.onNode(withStatus("Running")).assertIsDisplayed()
        compose.onNodeWithText("Running", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("Pending").assertIsDisplayed()
        val pending = compose.onNodeWithText("Pending").getUnclippedBoundsInRoot()
        assertTrue(pending.bottom <= compose.onNode(hasSetTextAction()).getUnclippedBoundsInRoot().top)
        compose.onNodeWithContentDescription("Move pending message back to draft").assertIsEnabled()
        compose.onNodeWithContentDescription("Resume job").assertDoesNotExist()
        compose.onNodeWithContentDescription("Queue message").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("/new is literal")
        compose.onNodeWithContentDescription("Queue message").assertIsEnabled()
        compose.onNodeWithContentDescription("Cancel execution").assertIsEnabled()

        showDiscussion(state.copy(work = Work.IDLE, queued = null, queueId = "",
            flowState = FlowState(runs = listOf(run.copy(status = "success")))))
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Queue message").assertDoesNotExist()
        compose.onNodeWithContentDescription("Resume job").assertDoesNotExist()
        compose.onNodeWithText("Unsent draft").assertIsDisplayed()
        compose.onNodeWithText("/new is literal").assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy unsent draft").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Copied").assertIsDisplayed()
    }

    @Test
    fun validationViewerKeepsOutputsSeparateAndLeavesTheDraftAndDecisionAlone() {
        val info = obj("agent_flows" to true, "flow_human_validation" to true, "workspace" to "/fixture")
        val wire = FixtureWire(info)
        val controller = wire.controller
        val outputs = listOf(obj("agentName" to "Plan", "status" to "success", "output" to "[Prior](prior.png)"),
            obj("agentName" to "Review", "status" to "success", "output" to "[Foreign](foreign.png)", "sourceWorkspace" to "/other"),
            obj("agentName" to "Build", "status" to "success", "output" to "![Result](result.png) [Notes](notes.md) [Demo](demo.mp4)"))
        val job = obj("id" to "gate", "sessionId" to "gate", "humanValidation" to true, "status" to "waiting",
            "agentName" to "Review gate", "runNumber" to 1, "awaitingDecision" to true,
            "validationContext" to obj("task" to "Check", "outputs" to outputs))
        val snapshot = obj("flows" to emptyList<Record>(), "tasks" to emptyList<Record>(), "runs" to listOf(job), "queues" to emptyList<Record>())
        val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="
        val reads = mutableListOf<String>()
        wire.respond = { request ->
            fun reply(kind: String, vararg fields: Pair<String, Any?>) {
                wire.replies.trySend(obj("type" to kind, "requestId" to request.str("requestId"), *fields))
            }
            val id = request.str("sessionId")
            when (request.kind) {
                "flow.list" -> reply("flow.state", "state" to snapshot, "flowRevision" to 1)
                "session.attach" -> {
                    reply("session.attach_started", "sessionId" to id, "session" to obj("id" to id), "purpose" to "page", "messageCount" to 0)
                    reply("session.attached", "sessionId" to id, "info" to info, "messageCount" to 0)
                }
                "btw.list" -> reply("btw.listed")
                "workspace.file" -> {
                    assertEquals("gate", id)
                    val path = request.str("path")
                    reads += path
                    if (path == "demo.mp4") reply("request.failed", "error" to "Not found")
                    else reply("workspace.file_chunk", "device" to 1, "inode" to 2, "mtime" to 3,
                        "size" to (if (path == "notes.md") 4 else 68), "data" to (if (path == "notes.md") "RG9uZQ==" else pixel))
                }
            }
        }
        try {
            compose.runOnIdle { controller.connect("Fixture", "wss://daemon.test", "0".repeat(64)) }
            compose.waitUntil(5_000) { controller.state.value.flowState.runs.isNotEmpty() }
            compose.runOnIdle { controller.task { controller.attach("gate") } }
            compose.waitUntil(5_000) { controller.state.value.waitingValidation != null }
            compose.runOnIdle {
                controller.editDraft("Keep me", commands = false)
                compose.activity.setContent { CompositionLocalProvider(LocalReducedMotion provides true) { MobileApp(controller) } }
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Image preview").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { assertFalse(reads.any { it in listOf("notes.md", "prior.png", "foreign.png") }) }
            compose.onNodeWithText("Result").performClick()
            compose.onNodeWithText("1 / 3").assertIsDisplayed()
            compose.onNodeWithContentDescription("Next file").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Done").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Next file").performClick()
            compose.onNodeWithText("demo.mp4").assertIsDisplayed()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Not found").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Close file viewer").performClick()
            compose.onNodeWithText("Approve").assertIsEnabled()
            compose.onNodeWithText("Reject").assertIsEnabled()
            compose.onNode(hasSetTextAction() and hasText("Keep me")).assertIsDisplayed()
            compose.onNodeWithText("Previous context").performClick()
            compose.onNodeWithText("Foreign").assertHasNoClickAction()
            compose.onNodeWithText("Prior").performClick()
            compose.onNodeWithText("prior.png").assertIsDisplayed()
            compose.onNodeWithContentDescription("Next file").assertDoesNotExist()
            compose.runOnIdle {
                assertFalse("foreign.png" in reads)
                controller.task { controller.attach("other") }
            }
            compose.waitUntil(5_000) { controller.state.value.sessionId == "other" }
            compose.onNodeWithContentDescription("Close file viewer").assertDoesNotExist()
            compose.onNodeWithText("Keep me").assertDoesNotExist()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun agentFoldsPreviousOutputsAboveNewWorkWithoutHidingTheTaskOrVerdict() {
        val task = FlowTask(id = "1", request = "Restore drafts.")
        val source = FlowRun(id = "source", agentName = "Implement", status = "success", output = "**Restored.**")
        val gate = FlowRun(id = "gate", agentName = "Release gate", sessionId = "s1", runNumber = 1,
            humanValidation = true, status = "success", output = "Verified.")
        val job = FlowRun(id = "ship", taskId = task.id, agentName = "Ship", sessionId = "s2", anchor = "work",
            status = "failure", output = "Blocked.", parents = listOf(gate.id), previousContext = listOf(source.id, gate.id))
        val work = obj("id" to "work", "role" to "user", "content" to listOf(obj("type" to "text", "text" to task.request)))
        val reply = obj("id" to "reply", "role" to "assistant", "metadata" to obj("flow_success" to false),
            "content" to listOf(obj("type" to "text", "text" to job.output)))
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s2"), agentFlows = true,
            flowState = FlowState(tasks = listOf(task), runs = listOf(gate, source, job)), records = listOf(work, reply))
        showDiscussion(state)
        val fold = compose.onNodeWithText("Previous context").assertIsDisplayed()
        val heading = compose.onNodeWithText("SOS · New work").assertIsDisplayed()
        assertTrue(fold.getUnclippedBoundsInRoot().bottom <= heading.getUnclippedBoundsInRoot().top)
        compose.onNodeWithText(task.request).assertIsDisplayed()
        compose.onNodeWithText("Failure").assertIsDisplayed()
        assertLabelColor("Failure", negative)
        compose.onNodeWithText(job.output).assertIsDisplayed()
        compose.onNodeWithText("Restored.").assertDoesNotExist()
        compose.onNodeWithText(gate.output).assertDoesNotExist()
        fold.performClick()
        compose.onNodeWithText("Implement").assertIsDisplayed()
        compose.onNodeWithText("Success").assertIsDisplayed()
        compose.onNodeWithText("Release gate").assertIsDisplayed()
        compose.onNodeWithText("Approved").assertIsDisplayed()
        assertLabelColor("Success", positive)
        assertLabelColor("Approved", positive)
        val first = compose.onNodeWithText("Restored.").getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText(gate.output).getUnclippedBoundsInRoot()
        assertTrue(first.bottom <= second.top && second.bottom <= heading.getUnclippedBoundsInRoot().top)
        compose.onAllNodesWithText(task.request).assertCountEquals(1)
        fold.performClick()
        compose.onNodeWithText("Triggers").performClick()
        compose.onNodeWithText("Release gate #1").assertIsEnabled().performClick()

        showDiscussion(state.copy(flowState = state.flowState.copy(runs = listOf(job.copy(parents = emptyList(), previousContext = emptyList())))))
        fold.assertDoesNotExist()
        compose.onNodeWithText(task.request).assertIsDisplayed()
    }

    @Test
    fun validationStartsWithTheModelOutputAndKeepsPreviousContextOutOfTheChat() {
        val task = FlowTask(id = "1", request = "Restore drafts.")
        val source = FlowRun(id = "source", agentName = "Implement", sessionId = "s1", runNumber = 1,
            status = "success", output = "Drafts restored.")
        val context = ValidationContext(task.request, emptyList(), FlowContextOutput(source.agentName, source.output, source.status))
        val job = FlowRun(id = "gate", taskId = task.id, agentName = "Release gate", sessionId = "s2", runNumber = 2,
            humanValidation = true, sourceName = source.agentName, parents = listOf(source.id), status = "waiting",
            awaitingDecision = true, validationContext = context)
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s2"), agentFlows = true, flowHumanValidation = true,
            flowState = FlowState(tasks = listOf(task), runs = listOf(source, job)))
        showDiscussion(state)
        compose.onNodeWithText("Release gate #2").assertIsDisplayed()
        compose.onNodeWithText("Chat from Implement").assertDoesNotExist()
        compose.onNodeWithText("Message validator…").assertIsDisplayed()
        compose.onNodeWithText("You").assertDoesNotExist()
        compose.onNodeWithText("SOS · New work").assertDoesNotExist()
        compose.onNodeWithText("Original task").assertDoesNotExist()
        compose.onNodeWithText(task.request).assertDoesNotExist()
        val fold = compose.onNodeWithText("Previous context")
        val heading = compose.onNodeWithText("Model Output").assertIsDisplayed()
        assertTrue(fold.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= heading.getUnclippedBoundsInRoot().top)
        compose.onNodeWithText(source.output).assertIsDisplayed()
        fold.performClick()
        compose.onNodeWithText("Original task").assertIsDisplayed()
        compose.onNodeWithText(task.request).assertIsDisplayed()
        compose.onAllNodesWithText(source.output).assertCountEquals(1)
        compose.onNodeWithText("Approve").assertIsEnabled()
        compose.onNodeWithText("Reject").assertIsEnabled()
        fold.performClick()
        compose.onNodeWithContentDescription("Triggers").performClick()
        compose.onNodeWithText("Implement #1").assertIsEnabled().performClick()

        val previous = listOf(FlowContextOutput("Tests", "Missing retry.", "failure"),
            FlowContextOutput("Review", "Fix retry.", "failure", humanValidation = true))
        val decided = job.copy(status = "success", awaitingDecision = false, validationContext = context.copy(previous = previous),
            decisionText = "Ship it.")
        val records = listOf(obj("id" to "question", "role" to "user", "content" to listOf(obj("type" to "text", "text" to "How?"))),
            obj("id" to "answer", "role" to "assistant", "content" to listOf(obj("type" to "text", "text" to "By retrying."))))
        showDiscussion(state.copy(flowState = state.flowState.copy(runs = listOf(source, decided)), records = records))
        compose.onNodeWithText("Approved").assertIsDisplayed()
        compose.onNodeWithText("Validator").assertIsDisplayed()
        compose.onNodeWithText("How?").assertIsDisplayed()
        val answer = compose.onNodeWithText("By retrying.").assertIsDisplayed()
        val note = compose.onNodeWithText(decided.decisionText).assertIsDisplayed()
        assertTrue(answer.getUnclippedBoundsInRoot().bottom <= note.getUnclippedBoundsInRoot().top)
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(0)
        compose.onNodeWithText("Missing retry.").assertDoesNotExist()
        fold.performClick()
        compose.onNodeWithText("Tests").assertExists()
        compose.onNodeWithText("Review").assertExists()
        compose.onNodeWithText("Rejected").assertExists()
        val tests = compose.onNodeWithText("Missing retry.").getUnclippedBoundsInRoot()
        val review = compose.onNodeWithText("Fix retry.").getUnclippedBoundsInRoot()
        assertTrue(tests.bottom <= review.top && review.bottom <= heading.getUnclippedBoundsInRoot().top)
        compose.onAllNodesWithText(source.output).assertCountEquals(1)

        showDiscussion(state.copy(page = obj("hasOlder" to true), records = records))
        compose.onNodeWithText("Earlier messages").assertExists()
        fold.assertDoesNotExist()
        heading.assertDoesNotExist()
    }

    @Test
    fun validationBarStaysAboveTheComposerExceptWhileChatting() {
        val task = FlowTask(id = "1", request = "Deliver the release")
        val run = FlowRun(id = "job", taskId = task.id, agentName = "Human validation", sessionId = "s2", runNumber = 2,
            humanValidation = true, sourceName = "Implement", awaitingDecision = true, status = "waiting")
        val history = List(25) { n -> obj("role" to "assistant", "id" to "reply$n",
            "content" to listOf(obj("type" to "text", "text" to "The check returned $n."))) }
        fun show(job: FlowRun, work: Work = Work.IDLE) = showDiscussion(MobileState(Endpoints(), connected = true,
            session = obj("id" to "s2"), agentFlows = true, flowHumanValidation = true, work = work, records = history,
            flowDecisionText = true,
            flowState = FlowState(tasks = listOf(task), runs = listOf(job))), Modifier.requiredWidth(320.dp))
        show(run)
        compose.onNodeWithText("Human validation #2").assertIsDisplayed()
        compose.onNodeWithText(task.request).assertIsDisplayed()
        compose.onNodeWithText("Chat from Implement").assertIsDisplayed()
        compose.onNodeWithText("Previous context").assertDoesNotExist()
        compose.onNodeWithText("Message Implement…").assertIsDisplayed()
        compose.onNodeWithContentDescription("Awaiting decision").assertDoesNotExist()
        val bar = compose.onNodeWithText("Awaiting your decision")
        val approve = compose.onNodeWithText("Approve")
        val reject = compose.onNodeWithText("Reject")
        val composer = compose.onNode(hasSetTextAction())
        val initial = bar.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(reject.assertIsEnabled().getUnclippedBoundsInRoot().right <= approve.assertIsEnabled().getUnclippedBoundsInRoot().left)
        assertDecisionColor("Reject", negative)
        assertDecisionColor("Approve", positive)
        assertTrue(approve.getUnclippedBoundsInRoot().bottom <= composer.getUnclippedBoundsInRoot().top)
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(1)
        assertEquals(initial, bar.assertIsDisplayed().getUnclippedBoundsInRoot())
        composer.performTextReplacement("Add the year.")
        approve.assertDoesNotExist()
        reject.assertDoesNotExist()
        for (label in listOf("Send and refuse", "Send and Accept")) {
            val button = compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled()
            assertDecisionColor(label, if (label == "Send and refuse") negative else positive)
            assertTrue(button.getUnclippedBoundsInRoot().bottom <= composer.getUnclippedBoundsInRoot().top)
        }
        compose.onNodeWithContentDescription("Send message").assertIsEnabled()
        composer.performTextReplacement(" \n ")
        approve.assertIsEnabled()
        reject.assertIsEnabled()
        for ((job, work) in listOf(run to Work.SENDING, run.copy(status = "running") to Work.RUNNING,
            run.copy(status = "running") to Work.IDLE)) {
            show(job, work)
            bar.assertDoesNotExist()
            approve.assertDoesNotExist()
            reject.assertDoesNotExist()
            composer.assertIsDisplayed()
            compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        }
        show(run)
        bar.assertIsDisplayed()
        approve.assertIsEnabled()
        reject.assertIsEnabled()
        show(run.copy(status = "failure", awaitingDecision = false))
        bar.assertDoesNotExist()
        composer.assertDoesNotExist()
        compose.onNodeWithText("Rejected").assertIsDisplayed()
        assertLabelColor("Rejected", negative)
        compose.onNodeWithText("Back to jobs").assertIsEnabled()
    }

    @Test
    fun eligibleErrorKeepsItsMessageAndOneReadStyleResumeAboveTheLastActivity() {
        val run = FlowRun(id = "tests", agentName = "Tests", sessionId = "s2", status = "error",
            output = "Provider timed out.", canResume = true, anchor = "work")
        val summary = obj("turn" to "work", "items" to listOf(obj("id" to "child", "name" to "Review")))
        val work = obj("role" to "user", "id" to "work", "subsessions" to summary)
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s2"), agentFlows = true,
            flowState = FlowState(runs = listOf(run)), records = listOf(work,
                obj("role" to "activity", "id" to "first", "count" to 1),
                obj("role" to "activity", "id" to "last", "count" to 2),
                obj("role" to "activity", "id" to "empty", "count" to 0)))
        showDiscussion(state)
        compose.onNodeWithText(run.output).assertIsDisplayed()
        compose.onNodeWithText("Message Tests to resume this job").assertIsDisplayed()
        compose.onNodeWithContentDescription("Resume job").assertIsNotEnabled()
        val resume = compose.onNodeWithText("Resume")
        val bounds = resume.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot()
        val activities = compose.onAllNodesWithText("Activity")
        activities.assertCountEquals(2)
        assertTrue(bounds.top >= activities[0].getUnclippedBoundsInRoot().bottom)
        assertTrue((activities[1].getUnclippedBoundsInRoot().top - bounds.bottom).value in 0f..5f)

        compose.onNodeWithText("Subsessions").performClick()
        val read = compose.onNodeWithText("Read").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(read.right, bounds.right)
        assertEquals((read.bottom - read.top).value, (bounds.bottom - bounds.top).value, 1f)
        fun labelStyle(label: String) = mutableListOf<TextLayoutResult>().also { layouts ->
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        }.single().layoutInput.style
        assertEquals(labelStyle("Read"), labelStyle("Resume"))

        showDiscussion(state.copy(session = obj("id" to "fork")))
        resume.assertDoesNotExist()
        compose.onNodeWithContentDescription("Resume job").assertDoesNotExist()
        showDiscussion(state)
        resume.assertIsDisplayed().assertIsEnabled()
        showDiscussion(state.copy(work = Work.SENDING))
        resume.assertDoesNotExist()
        compose.onNodeWithContentDescription("Resume job").assertDoesNotExist()
        showDiscussion(state.copy(flowState = FlowState(runs = listOf(run.copy(canResume = false)))))
        resume.assertDoesNotExist()
        compose.onNodeWithContentDescription("Resume job").assertDoesNotExist()
        compose.onNodeWithText(run.output).assertIsDisplayed()
        showDiscussion(state.copy(flowState = FlowState(runs = listOf(run.copy(status = "failure")))))
        resume.assertDoesNotExist()
        compose.onNodeWithContentDescription("Resume job").assertIsDisplayed()
        showDiscussion(state.copy(records = listOf(work)))
        resume.assertDoesNotExist()
        compose.onNodeWithText(run.output).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("Retry with the fix.")
        compose.onNodeWithContentDescription("Resume job").assertIsEnabled()
    }

    @Test
    fun runNavigationAndComposerStaySeparateFromTheForkedTranscript() {
        val task = FlowTask(id = "9", request = "Deliver the fixture.")
        val source = FlowRun(id = "source", taskId = task.id, runNumber = 3, agentName = "Implement", sessionId = "s1",
            status = "success", output = "Implemented.")
        val run = FlowRun(id = "tests", taskId = task.id, runNumber = 2, agentName = "Tests", sessionId = "s2",
            status = "running", parents = listOf(source.id), anchor = "work")
        val work = obj("id" to "work", "role" to "user", "metadata" to obj("mode" to "slop"),
            "content" to listOf(obj("type" to "text", "text" to task.request)))
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s2"), agentFlows = true,
            flowState = FlowState(tasks = listOf(task), runs = listOf(source, run)), work = Work.RUNNING, records = listOf(work))
        showDiscussion(state)
        compose.onNodeWithContentDescription("Fork to chat").assertIsEnabled()
        compose.onNodeWithText("Cancel execution").assertIsEnabled()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()

        val done = run.copy(status = "failure", output = "Tests failed.")
        val next = FlowRun(id = "next", taskId = task.id, runNumber = 1, agentName = "Handoff", status = "queued", parents = listOf(run.id))
        val reply = obj("id" to "answer", "role" to "assistant", "content" to listOf(obj("type" to "text",
            "text" to """{"success":false,"output":"Tests failed."}""")))
        val complete = state.copy(work = Work.IDLE, records = listOf(work, reply),
            flowState = state.flowState.copy(runs = listOf(source, done, next)))
        showDiscussion(complete)
        compose.onNodeWithText("Tests #2").assertIsDisplayed()
        compose.onNodeWithText("Implement #3").assertIsDisplayed()
        compose.onNodeWithText("SOS · New work").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Slop").assertCountEquals(2)
        compose.onNodeWithText("Success").assertIsDisplayed()
        compose.onNodeWithText("Failure").assertIsDisplayed()
        compose.onNodeWithText("Implemented.").assertIsDisplayed()
        compose.onNodeWithText("Tests failed.").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("Triggers").performClick()
        compose.onNodeWithText("Triggered by").assertIsDisplayed()
        compose.onNodeWithText("Triggered").assertIsDisplayed()
        compose.onNodeWithText("Handoff #1").assert(withStatus("Queued")).assertIsNotEnabled()
        compose.onNode(hasText("Implement #3") and withStatus("Success")).performClick()

        val failed = complete.copy(flowState = complete.flowState.copy(runs = listOf(source, done.copy(canResume = true))))
        showDiscussion(failed.copy(session = obj("id" to "fork")))
        compose.onNodeWithContentDescription("Resume job").assertDoesNotExist()
        compose.onNodeWithText("Implemented.").assertIsDisplayed()
        compose.onNodeWithText("Tests failed.").assertIsDisplayed()
        compose.onNodeWithText("Triggers").assertDoesNotExist()
        compose.onNodeWithContentDescription("Fork to chat").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()

        showDiscussion(failed)
        compose.onNodeWithText("Message Tests to resume this job").assertIsDisplayed()
        compose.onNodeWithContentDescription("Resume job").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Retry with the fix.")
        compose.onNodeWithContentDescription("Resume job").assertIsEnabled()
    }

    @Test
    fun subsessionBranchesRemainIndependentWhenAnOpenDrawerSplits() {
        val items = listOf(obj("id" to "leaf", "name" to "Index", "parentId" to "cache"),
            obj("id" to "cache", "name" to "Cache", "parentId" to "storage"),
            obj("id" to "storage", "name" to "Storage"),
            obj("id" to "layout", "name" to "Layout", "parentId" to "ui"),
            obj("id" to "ui", "name" to "Rendering", "running" to true))
        val first = obj("after" to "first", "ids" to listOf("leaf", "cache", "storage"))
        val last = obj("after" to "later", "ids" to listOf("layout", "ui"), "running" to true)
        val combined = obj("after" to "first", "ids" to items.map { it.str("id") }, "running" to true)
        val drawers = mutableStateOf(listOf(combined))
        compose.runOnIdle {
            compose.activity.setContent {
                val summary = obj("turn" to "u", "items" to items, "drawers" to drawers.value)
                val records = listOf(obj("role" to "user", "id" to "u", "subsessions" to summary),
                    obj("role" to "activity", "id" to "first", "count" to 1),
                    obj("role" to "activity", "id" to "later", "count" to 1))
                val groups = rememberSubsessions(project(records))
                SosTheme { Column(Modifier.requiredWidth(320.dp)) {
                    groups.values.forEach { SubsessionDrawer("slop", it) {} }
                } }
            }
        }
        compose.onNodeWithText("2 subsessions", substring = true).performClick()
        compose.onNodeWithText("Cache").assertDoesNotExist()
        compose.onNodeWithText("Storage").performClick()
        compose.onNodeWithText("Index").assertDoesNotExist()
        compose.onNodeWithText("Cache").performClick()
        compose.onNodeWithText("Index").assertIsDisplayed()
        compose.onNodeWithText("Layout").assertDoesNotExist()
        compose.onNodeWithText("Rendering").performClick()
        compose.onNodeWithText("Storage").performClick()
        compose.onNodeWithText("Index").assertDoesNotExist()
        compose.onNodeWithText("Layout").assertIsDisplayed()
        compose.onNodeWithText("Storage").performClick()
        compose.runOnIdle { drawers.value = listOf(last, first) }
        compose.onNodeWithText("Index").assertIsDisplayed()
        compose.onNodeWithText("Layout").assertIsDisplayed()
        compose.onAllNodesWithText("Subsessions")[0].performClick()
        compose.onNodeWithText("Layout").assertDoesNotExist()
        compose.onNodeWithText("Index").assertIsDisplayed()
    }

    @Test
    fun firstMessageStaysInPlaceWhenTurnActionsAppear() {
        val text = "First message"
        val pending = MobileState(Endpoints(), connected = true, work = Work.SENDING, unconfirmed = Draft(text))
        showDiscussion(pending)
        val message = compose.onNodeWithText(text)
        val bounds = message.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithContentDescription("Undo this turn").assertDoesNotExist()
        compose.onNodeWithContentDescription("Fork from this turn").assertDoesNotExist()

        val user = obj("id" to "u", "role" to "user", "metadata" to obj("mode" to pending.mode),
            "content" to listOf(obj("type" to "text", "text" to text)))
        showDiscussion(pending.copy(session = obj("id" to "first"), work = Work.RUNNING, unconfirmed = null, records = listOf(user)))
        compose.onNodeWithContentDescription("Undo this turn").assertIsDisplayed()
        compose.onNodeWithContentDescription("Fork from this turn").assertIsDisplayed()
        assertEquals(bounds, message.getUnclippedBoundsInRoot())
    }

    @Test
    fun deleteFlowRequiresOneTimeConsentEvenWithAScope() {
        val scope = "Delete flow \"Delivery\" (ID \"flow-7\", etag \"v1\"): remove the definition, tasks, jobs, notifications and pending triggers; keep conversations."
        val title = "Delete flow “Delivery”?"
        val consequences = "This permanently deletes the flow definition, tasks, jobs, notifications and pending triggers. Conversation history is kept."
        val details = obj("arguments" to obj("flowId" to "flow-7", "etag" to "v1"), "working_directory" to "/other",
            "workspace" to "/project", "title" to title, "consequences" to consequences)
        val permission = obj("type" to "permission.requested", "permissionId" to "p", "tool" to "delete_flow",
            "permission" to "flow", "patterns" to listOf(scope), "always" to listOf(scope), "details" to details)
        val state = MobileState(Endpoints(), connected = true, permission = permission)
        compose.runOnIdle {
            val controller = ViewModelProvider(compose.activity)[MobileViewModel::class.java].controller
            compose.activity.setContent { SosTheme { HumanRequests(state, controller) } }
        }
        compose.onNodeWithText("Review").performClick()
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText("flow-7 · /project").assertIsDisplayed()
        compose.onNodeWithText(consequences).assertIsDisplayed()
        compose.onNodeWithText("Always yes", substring = true).assertDoesNotExist()
        compose.onNodeWithText("No").assertIsEnabled()
        compose.onNodeWithContentDescription("Delete flow").assertIsEnabled()
        compose.onNodeWithText("Later").performClick()
        compose.onNodeWithText("Review").assertIsDisplayed()
    }

    @Test
    fun bashPromptReplacesDraftAndAdvancesOneFieldAtATime() {
        val question = obj("type" to "bash_prompt.requested", "questionId" to "q1", "command" to "example \"\$TOKEN\" \"\$PATH\"",
            "workdir" to "/example", "fields" to obj("TOKEN" to true, "PATH" to false))
        showDiscussion(MobileState(Endpoints(), connected = true, question = question))
        compose.onNodeWithText("Bash prompt").assertIsDisplayed()
        compose.onNodeWithText("Input 1 of 2").assertIsDisplayed()
        compose.onNodeWithText("Review").assertDoesNotExist()
        compose.onNodeWithContentDescription("Context usage unavailable").assertDoesNotExist()
        val field = compose.onNode(hasSetTextAction())
        field.assertIsFocused().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.performTextInput("private-test-input")
        field.performImeAction()
        field.assertIsFocused().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
        compose.onNodeWithText("Input 2 of 2").assertExists()
        compose.onNodeWithText("PATH").assertIsDisplayed()
        compose.onNodeWithText("Run command").performScrollTo().assertIsEnabled()
    }

    @Test
    fun tappingASuggestionKeepsFocusAndDoesNotInsertTheHint() {
        val info = obj("skills" to listOf(obj("name" to "check-api", "argument-hint" to "[directory]")))
        showDiscussion(MobileState(Endpoints(), connected = true, info = info))
        val field = compose.onNode(hasSetTextAction())
        field.performClick().performTextInput("/ch")
        compose.onNodeWithText("Skill").assertIsDisplayed().performClick()
        field.assertIsFocused().performTextInput("src/http")
        field.assertTextEquals("/check-api src/http")
        compose.onNodeWithText("Skill").assertDoesNotExist()
        field.performTextReplacement("/con")
        compose.onNodeWithText("/connect").assertIsDisplayed().assertTextEquals("/connect").performClick()
        field.assertIsFocused().assertTextEquals("/connect ")
    }

    @Test
    fun pullingDownInEmptyHistoryDismissesFocusWithoutLosingTheDraft() {
        showDiscussion(MobileState(Endpoints(), connected = true))
        val composer = compose.onNode(hasSetTextAction())
        val history = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        composer.performClick().performTextInput("Keep this draft")
        history.performTouchInput { swipeUp() }
        composer.assertIsFocused()
        history.performTouchInput { swipeDown() }
        composer.assertIsNotFocused().assertTextEquals("Keep this draft")
    }

    @Test
    fun codexRemainingSitsOutsideTheModelButtonAndTappingItFocusesTheDraft() {
        val info = obj("provider" to "openai", "model" to "gpt-5", "reasoning" to "medium",
            "codex_remaining_percent" to 72, "reasoning_levels" to listOf("low", "medium", "high"))
        // Exercise the inline layout independently of the emulator's screen width.
        showDiscussion(MobileState(Endpoints(), connected = true, info = info), Modifier.requiredWidth(420.dp))
        val remaining = compose.onNodeWithText("72%").assertIsDisplayed().assertHasNoClickAction()
        val model = compose.onNode(hasClickAction() and hasText("gpt-5") and hasText("Medium"))
        val label = remaining.getUnclippedBoundsInRoot()
        val button = model.getUnclippedBoundsInRoot()
        assertTrue(label.right < button.left && label.top >= button.top && label.bottom <= button.bottom)
        remaining.performTouchInput { click(center) }
        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNodeWithText("Model & reasoning").assertDoesNotExist()
        model.performClick()
        compose.onNodeWithText("Model & reasoning").assertIsDisplayed()
    }

    @Test
    fun narrowBusyComposerStacksQuotaAboveTheModelBeforeTheActions() {
        val microphone = Microphone(object : VoiceModel {
            override val name = "Fixture"
            override val sizeMB = 1
            override var enabled = true
            override val installed = true
            override suspend fun remove() = Unit
            override suspend fun download(progress: (Int) -> Unit) = Unit
        }) { error("Unexpected dictation") }
        val info = obj("provider" to "openai", "model" to "gpt-5", "reasoning" to "medium",
            "codex_remaining_percent" to 100, "reasoning_levels" to listOf("low", "medium", "high"))
        showDiscussion(MobileState(Endpoints(), connected = true, info = info, work = Work.RUNNING),
            Modifier.requiredWidth(360.dp), microphone)
        val quota = compose.onNodeWithText("100%").assertIsDisplayed().assertHasNoClickAction()
        val model = compose.onNode(hasClickAction() and hasText("gpt-5") and hasText("Medium"))
        val button = model.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(button.right - button.left >= 48.dp)
        assertTrue(quota.getUnclippedBoundsInRoot().bottom <= button.top)
        for (name in listOf("Start dictation", "Queue message", "Cancel execution")) {
            val action = compose.onNodeWithContentDescription(name).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(button.right <= action.left)
        }
        model.performTouchInput { click(center) }
        compose.onNodeWithText("Model & reasoning").assertIsDisplayed()
    }

    @Test
    fun modelAndReasoningShareOneButtonAndOpenOnlyTheModelRowAndSlider() {
        val info = obj("provider" to "fixture", "model" to "example-model", "reasoning" to "medium",
            "reasoning_levels" to listOf("low", "medium", "high"))
        showDiscussion(MobileState(Endpoints(), connected = true, info = info))
        compose.onNode(hasClickAction() and hasText("example-model") and hasText("Medium")).performClick()
        compose.onNodeWithText("Model & reasoning").assertIsDisplayed()
        compose.onNodeWithContentDescription("Thinking").assertIsDisplayed()
        compose.onNodeWithText("Low").assertIsDisplayed()
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("Context budget").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search model or provider").assertDoesNotExist()
        compose.onNode(hasText("example-model") and hasText("fixture")).performClick()
        compose.onNodeWithContentDescription("Search model or provider").assertIsDisplayed()
    }

    @Test
    fun memoryMarkerAndToolTitlesStayBlueEvenWhenTheBookIsOff() {
        val mode = mutableStateOf(MemoryMode.OFF)
        val row = ActivityRow("group", items = listOf(obj("toolName" to "memory_read"),
            obj("toolName" to "memory_save", "result" to obj("isError" to true)),
            obj("toolName" to "crewmate_memory"), obj("toolName" to "dive_memory"), obj("toolName" to "bash")))
        compose.runOnIdle {
            val controller = ViewModelProvider(compose.activity)[MobileViewModel::class.java].controller
            compose.activity.setContent {
                val state = MobileState(Endpoints(), connected = true, info = obj("memoryMode" to mode.value.wire))
                SosTheme {
                    Column {
                        MemoryButton(state, controller)
                        ActivityCard(row, state, controller)
                    }
                }
            }
        }
        fun hasDepth(matcher: SemanticsMatcher): Boolean {
            val image = compose.onNode(matcher).captureToImage().asAndroidBitmap()
            return (0 until image.width).any { x -> (0 until image.height).any { y -> image.getPixel(x, y) == Depth.toArgb() } }
        }
        assertTrue(hasDepth(hasText("Activity")))
        compose.onNodeWithText("Activity").performClick()
        assertLabelColor("memory_read · Pending", Depth.toArgb())
        assertLabelColor("memory_save · Failed", Depth.toArgb())
        assertLabelColor("crewmate_memory · Pending", Depth.toArgb())
        assertLabelColor("dive_memory · Pending", Depth.toArgb())
        assertLabelColor("bash · Pending", Coral.toArgb())
        for (selection in MemoryMode.entries) {
            compose.runOnIdle { mode.value = selection }
            assertEquals(selection != MemoryMode.OFF, hasDepth(hasContentDescription("Memory: ${selection.label}")))
        }
    }

    @Test
    fun reopenedMemoryUpdatesExpandDirectlyToTheirOwnRecordedDiff() {
        val tools = listOf("memory_read", "memory_update", "memory_update", "crewmate_memory", "dive_memory")
        val items = tools.mapIndexed { index, tool ->
            obj("toolName" to tool, "callId" to "c$index", "activityIndex" to index, "result" to obj("isError" to false))
        }
        val row = ActivityRow("group", obj("count" to tools.size, "activities" to items), items, imported = true)
        val test = "--- Test policy\n+++ Test policy\n@@ -1,2 +1,2 @@\n Run unit tests.\n"
        val patches = listOf("", test + "-Retry once.\n+Retry twice.", test + "-Retry twice.\n+Do not retry.",
            "--- Crewmate memory\n+++ Crewmate memory\n@@ -1 +1 @@\n-Keep replies short.\n+Use one sentence.",
            "--- Dive memory\n+++ Dive memory\nnot a patch")
        val requests = mutableListOf<Int>()
        compose.runOnIdle {
            val controller = ViewModelProvider(compose.activity)[MobileViewModel::class.java].controller
            compose.activity.setContent {
                SosTheme {
                    Column {
                        ActivityCard(row, MobileState(Endpoints()), controller, details = { group, index ->
                            check(group == "group" && index != null)
                            requests += index
                            val title = when (index) { 3 -> "Crewmate memory"; 4 -> "Dive memory"; else -> "Test policy" }
                            val field = obj("title" to title, "diff" to patches[index])
                            obj("result" to obj("output" to "Saved", "metadata" to obj("memory_diffs" to listOf(field))))
                        })
                    }
                }
            }
        }
        compose.onNodeWithText("Activity").performClick()
        compose.onNodeWithText("memory_read · Completed").assertIsDisplayed()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        for (index in listOf(1, 2, 1, 3)) {
            val toggle = compose.onAllNodesWithText("${tools[index]} · Completed")[if (index == 2) 1 else 0]
            toggle.performClick()
            compose.onNodeWithText("Diff").assertIsDisplayed()
            compose.onNodeWithText(patches[index]).assertIsDisplayed()
            compose.onNodeWithText("Arguments").assertDoesNotExist()
            compose.onNodeWithText("Result").assertDoesNotExist()
            toggle.performClick()
            compose.onNodeWithText("Diff").assertDoesNotExist()
        }
        compose.onNodeWithText("dive_memory · Completed").performClick()
        compose.onNodeWithText("Diff").assertDoesNotExist()
        compose.onNodeWithText("Arguments").assertIsDisplayed()
        compose.onNodeWithText("Result").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(1, 2, 1, 3, 4), requests) }
    }

    @Test
    fun memoryModeSitsBesideTheMenuOnANarrowBusyChat() {
        val info = obj("memoryMode" to "read_only", "model" to "alpha", "provider" to "fixture")
        showDiscussion(MobileState(Endpoints(), connected = true, info = info, work = Work.RUNNING), Modifier.requiredWidth(320.dp))
        val menu = compose.onNodeWithContentDescription("Open conversations").getUnclippedBoundsInRoot()
        val button = compose.onNodeWithContentDescription("Memory: Read only").assertIsDisplayed()
        val book = button.getUnclippedBoundsInRoot()
        assertTrue(menu.right <= book.left && menu.top == book.top)
        for (label in listOf("Context usage unavailable", "Composer tools", "Queue message", "Cancel execution")) {
            assertTrue(book.bottom < compose.onNodeWithContentDescription(label).assertIsDisplayed().getUnclippedBoundsInRoot().top)
        }
        button.performClick()
        compose.onNodeWithText("Off").assertIsNotSelected()
        compose.onNodeWithText("Read only").assertIsSelected()
        compose.onNodeWithText("Read & Write").assertIsNotSelected()
    }

    @Test
    fun memoryManagerRetriesReadsAndKeepsEditsAndDeletionsPendingUntilConfirmed() {
        val wire = FixtureWire(obj("memoryMode" to "off"))
        val controller = wire.controller
        fun reply(request: String, kind: String, vararg fields: Pair<String, Any?>) {
            compose.runOnIdle {
                assertEquals(request, wire.request.kind)
                wire.replies.trySend(obj("type" to kind, "requestId" to wire.request.str("requestId"), *fields))
            }
        }
        val summary = obj("id" to "m1", "title" to "Search", "scope" to "repository", "description" to "Order",
            "date" to "2026-06-15", "sourceSession" to "s1")
        val original = Record(summary + obj("content" to "Sort first."))
        try {
            compose.runOnIdle { controller.connect("Fixture", "wss://daemon.test", "0".repeat(64)) }
            compose.waitUntil(5_000) { controller.state.value.connected }
            compose.runOnIdle {
                compose.activity.setContent { SosTheme { MemoryManager(controller.state.collectAsState().value, controller) {} } }
            }
            compose.onNodeWithText("Global").assertIsSelected()
            compose.onNodeWithText("Off").assertDoesNotExist()
            compose.onNodeWithContentDescription("Loading memories…").assertIsDisplayed()
            reply("memory.list", "request.failed", "error" to "Unavailable")
            compose.onNodeWithText("Unavailable").assertIsDisplayed()
            compose.onNodeWithText("Retry").performClick()
            reply("memory.list", "memory.listed", "scope" to "global", "memories" to emptyList<Record>())
            compose.onNodeWithText("No memories in this scope.").assertIsDisplayed()
            compose.onNodeWithText("Repository").performClick()
            reply("memory.list", "memory.listed", "scope" to "repository", "memories" to listOf(summary))
            compose.onNodeWithText("Search").performClick()
            reply("memory.read", "memory.detail", "memory" to original)
            compose.onNodeWithText("Sort first.").assertIsDisplayed()
            compose.onNodeWithText("Edit").performClick()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithText("Sort first.").performTextReplacement("Discard me")
            compose.onNodeWithText("Cancel").performScrollTo().performClick()
            compose.onNodeWithText("Sort first.").assertIsDisplayed()
            compose.onNodeWithText("Edit").performClick()
            compose.onNodeWithText("Sort first.").performTextReplacement("Limit next.")
            compose.onNodeWithText("Save").performScrollTo().performClick()
            reply("memory.update", "request.failed", "error" to "Not saved")
            compose.onNodeWithText("Limit next.").assertExists()
            compose.onNodeWithText("Save").performScrollTo().performClick()
            reply("memory.update", "memory.saved", "memory" to Record(original + obj("content" to "Confirmed")))
            compose.onNodeWithText("Confirmed").assertIsDisplayed()
            compose.onNodeWithContentDescription("Delete memory").performClick()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Confirmed").assertIsDisplayed()
            compose.onNodeWithContentDescription("Delete memory").performClick()
            compose.onNodeWithContentDescription("Confirm deletion").performClick().assertIsNotEnabled()
            reply("memory.delete", "memory.deleted", "id" to "m1")
            reply("memory.list", "memory.listed", "scope" to "repository", "memories" to emptyList<Record>())
            compose.onNodeWithText("No memories in this scope.").assertIsDisplayed()
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun folderSelectionOnNarrowScreensCanRetryWithoutSavingTheDefault() {
        val info = obj("workspace" to "/fixture")
        val wire = FixtureWire(info)
        val controller = wire.controller
        var closed = false
        try {
            compose.runOnIdle { controller.connect("Fixture", "wss://daemon.test", "0".repeat(64)) }
            compose.waitUntil(5_000) { controller.state.value.connected }
            compose.runOnIdle {
                compose.activity.setContent {
                    SosTheme { Box(Modifier.requiredWidth(320.dp)) {
                        FoldersScreen(controller.state.collectAsState().value, controller) { closed = true }
                    } }
                }
            }
            val select = compose.onNodeWithText("Select")
            val save = compose.onNodeWithText("Select and set as default")
            select.assertIsDisplayed().assertIsNotEnabled()
            save.assertIsDisplayed().assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals("workspace.browse", wire.request.kind)
                assertEquals("/fixture", wire.request.str("path"))
                wire.replies.trySend(obj("type" to "workspace.entries", "requestId" to wire.request.str("requestId"), "path" to "/fixture"))
            }
            val field = compose.onNode(hasSetTextAction())
            field.performTextReplacement("/unverified")
            select.assertIsNotEnabled()
            save.assertIsNotEnabled()
            field.performTextReplacement("/fixture")
            save.assertIsEnabled().performClick()
            select.assertIsNotEnabled()
            save.assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals("workspace.switch", wire.request.kind)
                assertEquals("/fixture", wire.request.str("path"))
                assertTrue(wire.request.flag("set_as_default"))
                wire.replies.trySend(obj("type" to "request.failed", "requestId" to wire.request.str("requestId"), "error" to "Save failed"))
            }
            compose.onNodeWithText("Save failed").assertIsDisplayed()
            save.assertIsEnabled()
            select.assertIsEnabled().performClick()
            compose.runOnIdle {
                assertFalse(closed)
                assertEquals("workspace.switch", wire.request.kind)
                assertEquals("/fixture", wire.request.str("path"))
                assertFalse("set_as_default" in wire.request)
                wire.replies.trySend(obj("type" to "worktree.switched", "requestId" to wire.request.str("requestId"), "info" to info))
            }
            compose.runOnIdle { assertTrue(closed) }
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun thinkingSliderStaysInPlaceUntilTheDaemonConfirms() {
        val info = obj("provider" to "fixture", "model" to "example-model", "reasoning" to "low",
            "reasoning_levels" to listOf("low", "medium", "high"))
        val wire = FixtureWire(info)
        val controller = wire.controller
        try {
            compose.runOnIdle {
                controller.connect("Fixture", "wss://daemon.test", "0".repeat(64))
                compose.activity.setContent {
                    SosTheme { ModelSettingsSheet(controller.state.collectAsState().value, controller) {} }
                }
            }
            val slider = compose.onNodeWithContentDescription("Thinking")
            val bounds = slider.assertIsEnabled().getUnclippedBoundsInRoot()
            val medium = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Medium")
            slider.performTouchInput { click(center) }
            slider.assertIsNotEnabled().assert(medium)
            assertEquals(bounds, slider.getUnclippedBoundsInRoot())
            compose.mainClock.advanceTimeBy(500)
            compose.onNodeWithContentDescription("Saving…").assertIsDisplayed()
            assertEquals(bounds, slider.getUnclippedBoundsInRoot())
            compose.runOnIdle {
                assertEquals("reasoning.set", wire.request.kind)
                assertEquals("medium", wire.request.str("reasoning"))
                wire.replies.trySend(obj("type" to "reasoning.updated", "requestId" to wire.request.str("requestId"),
                    "info" to obj("reasoning" to "medium")))
            }
            slider.assertIsEnabled().assert(medium)
            assertEquals(bounds, slider.getUnclippedBoundsInRoot())
        } finally {
            compose.runOnIdle { controller.close() }
        }
    }

    @Test
    fun contextStaysCenteredBetweenCountdownAndRedoAndOpensTheBudget() {
        val info = obj("provider" to "fixture", "model" to "alpha", "total_context" to 65536,
            "last_turn_used_context" to 32768, "can_redo" to true)
        showDiscussion(MobileState(Endpoints(), connected = true, info = info, session = obj("id" to "s1"),
            sendDeadline = TestTimeSource().markNow() + 10.seconds), Modifier.requiredWidth(320.dp))
        compose.onNodeWithContentDescription("Memory: Off").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send message").assertIsDisplayed()
        val context = compose.onNodeWithContentDescription("Context usage: 32 768 / 65 536 [50%]")
        val bounds = context.assertIsDisplayed().getUnclippedBoundsInRoot()
        val field = compose.onNode(hasSetTextAction()).getUnclippedBoundsInRoot()
        val countdown = compose.onNodeWithContentDescription("Send available in 10 seconds").assertIsDisplayed()
        val redo = compose.onNodeWithContentDescription("Redo last turn").assertIsDisplayed().assertIsEnabled()
        assertEquals((bounds.left - field.left).value, (field.right - bounds.right).value, 1f)
        assertTrue(countdown.getUnclippedBoundsInRoot().right <= bounds.left)
        assertTrue(bounds.right <= redo.getUnclippedBoundsInRoot().left)
        context.performClick()
        compose.onNodeWithText("Context budget").assertIsDisplayed()
        compose.onNodeWithText("Model & reasoning").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search model or provider").assertDoesNotExist()
    }

    @Test
    fun contextDialogUsesTheSelectedProvidersMaximumAndAllowsTheDefault() {
        val activity = compose.activity
        val info = obj("provider" to "first", "model" to "same", "context_limit" to 65536)
        val state = MobileState(Endpoints(), connected = true, info = info)
        val picked = obj("provider" to "second", "model" to "same", "max_context" to 98304)
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { SosTheme { ContextBudgetDialog(state, controller, picked, close = {}) } }
        }
        val limit = compose.onNode(hasSetTextAction())
        val save = compose.onNodeWithText("Save")
        compose.onNodeWithText("98304").assertIsDisplayed()
        for (invalid in listOf("32767", "98305")) {
            limit.performTextReplacement(invalid)
            save.assertIsNotEnabled()
        }
        limit.performTextReplacement("")
        save.assertIsEnabled()
    }

    @Test
    fun compactionMovesFromLiveProgressToACollapsedCheckpointBetweenActivities() {
        val user = obj("id" to "u", "role" to "user", "metadata" to obj("mode" to "slop"),
            "content" to listOf(obj("type" to "text", "text" to "Request")))
        val call = obj("id" to "a", "role" to "assistant", "content" to listOf(obj("type" to "reasoning", "text" to "First call")))
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "fixture"),
            records = listOf(user, call), work = Work.RUNNING)
        showDiscussion(state.copy(automaticCompaction = true, compactionAttempt = "2 / 3"))
        compose.onNodeWithText("2 / 3").assertIsDisplayed()
        compose.onNodeWithText("Compaction").performClick()
        compose.onNodeWithText("Summarizing earlier messages…").assertIsDisplayed()

        val summary = obj("id" to "summary", "role" to "assistant", "compaction" to obj("source" to 2),
            "content" to listOf(obj("type" to "text", "text" to "Keep **this context**.")),
            "metadata" to obj("model" to "Example model", "reasoning" to "medium", "duration_ms" to 5000))
        showDiscussion(state.copy(records = state.records + summary))
        val checkpoint = compose.onNodeWithText("Compaction")
        val activities = compose.onAllNodesWithText("Activity")
        val bounds = checkpoint.getUnclippedBoundsInRoot()
        assertEquals(32f, (bounds.top - activities[0].getUnclippedBoundsInRoot().top).value, 1f)
        assertEquals(32f, (activities[1].getUnclippedBoundsInRoot().top - bounds.top).value, 1f)
        compose.onNodeWithText("2 / 3").assertDoesNotExist()
        compose.onNodeWithText("Keep this context.").assertDoesNotExist()
        compose.onNodeWithText("Example model · Medium · 5s").assertDoesNotExist()
        checkpoint.performClick()
        compose.onNodeWithText("Keep this context.").assertIsDisplayed()
        compose.onNodeWithText("Example model · Medium · 5s").assertIsDisplayed()
    }

    @Test
    fun historyArrowReturnsToTheLatestMessage() {
        val workspace = "/daemon/projects/${"parent-directory/".repeat(8)}active-worktree"
        val records = (1..30).map { index ->
            obj("id" to "history-$index", "role" to "assistant",
                "content" to listOf(obj("type" to "text", "text" to "History message $index")))
        }
        var explorerOpened = false
        showDiscussion(MobileState(Endpoints(), connected = true, session = obj("id" to "fixture-discussion", "workspace" to "/previous-worktree"),
            info = obj("workspace" to workspace), records = records, page = obj("total" to 60, "hasOlder" to true))) { explorerOpened = true }
        val arrow = compose.onNodeWithContentDescription("Jump to latest messages")
        val path = compose.onNodeWithText(workspace)
        compose.onNodeWithText("History message 30").assertIsDisplayed()
        path.assertIsDisplayed()
        assertTrue(path.getUnclippedBoundsInRoot().top > compose.onNodeWithContentDescription("Send message").getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText("/previous-worktree").assertDoesNotExist()
        arrow.assertDoesNotExist()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(0)
        compose.onNodeWithText("Earlier messages").assertIsDisplayed()
        compose.onNodeWithText("Jump in history").assertDoesNotExist()
        path.assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(explorerOpened) }
        compose.onNodeWithContentDescription("SOS").assertDoesNotExist()
        arrow.assertIsDisplayed().performClick()
        compose.onNodeWithText("History message 30").assertIsDisplayed()
        arrow.assertDoesNotExist()
    }

    @Test
    fun historyArrowReachesTheFooterOfAnOversizedFinalReply() {
        val answer = "A line of the answer.\n".repeat(120) + "\nFinal paragraph"
        val record = obj("id" to "long-answer", "role" to "assistant", "metadata" to obj("model" to "Last footer"),
            "content" to listOf(obj("type" to "text", "text" to answer)))
        showDiscussion(MobileState(Endpoints(), connected = true, session = obj("id" to "long-reply"), records = listOf(record)))
        val arrow = compose.onNodeWithContentDescription("Jump to latest messages")
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(0)
        arrow.assertIsDisplayed().performClick()
        compose.onNodeWithText("Final paragraph").assertIsDisplayed()
        compose.onNodeWithText("Last footer").assertIsDisplayed()
        arrow.assertDoesNotExist()
    }

    @Test
    fun activityEntriesKeepAnEvenRhythmWithLongToolTitles() {
        val activity = compose.activity
        val read = obj("toolName" to "read")
        val vote = obj("decision" to "yes", "confidence" to 0.99975239645)
        val bash = obj("toolName" to "bash", "arguments" to obj("mainCommand" to "gradlew"),
            "result" to obj("metadata" to obj("exit" to 0, "permissions" to listOf(vote))))
        val row = ActivityRow("steps", items = listOf(read, read, obj("kind" to "reasoning"), bash, read))
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent {
                SosTheme {
                    Column(Modifier.widthIn(max = 300.dp)) { ActivityCard(row, MobileState(Endpoints()), controller) }
                }
            }
        }
        compose.onNodeWithText("Activity").performClick()
        fun center(label: String, index: Int = 0): Float {
            val bounds = compose.onAllNodesWithText(label, substring = true, useUnmergedTree = true)[index].getUnclippedBoundsInRoot()
            return (bounds.top.value + bounds.bottom.value) / 2
        }
        val centers = listOf(center("read"), center("read", 1), center("Reasoning"), center("bash"), center("read", 2))
        val gaps = centers.zipWithNext { a, b -> b - a }
        gaps.forEach { assertEquals(gaps.first(), it, 1f) }
        compose.onNodeWithText("Exit code 0", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun opensReviewFromTheSelectedHunkAndReturnsToIt() {
        val activity = compose.activity
        val diff = obj("path" to "fixture.txt", "patch" to "@@ -0,0 +1 @@\n+one\n@@ -1,0 +3 @@\n+three", "after" to "one\ntwo\nthree\n")
        val part = obj("complete" to true, "diffs" to listOf(diff), "explanation" to "Two additions")
        val step = obj("identity" to "step-1", "whole" to part, "substeps" to listOf(part))
        val plan = obj("title" to "Add fixture", "substeps" to listOf(obj("title" to "Add two lines")))
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "fixture-implementation"),
            info = obj("implementation_execution" to true, "implementation_view" to true),
            implementation = obj("status" to "completed", "steps" to listOf(step), "plan" to obj("steps" to listOf(plan))))
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { MaterialTheme(colorScheme = SosColors) { ImplementationScreen(state, controller, {}, {}) } }
        }
        val review = compose.onNodeWithContentDescription("Open review")
        val header = review.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithText("Inspect changes").performScrollTo().performClick()
        compose.onNodeWithText("Mark reviewed").assertIsDisplayed()
        compose.onNodeWithText("Validate step").assertDoesNotExist()
        compose.onNodeWithContentDescription("Next hunk").performClick()
        assertEquals(header, review.getUnclippedBoundsInRoot())
        review.performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("fixture.txt · hunk 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Expand review").performClick()
        compose.onNodeWithContentDescription("Show code").performClick()
        compose.onNodeWithContentDescription("Close review").performClick()
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        compose.onNodeWithText("Steps").performClick()
        compose.onNodeWithText("Human validation").performScrollTo().performClick()
        assertEquals(header, review.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Mark reviewed").assertDoesNotExist()
        compose.onNodeWithText("Validate step").performScrollTo().performClick()
        compose.onNodeWithText("Validate all substeps?").assertIsDisplayed()
    }

    @Test
    fun correctionDecisionLivesInReviewAndDoesNotAuthorizeValidation() {
        val step = obj("identity" to "s", "whole" to obj("complete" to true))
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "correction"),
            info = obj("implementation_execution" to true, "implementation_view" to true),
            implementation = obj("proposed_rework" to "Handle negative inputs", "revision" to 4, "steps" to listOf(step),
                "plan" to obj("steps" to listOf(obj("title" to "Limit results")))))
        compose.runOnIdle {
            val controller = ViewModelProvider(compose.activity)[MobileViewModel::class.java].controller
            compose.activity.setContent { SosTheme { ImplementationScreen(state, controller, {}, {}) } }
        }
        compose.onNodeWithText("Review chat").assertIsDisplayed()
        compose.onNodeWithText("Accept").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Decline").assertIsEnabled()
        compose.onNodeWithText("Validate step").assertDoesNotExist()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Close review").performClick()
        compose.onNodeWithText("Decline").assertDoesNotExist()
        compose.onNodeWithContentDescription("Open review").performClick()
        compose.onNodeWithText("Handle negative inputs").assertExists()
    }

    @Test
    fun fullFileDiffHasOneHorizontalScrollRangeDespiteShortLines() {
        val longLine = "long fixture line ".repeat(40).trimEnd()
        val diff = obj("path" to "fixture.txt", "patch" to "@@ -0,0 +1,2 @@\n+$longLine\n+short", "after" to "$longLine\nshort\n")
        compose.runOnIdle {
            compose.activity.setContent {
                MaterialTheme(colorScheme = SosColors) { DiffInspection(diffHunks(diff).single(), 0, 1, false, {}, select = {}) }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Show patch").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Show patch").assertIsDisplayed()
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val viewport = compose.onNode(SemanticsMatcher.keyIsDefined(horizontal), useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(viewport.config[horizontal].maxValue() > 0f)
    }

    @Test
    fun storesDaemonTokensInKeystoreRatherThanPlainPreferences() {
        val context = compose.activity.applicationContext
        val endpoint = "wss://keystore-test.invalid/sos"
        val token = "ab".repeat(32)
        val storage = AndroidStorage(context)
        try {
            storage.saveToken(endpoint, token)
            assertEquals(token, AndroidStorage(context).token(endpoint))
            val prefs = context.getSharedPreferences("daemon-connections", 0)
            assertFalse(prefs.getString("token:$endpoint", "").orEmpty().contains(token))
            assertNull(AndroidStorage(context).token("wss://other.invalid/sos"))
        } finally {
            storage.saveToken(endpoint, null)
        }
        assertNull(storage.token(endpoint))
    }
}
