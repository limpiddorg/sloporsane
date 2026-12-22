package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.io.encoding.Base64
import kotlin.math.roundToLong

internal val LocalConversationVideos = staticCompositionLocalOf<ConversationWorkspace?> { null }

// Only use the live workspace controls produced by the Markdown renderer, never raw URLs.
internal fun AnnotatedString.videoLinks() = getLinkAnnotations(0, length).filter {
    (it.item as? LinkAnnotation.Clickable)?.tag?.isVideoPath() == true
}.sortedBy { it.start }

internal fun videoDuration(durationMs: Long): String {
    val seconds = (durationMs / 1000.0).roundToLong().coerceAtLeast(1)
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
internal fun ConversationVideo(files: ConversationWorkspace, link: LinkAnnotation.Clickable, label: String) {
    val path = link.tag
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    var visible by remember { mutableStateOf(false) }
    Column(Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(vertical = 4.dp).clip(CompactShape).background(Ink)
        .border(1.dp, Sky.copy(alpha = .16f), CompactShape)
        .clickable(role = Role.Button, onClickLabel = "Play video") { link.linkInteractionListener?.onClick(link) }
        .padding(4.dp)) {
        // A single lazy row can contain a long answer. Check each poster's clipped bounds separately.
        Box(Modifier.fillMaxWidth().height(164.dp).onGloballyPositioned { visible = !it.boundsInWindow().isEmpty },
            contentAlignment = Alignment.Center) {
            if (visible && lifecycle.isAtLeast(Lifecycle.State.RESUMED)) key(files, path) {
                val thumbnail = remember { LoadState<VideoThumbnail>() }
                val videoThumbnail = videoThumbnailLoader()
                LaunchedEffect(Unit) {
                    thumbnail.run {
                        files.slots.withPermit {
                            withTimeoutOrNull(8_000) { videoThumbnail(files.video(path, thumbnail = true)) }
                                ?: error("Preview unavailable.")
                        }
                    }
                }
                thumbnail.value?.let { frame ->
                    val asset = remember(frame) {
                        ImageAsset("Video preview.jpg", "image/jpeg", Base64.encode(frame.bytes), frame.bytes.size)
                    }
                    attachmentPreview(asset)?.let { Image(it, null, Modifier.fillMaxSize()) }
                    if (frame.durationMs > 0) Text(videoDuration(frame.durationMs), Modifier.align(Alignment.BottomEnd)
                        .background(Ink, CompactShape).padding(horizontal = 6.dp, vertical = 2.dp),
                        color = Color.White, style = MaterialTheme.typography.labelLarge)
                }
                if (thumbnail.error.isNotEmpty()) Text("Preview unavailable", Modifier.align(Alignment.BottomCenter),
                    color = Sky, style = MaterialTheme.typography.labelSmall)
            }
            Canvas(Modifier.size(44.dp)) {
                drawCircle(Color.Black.copy(alpha = .65f))
                drawPath(Path().apply {
                    moveTo(size.width * .37f, size.height * .25f)
                    lineTo(size.width * .76f, size.height * .5f)
                    lineTo(size.width * .37f, size.height * .75f)
                    close()
                }, Color.White)
            }
        }
        Text(label.ifBlank { path.substringAfterLast('/') }, Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            color = Sky, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
