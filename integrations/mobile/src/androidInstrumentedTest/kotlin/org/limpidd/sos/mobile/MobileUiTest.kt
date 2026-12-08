package org.limpidd.sos.mobile

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
    fun opensTheNativeConnectionForm() {
        compose.onNodeWithText("Connect a daemon").performClick()
        compose.onNodeWithText("Add remote daemon").performClick()
        compose.onNodeWithText("Connection name").assertIsDisplayed()
        compose.onNodeWithText("Daemon token").assertIsDisplayed()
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
