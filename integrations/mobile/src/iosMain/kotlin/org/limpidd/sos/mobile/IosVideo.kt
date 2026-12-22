@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.coroutines.*
import platform.Foundation.NSData
import platform.UIKit.UIView

interface IosVideoSink {
    fun receiveVideoChunk(data: NSData)
    fun endVideoRead(success: Boolean)
}

interface IosVideoTask {
    fun stop()
}

interface IosVideoPlayer : IosVideoTask {
    val preview: UIView
    val hasSpeedMenu: Boolean
    fun setSpeed(value: Float)
}

// AVFoundation can request the entire remainder of a movie, then cancel and seek
// before it arrives. Send each block as soon as the workspace reader returns it.
class IosVideoSource internal constructor(private val video: WorkspaceVideo, private val failed: (String) -> Unit) {
    val size = video.size
    val suffix = video.name.substringAfterLast('.').lowercase()
    private val scope = MainScope()
    private val reads = mutableMapOf<IosVideoSink, Job>()

    fun read(offset: Long, length: Long, sink: IosVideoSink) {
        reads[sink] = scope.launch(Dispatchers.Main) {
            try {
                var position = offset
                val end = offset + length
                while (position < end) {
                    val data = withContext(Dispatchers.Default) {
                        val bytes = video.read(position, minOf(128 * 1024L, end - position).toInt())
                        check(bytes.isNotEmpty())
                        position += bytes.size
                        bytes.nativeData()
                    }
                    sink.receiveVideoChunk(data)
                }
                sink.endVideoRead(true)
            } catch (error: Exception) {
                ensureActive()
                failed("Could not read the workspace video.")
                sink.endVideoRead(false)
            } finally {
                reads.remove(sink)
            }
        }
    }

    fun cancel(sink: IosVideoSink) { reads.remove(sink)?.cancel() }
    fun cannotPlay() {
        if (scope.isActive) failed("Cannot play this video. The file may be damaged or its format unsupported on this device.")
    }

    fun close() {
        scope.cancel()
        reads.keys.toList().forEach { it.endVideoRead(false) }
        reads.clear()
    }
}

@Composable
internal actual fun VideoPlayer(video: WorkspaceVideo, onError: (String) -> Unit) {
    val host = LocalIosHost.current
    val failed by rememberUpdatedState(onError)
    var playback by remember(video) { mutableStateOf<IosVideoPlayer?>(null) }
    DisposableEffect(video) {
        val player = host.videoPlayer(IosVideoSource(video) { failed(it) })
        playback = player
        onDispose { player.stop() }
    }
    playback?.let { player ->
        key(player) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                UIKitView(factory = { player.preview }, modifier = Modifier.fillMaxWidth().weight(1f),
                    properties = UIKitInteropProperties(isInteractive = true, isNativeAccessibilityEnabled = true))
                if (!player.hasSpeedMenu) {
                    val speeds = listOf(1f, 1.25f, 1.5f, 2f, 0.5f, 0.75f)
                    var index by remember { mutableIntStateOf(0) }
                    TextButton(onClick = {
                        index = (index + 1) % speeds.size
                        player.setSpeed(speeds[index])
                    }, modifier = Modifier.semantics { contentDescription = "Playback speed" }) { Text("${speeds[index]}×") }
                }
            }
        }
    }
}

class IosVideoPosterResult internal constructor() {
    internal val result = CompletableDeferred<VideoThumbnail>()
    fun finish(data: NSData?, durationMs: Long) {
        if (data == null || data.length == 0uL || durationMs <= 0L) {
            result.completeExceptionally(IllegalStateException("Preview unavailable."))
        } else {
            result.complete(VideoThumbnail(data.toByteArray(), durationMs))
        }
    }
}

@Composable
internal actual fun videoThumbnailLoader(): suspend (WorkspaceVideo) -> VideoThumbnail {
    val host = LocalIosHost.current
    return { video ->
        val poster = IosVideoPosterResult()
        val source = IosVideoSource(video) { poster.finish(null, 0) }
        val task = host.videoPoster(source, poster)
        try { poster.result.await() } finally { task.stop() }
    }
}
