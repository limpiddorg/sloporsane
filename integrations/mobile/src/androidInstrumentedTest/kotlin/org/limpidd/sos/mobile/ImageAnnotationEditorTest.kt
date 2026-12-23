package org.limpidd.sos.mobile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class ImageAnnotationEditorTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun damagedSourceCanOnlyBeCancelled() {
        val bytes = ByteArray(12)
        var cancelled = false
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    ImageAnnotationEditor(bytes, "map.png", ImageAnnotation(), { cancelled = true }) { _, _ ->
                        error("Invalid image was saved")
                    }
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Could not open this image for annotation.").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Save changes").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(true, cancelled) }
    }

    @Test
    fun drawUndoAndRetryExportOnTheOriginalPixels() {
        val source = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val bytes = ByteArrayOutputStream().also { source.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val saves = mutableListOf<Int>()
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme {
                    ImageAnnotationEditor(bytes, "map.png", null, {}) { _, png ->
                        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
                        assertEquals(source.width, bitmap.width)
                        assertEquals(source.height, bitmap.height)
                        assertEquals(Color.CYAN, bitmap.getPixel(0, 0))
                        saves += bitmap.getPixel(1200, 600)
                        "Draft full"
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Draw on map.png").fetchSemanticsNodes().isNotEmpty() }
        val image = compose.onNodeWithContentDescription("Draw on map.png")
        val undo = compose.onNodeWithContentDescription("Undo")
        val redo = compose.onNodeWithContentDescription("Redo")
        compose.onNodeWithContentDescription("Yellow").assertIsSelected()
        compose.onNodeWithContentDescription("Medium").assertIsSelected()
        undo.assertIsNotEnabled()
        redo.assertIsNotEnabled()
        image.performTouchInput { swipe(center * .5f, center * 1.5f) }
        compose.onNodeWithContentDescription("Red").performClick()
        compose.onNodeWithContentDescription("Thick").performClick()
        image.performTouchInput { click(center) }
        undo.performClick()
        redo.performClick()
        fun save(): Int {
            compose.onNodeWithText("Add to message").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Draft full").fetchSemanticsNodes().isNotEmpty() }
            return compose.runOnIdle { saves.last() }
        }
        assertEquals(0xFFFF565B.toInt(), save())
        undo.performClick()
        assertEquals(0xFFFFDD39.toInt(), save())
        undo.performClick()
        assertEquals(Color.CYAN, save())
        assertEquals(3, saves.size)
    }
}
