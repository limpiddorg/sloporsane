package org.limpidd.sos.mobile

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.MediaDataSourceAdapter
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.IOException

private const val VideoError = "Cannot play this video. The file may be damaged or its format unsupported on this device."

// Both decoders request bytes synchronously on worker threads. A seek interrupts
// Media3's loader; closing the preview cancels even a read waiting on the daemon.
internal class VideoDataSource(private val video: WorkspaceVideo, parent: Job? = null) : MediaDataSource() {
    private val reads = SupervisorJob(parent)
    override fun getSize() = video.size
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position >= video.size) return -1
        val bytes = try {
            runBlocking(reads) { video.read(position, size) }
        } catch (e: Exception) { throw IOException("Could not read the workspace video.", e) }
        bytes.copyInto(buffer, offset)
        return bytes.size
    }
    override fun close() = reads.cancel()
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal actual fun VideoPlayer(video: WorkspaceVideo, onError: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val reportError by rememberUpdatedState(onError)
    var playback by remember(video) { mutableStateOf<ExoPlayer?>(null) }
    DisposableEffect(video) {
        // Never pass a path or remote URL to the decoder, even when it reopens after seeking.
        val data = VideoDataSource(video)
        val source = ProgressiveMediaSource.Factory { MediaDataSourceAdapter(data, true) }
            .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
            })
            .createMediaSource(MediaItem.fromUri("workspace:video"))
        val player = ExoPlayer.Builder(context)
            .setLoadControl(DefaultLoadControl.Builder().setTargetBufferBytes(4 * 1024 * 1024)
                .setBufferDurationsMs(5_000, 15_000, 1_000, 2_000).build())
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekForwardIncrementMs(10_000)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(failure: PlaybackException) {
                reportError(if (failure.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED) {
                    "Could not read the workspace video."
                } else VideoError)
            }

            override fun onPlaybackStateChanged(state: Int) {
                // Unsupported video tracks may otherwise silently produce audio only.
                if (state == Player.STATE_READY && !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                    player.pause()
                    reportError(VideoError)
                }
            }
        })
        player.setMediaSource(source)
        player.prepare()
        playback = player
        onDispose {
            data.close()
            player.release()
        }
    }
    playback?.let { player ->
        LaunchedEffect(lifecycle) { if (!lifecycle.isAtLeast(Lifecycle.State.STARTED)) player.pause() }
        key(player) { VideoControls(player) }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun VideoControls(playback: ExoPlayer) {
    var fullscreen by remember { mutableStateOf(false) }
    var volume by remember { mutableFloatStateOf(1f) }
    var muted by remember { mutableStateOf(false) }
    LaunchedEffect(muted, volume) { playback.volume = if (muted) 0f else volume }

    val content = @Composable {
        Column(Modifier.fillMaxSize()) {
            // Media3 owns scrubbing, play/pause, skip and playback speed (Settings).
            AndroidView(modifier = Modifier.fillMaxWidth().weight(1f).background(Color.Black), factory = { context ->
                PlayerView(context).apply {
                    setEnableComposeSurfaceSyncWorkaround(true)
                    setShowPreviousButton(false)
                    setShowNextButton(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    setFullscreenButtonClickListener { fullscreen = it }
                    setFullscreenButtonState(fullscreen)
                    player = playback
                }
            }, onRelease = { it.player = null })
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { muted = !muted }) { Text(if (muted) "Unmute" else "Mute") }
                Slider(if (muted) 0f else volume, { volume = it; muted = false },
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Video volume" })
            }
        }
    }
    if (fullscreen) {
        Dialog({ fullscreen = false }, DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize(), color = Color.Black) { Box(Modifier.safeDrawingPadding()) { content() } }
        }
    } else content()
}

@Composable
internal actual fun videoThumbnailLoader(): suspend (WorkspaceVideo) -> VideoThumbnail = ::videoThumbnail

internal suspend fun videoThumbnail(video: WorkspaceVideo): VideoThumbnail = withContext(Dispatchers.IO) {
    VideoDataSource(video, coroutineContext.job).use { source ->
        val frames = MediaMetadataRetriever()
        try {
            frames.setDataSource(source)
            val duration = frames.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = if (Build.VERSION.SDK_INT >= 27) {
                frames.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320)
            } else {
                // API 26 can only decode the original size. Prefer the fallback over an unbounded allocation.
                val width = frames.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = frames.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                require(width in 1..1920 && height in 1..1920)
                frames.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { original ->
                    val scale = 320f / maxOf(original.width, original.height)
                    if (scale >= 1f) original else try {
                        Bitmap.createScaledBitmap(original, (original.width * scale).toInt().coerceAtLeast(1),
                            (original.height * scale).toInt().coerceAtLeast(1), true)
                    } finally { original.recycle() }
                }
            }
            checkNotNull(frame) { "Could not load thumbnail." }
            val output = ByteArrayOutputStream()
            try { check(frame.compress(Bitmap.CompressFormat.JPEG, 80, output)) } finally { frame.recycle() }
            VideoThumbnail(output.toByteArray(), duration)
        } finally { frames.release() }
    }
}
