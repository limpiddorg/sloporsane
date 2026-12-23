package org.limpidd.sos.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection

// Positions and pen width are fractions of the fitted image, never of the surrounding stage.
internal data class AnnotationStroke(val color: Color, val width: Float, val points: List<Offset>)
internal data class ImageAnnotation(val strokes: List<AnnotationStroke> = emptyList())

internal fun IntSize.annotationPoint(position: Offset) = Offset(position.x / width, position.y / height)

internal class AnnotationHistory(previous: ImageAnnotation?) {
    var image by mutableStateOf(previous ?: ImageAnnotation())
        private set
    private var undone by mutableStateOf(emptyList<AnnotationStroke>())
    val canUndo get() = image.strokes.isNotEmpty()
    val canRedo get() = undone.isNotEmpty()

    fun add(stroke: AnnotationStroke) {
        image = ImageAnnotation(image.strokes + stroke)
        undone = emptyList()
    }

    fun undo() {
        if (!canUndo) return
        undone += image.strokes.last()
        image = ImageAnnotation(image.strokes.dropLast(1))
    }

    fun redo() {
        if (!canRedo) return
        image = ImageAnnotation(image.strokes + undone.last())
        undone = undone.dropLast(1)
    }
}

internal fun DrawScope.drawAnnotationStroke(stroke: AnnotationStroke) {
    val width = stroke.width * size.width
    val first = stroke.points.first()
    if (stroke.points.size == 1) {
        drawCircle(stroke.color, width / 2, Offset(first.x * size.width, first.y * size.height))
        return
    }
    val path = Path()
    path.moveTo(first.x * size.width, first.y * size.height)
    for (i in 1 until stroke.points.size) {
        val point = stroke.points[i]
        path.lineTo(point.x * size.width, point.y * size.height)
    }
    drawPath(path, stroke.color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

// Decode a bounded preview, then a fresh, writable full-size image only when saving.
@Composable internal expect fun annotationDecoder(): (ByteArray, Int) -> ImageBitmap?
internal expect fun ImageBitmap.annotationPng(): ByteArray

internal fun ImageAnnotation.flatten(bitmap: ImageBitmap): ByteArray {
    val size = Size(bitmap.width.toFloat(), bitmap.height.toFloat())
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), size) {
        strokes.forEach { drawAnnotationStroke(it) }
    }
    return bitmap.annotationPng()
}
