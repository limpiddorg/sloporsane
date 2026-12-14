package org.limpidd.sos.mobile

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class WorkspaceWavesRenderingTest {
    @Test
    fun nativeMeshMatchesIndividualGlyphsAtFractionalDensity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val density = 450f / 160f
        val measurer = TextMeasurer(createFontFamilyResolver(context), Density(density, 1.3f), LayoutDirection.Ltr)
        val atlas = createWaveAtlas(measurer, density)
        assertEquals(IntSize(28, 47), atlas.glyphSize)

        val extent = IntSize(450, 450)
        val mesh = WaveRenderer(extent, atlas, useMesh = true)
        fun pixels(renderer: WaveRenderer, time: Double): IntArray {
            val image = ImageBitmap(extent.width, extent.height)
            renderer.update(time)
            renderer.draw(Canvas(image))
            return IntArray(image.width * image.height).also { image.readPixels(it) }
        }

        for (time in listOf(8.0, 10.6, 13.2)) {
            val actual = pixels(mesh, time)
            val expected = pixels(WaveRenderer(extent, atlas, useMesh = false), time)
            // Water alone never exceeds 14% opacity. Compare coverage rather than
            // unpremultiplied RGB, which is sensitive to rounding near transparency.
            assertTrue(actual.any { it ushr 24 > 60 })
            val delta = actual.indices.maxOf { abs((actual[it] ushr 24) - (expected[it] ushr 24)) }
            assertTrue("Maximum alpha difference at $time: $delta", delta <= 2)
        }
    }
}
