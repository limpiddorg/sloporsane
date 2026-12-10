package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WorkspaceWavesTest {
    @Test
    fun crestsAndInkEvolveOnAFixedGrid() {
        val grid = WaveGrid(393f, 160f, WaveGlyphs.indices.toList())
        fun frame(time: Double) = buildMap {
            grid.render(time) { column, row, glyph, tone, fill, fade ->
                assertTrue(column in 0..39 && row in 1..9)
                assertTrue(glyph in WaveGlyphs.indices && tone in 0..3)
                assertTrue(fill in 0f..0.5f && fade in 0f..1f)
                if (fill == 0f) assertTrue(WaveGlyphs[glyph] !in "=_-")
                put(column to row, glyph to tone)
            }
        }
        val opening = frame(8.0)
        assertTrue(opening.isNotEmpty())
        assertEquals(opening, frame(8.0))
        val next = frame(9.0)
        assertNotEquals(opening.keys, next.keys)
        assertTrue(opening.keys.intersect(next.keys).any { opening[it] != next[it] })
    }
}
