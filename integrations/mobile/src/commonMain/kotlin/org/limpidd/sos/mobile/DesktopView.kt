package org.limpidd.sos.mobile

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.io.encoding.Base64
import kotlin.math.sin

internal data class DesktopTarget(val endpoint: String, val session: String, val workspace: String,
                                  val reader: Pair<String, String>?)

internal fun MobileState.desktopTarget(reader: Pair<String, String>?, history: List<Record> = records): DesktopTarget? {
    if (!sessionReady || sessionId.isBlank() || restoring || connecting || !latest || archive || session.flag("frozen") ||
        info["desktop_view"] != JsonPrimitive(true)) return null
    if (reader != null) {
        // A later follow-up can reuse a child ID. Only the current parent turn can be live.
        val summary = history.lastOrNull {
            "subsessions" in it || it.str("role") == "user" && !it.str("id").startsWith("steer_")
        }?.obj("subsessions") ?: return null
        if (reader.first.isBlank() || reader.second.isBlank() || summary.str("turn") != reader.first ||
            summary.items("items").none { it.str("id") == reader.second }) return null
    }
    return DesktopTarget(endpoint, sessionId, info.str("workspace"), reader)
}

internal suspend fun MobileController.desktopView(target: DesktopTarget, desktopId: String?): Record? {
    fun current() = viewing(ReplyTarget(target.endpoint, target.session)) && state.value.desktopTarget(target.reader) == target
    if (!current()) return null
    val fields = mutableListOf("sessionId" to target.session)
    target.reader?.let { (turn, child) -> fields += "anchor" to turn; fields += "groupId" to child }
    if (desktopId != null) fields += "desktopId" to desktopId
    val reply = ask("desktop.view", "action" to if (desktopId == null) "status" else "frame", *fields.toTypedArray())
    if (!current() || reply.kind != "desktop.view" || reply["active"] != JsonPrimitive(true) ||
        fields.any { (key, value) -> reply[key] != JsonPrimitive(value) } ||
        (target.reader == null && ("anchor" in reply || "groupId" in reply)) ||
        (reply["desktopId"] as? JsonPrimitive)?.isString != true || reply.str("desktopId").isBlank()) return null
    return reply
}

@OptIn(org.jetbrains.compose.resources.ExperimentalResourceApi::class)
private suspend fun decodeFrame(reply: Record): ImageBitmap = withContext(Dispatchers.Default) {
    val bytes = Base64.decode(reply.str("data"))
    require(bytes.size >= 24 && bytes[0] == 0x89.toByte() && bytes.decodeToString(1, 4) == "PNG")
    // Bound the actual PNG dimensions before allocating the bitmap.
    fun dimension(start: Int) = (start until start + 4).fold(0) { n, i -> n * 256 + (bytes[i].toInt() and 255) }
    val width = dimension(16)
    val height = dimension(20)
    require(width in 1..1920 && height in 1..1200 && reply["width"] == JsonPrimitive(width) && reply["height"] == JsonPrimitive(height))
    bytes.decodeToImageBitmap()
}

// Owned by one screen, never a message, history page, draft or saved application state.
internal class DesktopViewer {
    private var id by mutableStateOf<String?>(null)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    val active get() = id != null
    var expanded by mutableStateOf(false)
        private set
    var fullScreen by mutableStateOf(false)
    var frame by mutableStateOf<ImageBitmap?>(null)
        private set
    val hasFrame by derivedStateOf { frame != null }
    val rowCount get() = if (hasFrame) 2 else 1

    fun toggle() {
        expanded = !expanded
        frame = null
        fullScreen = false
        changes.trySend(Unit)
    }

    private fun clear() {
        id = null
        expanded = false
        frame = null
        fullScreen = false
    }

