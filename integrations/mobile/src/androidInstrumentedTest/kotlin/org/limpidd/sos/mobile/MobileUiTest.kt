package org.limpidd.sos.mobile

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MobileUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensOnAnEmptyChatAndNewReturnsToIt() {
        compose.onNodeWithText("Build together, step by step.").assertIsDisplayed()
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
        compose.onNodeWithText("Recents").assertIsDisplayed()
        compose.onNodeWithText("New").performClick()
        compose.onNodeWithText("Build together, step by step.").assertIsDisplayed()
    }

    @Test
    fun daemonButtonOpensTheListBeforeTheAddForm() {
        compose.onNodeWithContentDescription("Open conversations").performClick()
        compose.onNodeWithText("Daemon").performClick()
        compose.onNodeWithText("Daemon connections").assertIsDisplayed()
        compose.onNodeWithText("Daemon token").assertDoesNotExist()
        compose.onNodeWithText("Add remote daemon").performScrollTo().performClick()
        compose.onNodeWithText("Connection name").assertIsDisplayed()
        compose.onNodeWithText("Daemon URL").assertIsDisplayed()
        compose.onNodeWithText("Daemon token", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertIsDisplayed()
    }

    @Test
    fun historyArrowReturnsToTheLatestMessage() {
        val activity = compose.activity
        val workspace = "/daemon/projects/${"parent-directory/".repeat(8)}active-worktree"
        val records = (1..30).map { index ->
            obj("id" to "history-$index", "role" to "assistant",
                "content" to listOf(obj("kind" to "text", "text" to "History message $index")))
        }
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "fixture-discussion", "workspace" to "/previous-worktree"),
            info = obj("workspace" to workspace), records = records)
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent {
                MaterialTheme(colorScheme = SosColors) {
                    DiscussionScreen(state, controller, command = { false }, onParent = {}, onSide = {}, onPickSkills = {},
                        onConnect = {}, onSessions = {}, incomingSkill = "", consumeSkill = {}, locate = null, consumeLocate = {})
                }
            }
        }
        val arrow = compose.onNodeWithContentDescription("Jump to latest messages")
        val path = compose.onNodeWithText(workspace)
        compose.onNodeWithText("History message 30").assertIsDisplayed()
        path.assertIsDisplayed()
        assertTrue(path.getUnclippedBoundsInRoot().top > compose.onNodeWithContentDescription("Send message").getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText("/previous-worktree").assertDoesNotExist()
        arrow.assertDoesNotExist()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToIndex(1)
        path.assertIsDisplayed().performClick()
        compose.onNodeWithText("Workspace path").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        arrow.assertIsDisplayed().performClick()
        compose.onNodeWithText("History message 30").assertIsDisplayed()
        arrow.assertDoesNotExist()
    }

    @Test
    fun opensReviewFromTheSelectedHunkAndReturnsToIt() {
        val activity = compose.activity
        val diff = obj("path" to "fixture.txt", "patch" to "@@ -0,0 +1 @@\n+one\n@@ -1,0 +3 @@\n+three", "after" to "one\ntwo\nthree\n")
        val step = obj("identity" to "step-1", "whole" to obj("complete" to true, "diffs" to listOf(diff)))
        val state = MobileState(Endpoints(), session = obj("id" to "fixture-implementation"),
            info = obj("implementation_execution" to true, "implementation_view" to true),
            implementation = obj("status" to "completed", "steps" to listOf(step), "plan" to obj("steps" to listOf(obj("title" to "Add fixture")))))
        compose.runOnIdle {
            val controller = ViewModelProvider(activity)[MobileViewModel::class.java].controller
            activity.setContent { MaterialTheme(colorScheme = SosColors) { ImplementationScreen(state, controller, {}, {}) } }
        }
        compose.onNodeWithText("Next hunk").performScrollTo().performClick()
        compose.onNodeWithText("Ask about this hunk").performScrollTo().performClick()
        compose.onNodeWithText("fixture.txt · hunk 2").assertIsDisplayed()
        compose.onNodeWithText("Back to changes").performClick()
        compose.onNodeWithText("Read-only step review").assertDoesNotExist()
        compose.onNodeWithText("Change 2 of 2 · Frozen evidence").performScrollTo().assertIsDisplayed()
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
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Full file").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Full file").assertIsDisplayed()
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
