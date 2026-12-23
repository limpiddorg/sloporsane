package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val pencilColors = mapOf(
    "Red" to Color(0xFFFF565B), "Yellow" to Color(0xFFFFDD39), "Green" to Color(0xFF2CE595),
    "Blue" to Color(0xFF4CA3FF), "Purple" to Color(0xFFB087FF), "White" to Color.White, "Black" to Color(0xFF07090C),
)
private val pencilWidths = mapOf("Thin" to 2.dp, "Medium" to 4.5.dp, "Thick" to 7.5.dp)

private class AnnotationPen {
    var color by mutableStateOf(pencilColors.getValue("Yellow"))
    var width by mutableStateOf(pencilWidths.getValue("Medium"))
    var active by mutableStateOf<AnnotationStroke?>(null)
}

@Composable
internal fun ImageAnnotationEditor(source: ByteArray, filename: String, previous: ImageAnnotation?,
                                  onCancel: () -> Unit, onSave: (ImageAnnotation, ByteArray) -> String?) {
    key(source, previous) {
        val scope = rememberCoroutineScope()
        fun cancel() {
            // Stop any pending export before returning to the draft, even if it finishes this frame.
            scope.cancel()
            onCancel()
        }
        Dialog(::cancel, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
            val save by rememberUpdatedState(onSave)
            val decode = annotationDecoder()
            var preview by remember { mutableStateOf<ImageBitmap?>(null) }
            var error by remember { mutableStateOf<String?>(null) }
            var saving by remember { mutableStateOf(false) }
            val history = remember { AnnotationHistory(previous) }
            val pen = remember { AnnotationPen() }
            val editable = preview != null && !saving && pen.active == null
            LaunchedEffect(Unit) {
                preview = withContext(Dispatchers.Default) {
                    runCatching { if (source.isRasterImage()) decode(source, 2048) else null }.getOrNull()
                }
                if (preview == null) error = "Could not open this image for annotation."
            }
            fun apply() {
                if (saving || pen.active != null) return
                saving = true
                error = null
                val image = history.image
                scope.launch {
                    val png = withContext(Dispatchers.Default) {
                        runCatching { image.flatten(checkNotNull(decode(source, 16_384))) }.getOrNull()
                    }
                    error = when {
                        png == null || png.isEmpty() -> "Could not save this image as PNG."
                        png.size > ImageLimit -> "The annotated PNG exceeds 5 MiB. Try a smaller image."
                        else -> save(image, png)
                    }
                    saving = false
                }
            }
            Surface(Modifier.fillMaxSize(), color = Slate) {
                Column(Modifier.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("Annotate", Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = ::cancel) { Text("Cancel") }
                        Button(onClick = ::apply, enabled = editable, shape = CompactShape,
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = SaneModeColor, contentColor = Ink)) {
                            if (saving) Progress("Saving annotation") else ChatIcon.Check.Draw(LocalContentColor.current)
                            Spacer(Modifier.width(6.dp))
                            Text(if (previous == null) "Add to message" else "Save changes")
                        }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f).background(Ink), contentAlignment = Alignment.Center) {
                        val bitmap = preview
                        if (bitmap != null) AnnotationCanvas(bitmap, filename, history, pen, saving)
                        else if (error == null) Progress("Opening image")
                    }
                    error?.let { message ->
                        Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) { Failure(message) }
                    }
                    AnnotationTools(pen, history, editable)
                }
            }
        }
    }
}

@Composable
private fun AnnotationCanvas(bitmap: ImageBitmap, filename: String, history: AnnotationHistory, pen: AnnotationPen, saving: Boolean) {
    Canvas(Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height).clipToBounds()
        .semantics { contentDescription = "Draw on $filename" }
        .pointerInput(pen, saving) {
            if (saving) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val extent = size
                val points = mutableStateListOf(extent.annotationPoint(down.position))
                val stroke = AnnotationStroke(pen.color, pen.width.toPx() / extent.width, points)
                pen.active = stroke
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed || size != extent) break
                        change.consume()
                        val point = extent.annotationPoint(change.position)
                        if (point != points.last()) points += point
                        if (!change.pressed) break
                    }
                    history.add(stroke.copy(points = points.toList()))
                } finally {
                    pen.active = null
                }
            }
        }) {
        drawImage(bitmap, dstSize = IntSize(size.width.toInt(), size.height.toInt()))
        history.image.strokes.forEach { drawAnnotationStroke(it) }
        pen.active?.let { drawAnnotationStroke(it) }
    }
}

@Composable
private fun AnnotationTools(pen: AnnotationPen, history: AnnotationHistory, editable: Boolean) {
    Row(Modifier.widthIn(max = 336.dp).fillMaxWidth().padding(top = 6.dp).selectableGroup()) {
        for ((name, value) in pencilColors) {
            val selected = pen.color == value
            Canvas(Modifier.weight(1f).height(48.dp).clip(CircleShape)
                .selectable(selected, enabled = editable, role = Role.RadioButton) { pen.color = value }
                .semantics { contentDescription = name }) {
                drawCircle(value, 12.dp.toPx())
                drawCircle(Color.White.copy(alpha = .2f), 12.dp.toPx(), style = Stroke(1.dp.toPx()))
                if (selected) drawCircle(Color.White, 16.dp.toPx(), style = Stroke(2.dp.toPx()))
            }
        }
    }
    Row(Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).background(Control, CompactShape).semantics { contentDescription = "Pencil" },
            contentAlignment = Alignment.Center) { ChatIcon.Pencil.Draw(SosColors.onSurface, Modifier.size(20.dp)) }
        Spacer(Modifier.width(8.dp))
        Row(Modifier.selectableGroup()) {
            for ((name, value) in pencilWidths) {
                val selected = pen.width == value
                Canvas(Modifier.size(48.dp).clip(CircleShape)
                    .selectable(selected, enabled = editable, role = Role.RadioButton) { pen.width = value }
                    .semantics { contentDescription = name }) {
                    if (selected) drawCircle(SelectedSurface, 20.dp.toPx())
                    drawCircle(SosColors.onSurface, value.toPx())
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        IconButton(history::undo, Modifier.semantics { contentDescription = "Undo" }, editable && history.canUndo) {
            ChatIcon.Undo.Draw(LocalContentColor.current, Modifier.size(21.dp))
        }
        IconButton(history::redo, Modifier.semantics { contentDescription = "Redo" }, editable && history.canRedo) {
            ChatIcon.Redo.Draw(LocalContentColor.current, Modifier.size(21.dp))
        }
    }
}
