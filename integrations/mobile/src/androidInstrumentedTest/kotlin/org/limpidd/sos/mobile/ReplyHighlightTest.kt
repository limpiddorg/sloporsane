package org.limpidd.sos.mobile

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReplyHighlightTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun visibleReplyMovesAndClearsWithoutInput() = checkFrames(reduced = false, offscreen = false)
    @Test fun reducedMotionWaitsForVisibilityThenFades() = checkFrames(reduced = true, offscreen = true)

    private fun checkFrames(reduced: Boolean, offscreen: Boolean) {
        val row = MessageRow("reply", "Done", obj("role" to "assistant", "id" to "a"))
        val reply = mutableStateOf<UnseenReply?>(null)
        val remount = mutableStateOf(false)
        val scroll = ScrollState(0)
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    CompositionLocalProvider(LocalReducedMotion provides reduced) {
                        Column(Modifier.padding(top = 56.dp).width(240.dp).height(160.dp).verticalScroll(scroll)) {
                            // Keep the body composed even outside the viewport.
                            if (offscreen) Spacer(Modifier.height(240.dp))
                            Box(Modifier.testTag("reply").background(Ink)) {
                                key(remount.value) { MessageCard(row, highlight = reply.value) }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val body = compose.onNodeWithTag("reply")
        fun frame(ms: Long): Bitmap {
            compose.mainClock.advanceTimeBy(ms)
            return body.captureToImage().asAndroidBitmap()
        }
        // Average a strip clear of the text so a passing crest can't mask the fade.
        fun blue(image: Bitmap) = (image.width / 2 until image.width step 4).map {
            Color.blue(image.getPixel(it, image.height - 2))
        }.average()
        val normal = if (offscreen) null else frame(64)
        compose.runOnIdle { reply.value = UnseenReply("s", "a") }
        compose.mainClock.advanceTimeBy(64)
        compose.waitForIdle()
        if (offscreen) {
            compose.mainClock.advanceTimeBy(3200)
            body.assertIsNotDisplayed()
            compose.runOnIdle { scroll.dispatchRawDelta(scroll.maxValue.toFloat()) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val early = frame(240)
        val later = frame(900)
        assertEquals(reduced, early.sameAs(later))
        val fading = frame(1350)
        val cleared = frame(800)
        assertTrue(blue(later) > blue(fading) && blue(fading) > blue(cleared))
        if (normal != null) assertTrue(normal.sameAs(cleared))
        compose.runOnIdle { remount.value = true }
        assertTrue(cleared.sameAs(frame(350)))
        compose.runOnIdle { reply.value = null }
        assertTrue(cleared.sameAs(frame(100)))
    }
}