    suspend fun watch(controller: MobileController, target: DesktopTarget) {
        try {
            while (currentCoroutineContext().isActive) {
                val requested = id.takeIf { expanded }
                try {
                    val reply = withTimeoutOrNull(5_000) { controller.desktopView(target, requested) }
                    if (changes.tryReceive().isSuccess) continue
                    val image = if (reply != null && requested != null) decodeFrame(reply) else null
                    // Never overlap reads, including a fast collapse/reopen while decoding.
                    if (changes.tryReceive().isSuccess) continue
                    if (reply == null) clear() else {
                        id = reply.str("desktopId")
                        frame = image
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { clear() }
                withTimeoutOrNull(if (expanded) 250L else 1_500L) { changes.receive() }
            }
        } finally { clear() }
    }
}

@Composable
internal fun rememberDesktop(controller: MobileController, target: DesktopTarget?): DesktopViewer? {
    if (target == null) return null
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (!lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return null
    val viewer = remember(controller, target) { DesktopViewer() }
    LaunchedEffect(viewer) { viewer.watch(controller, target) }
    if (!viewer.active) return null
    if (viewer.fullScreen) FullScreenDesktop(viewer)
    return viewer
}

internal fun LazyListScope.desktopRows(viewer: DesktopViewer, mode: String, modifier: Modifier = Modifier) {
    item(key = "desktop:view") {
        Box(modifier) {
            TimelineHeader(mode, active = false, viewer.expanded, Sand, viewer::toggle) {
                Spyglass()
                Text("Desktop is open", Modifier.weight(1f), color = Sand, style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold)
                if (viewer.expanded) {
                    Muted("View only")
                    IconButton({ viewer.fullScreen = true }, Modifier.semantics { contentDescription = "Full screen" }) {
                        ChatIcon.FullScreen.Draw(Sand)
                    }
                }
            }
        }
    }
    if (viewer.hasFrame) item(key = "desktop:frame") {
        viewer.frame?.let { image ->
            Image(image, "Live desktop", Modifier.fillMaxWidth().aspectRatio(image.width.toFloat() / image.height),
                contentScale = ContentScale.Fit)
        }
    }
}

@Composable
private fun Spyglass() {
    val phase = if (LocalReducedMotion.current) null else rememberInfiniteTransition().animateFloat(
        0f, 1f, infiniteRepeatable(tween(4200, easing = LinearEasing)))
    Canvas(Modifier.size(21.dp)) {
        val t = phase?.value ?: 0f
        scale(size.width / 24f, pivot = Offset.Zero) {
            rotate(-33f + 4f * sin(t * 6.283f), Offset(5f, 16f)) {
                fun tube(left: Float, width: Float, height: Float) = drawRect(Sand, Offset(left, 16f - height / 2), Size(width, height))
                tube(0f, 1.8f, 5f)
                tube(1.8f, 4f, 3f)
                tube(7f, 5f, 5f)
                tube(13.2f, 6f, 7f)
                tube(20.4f, 2.2f, 10f)
                val glint = (1f - kotlin.math.abs(t - .75f) * 10f).coerceAtLeast(0f)
                val lens = Offset(23.5f, 13f)
                val ray = Offset(2.6f, 0f) * glint
                drawLine(Sand, lens - ray, lens + ray, 1.3f, StrokeCap.Round, alpha = glint)
                drawLine(Sand, lens - Offset(0f, ray.x), lens + Offset(0f, ray.x), 1.3f, StrokeCap.Round, alpha = glint)
            }
        }
    }
}

@Composable
private fun FullScreenDesktop(viewer: DesktopViewer) {
    val close = { viewer.fullScreen = false }
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                Muted("View only")
                IconButton(close, Modifier.semantics { contentDescription = "Exit full screen" }) { ChatIcon.Close.Draw(Sand) }
            }
            val image = viewer.frame ?: return@Column
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                val width = constraints.maxWidth.toFloat()
                val height = constraints.maxHeight.toFloat()
                val fit = minOf(width / image.width, height / image.height)
                var zoom by remember(constraints) { mutableFloatStateOf(1f) }
                var pan by remember(constraints) { mutableStateOf(Offset.Zero) }
                Image(image, "Live desktop", Modifier.fillMaxSize().pointerInput(constraints, image.width, image.height) {
                    detectTransformGestures { center, delta, scale, _ ->
                        val next = (zoom * scale).coerceIn(1f, 10f)
                        val focus = center - Offset(width / 2, height / 2)
                        val moved = focus + (pan - focus) * (next / zoom) + delta
                        val x = (image.width * fit * next - width).coerceAtLeast(0f) / 2
                        val y = (image.height * fit * next - height).coerceAtLeast(0f) / 2
                        pan = Offset(moved.x.coerceIn(-x, x), moved.y.coerceIn(-y, y))
                        zoom = next
                    }
                }.graphicsLayer {
                    scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y
                }, contentScale = ContentScale.Fit)
            }
        }
    }
}
