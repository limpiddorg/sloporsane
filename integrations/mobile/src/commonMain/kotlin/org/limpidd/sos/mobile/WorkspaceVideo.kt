package org.limpidd.sos.mobile

import androidx.compose.runtime.Composable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class VideoThumbnail(val bytes: ByteArray, val durationMs: Long)
@Composable internal expect fun videoThumbnailLoader(): suspend (WorkspaceVideo) -> VideoThumbnail
@Composable internal expect fun VideoPlayer(video: WorkspaceVideo, onError: (String) -> Unit)

// Native decoders seek independently of the UI. Keep the header and one recent block,
// including when an MP4 needs metadata from the end before it can show the first frame.
internal class WorkspaceVideo private constructor(
    val name: String, val mime: String, private val first: WorkspaceChunk,
    private val thumbnail: Boolean, private val fetch: suspend (Int) -> Record,
) {
    val size = first.size
    private val lock = Mutex()
    private var recent = first.bytes
    private var start = 0
    private var requests = 1

    companion object {
        suspend fun open(path: String, thumbnail: Boolean = false, fetch: suspend (Int) -> Record): WorkspaceVideo {
            val mime = videoTypes.getValue(path.substringAfterLast('.').lowercase())
            val first = fetch(0).workspaceChunk(0)
            require(first.size > 0) { "Empty video file." }
            return WorkspaceVideo(path.substringAfterLast('/'), mime, first, thumbnail, fetch)
        }
    }

    suspend fun read(offset: Long, length: Int): ByteArray = lock.withLock {
        currentCoroutineContext().ensureActive()
        require(offset >= 0 && length >= 0) { "Invalid video range." }
        if (offset >= size || length == 0) return@withLock byteArrayOf()
        val position = offset.toInt()
        if (position < first.bytes.size) {
            return@withLock first.bytes.copyOfRange(position, position + minOf(length, first.bytes.size - position))
        }
        if (position !in start until start + recent.size) {
            check(!thumbnail || ++requests <= 3) { "Preview unavailable." }
            recent = fetch(position).workspaceChunk(position, first.stamp).bytes
            start = position
        }
        val index = position - start
        recent.copyOfRange(index, index + minOf(length, recent.size - index))
    }

    // Only the explicit Download action needs a complete file for the native exporter.
    suspend fun download() = loadWorkspaceFile(first, fetch)
}
