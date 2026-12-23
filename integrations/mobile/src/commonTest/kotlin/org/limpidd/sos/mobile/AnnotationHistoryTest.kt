package org.limpidd.sos.mobile

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnnotationHistoryTest {
    @Test
    fun positionsStayRelativeToTheFittedImageAfterResize() {
        val expected = Offset(.25f, .75f)
        assertEquals(expected, IntSize(900, 600).annotationPoint(Offset(225f, 450f)))
        assertEquals(expected, IntSize(300, 200).annotationPoint(Offset(75f, 150f)))
    }

    @Test
    fun editingDoesNotMutateThePreviousSaveAndBranchingDropsRedo() {
        val dot = AnnotationStroke(Color.Yellow, .02f, listOf(Offset(.5f, .5f)))
        val line = AnnotationStroke(Color.Red, .04f, listOf(Offset.Zero, Offset(1f, 1f)))
        val initial = AnnotationHistory(null)
        assertFalse(initial.canUndo)
        initial.add(dot)
        initial.add(line)
        val saved = initial.image
        val edit = AnnotationHistory(saved)
        edit.undo()
        assertEquals(listOf(dot), edit.image.strokes)
        assertTrue(edit.canRedo)
        edit.undo()
        assertFalse(edit.canUndo)
        edit.redo()
        edit.redo()
        assertEquals(saved, edit.image)
        edit.undo()
        edit.add(dot)
        assertFalse(edit.canRedo)
        edit.redo()
        assertEquals(listOf(dot, dot), edit.image.strokes)
        assertEquals(listOf(dot, line), saved.strokes)
    }
}
