package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WorkspaceWavesTest {
    @Test
    fun repaintingOnlyChangedCellsMatchesFullFramesIncludingRetreatingCrests() {
        val order = WaveGlyphs.indices.toList()
        val full = WaveGrid(452f, 220f, order)
        val buffers = List(2) { WaveGrid(452f, 220f, order) }
        data class Cell(val glyph: Int, val tone: Int, val fill: Float, val fade: Float)
        val frames = List(2) { mutableMapOf<Pair<Int, Int>, Cell>() }
        var clears = 0
        var changes = 0
        var total = 0
        repeat(100) { step ->
            val time = 8.0 + step * 0.1
            val expected = buildMap {
                full.render(time) { x, y, glyph, tone, fill, fade -> put(x to y, Cell(glyph, tone, fill, fade)) }
            }
            total += expected.size
            val incremental = buffers[step % 2]
            val actual = frames[step % 2]
            incremental.render(time, changesOnly = true) { x, y, glyph, tone, fill, fade ->
                changes++
                if (fade == 0f) {
                    actual.remove(x to y)
                    clears++
                } else actual[x to y] = Cell(glyph, tone, fill, fade)
            }
            assertEquals(expected, actual)
            val stamped = buildMap {
                incremental.forEachVisible { x, y, glyph, tone, fill, fade -> put(x to y, Cell(glyph, tone, fill, fade)) }
            }
            assertEquals(expected, stamped)
        }
        assertTrue(clears > 0)
        assertTrue(changes < total / 2)
    }

    @Test
    fun crestsAndInkEvolveOnAFixedGrid() {
        val grid = WaveGrid(393f, 160f, WaveGlyphs.indices.toList())
        fun frame(time: Double) = buildMap {
            grid.render(time) { column, row, glyph, tone, fill, fade ->
                assertTrue(column in 0..39 && row in 0..9)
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
