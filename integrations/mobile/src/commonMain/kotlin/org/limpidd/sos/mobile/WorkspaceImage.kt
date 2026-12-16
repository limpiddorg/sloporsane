package org.limpidd.sos.mobile

import androidx.compose.runtime.Composable
import io.ktor.http.decodeURLPart
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Composable
internal expect fun workspaceImageViewer(controller: MobileController, sessionId: String): ((String) -> Unit)?

internal val imageTypes = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
    "webp" to "image/webp", "gif" to "image/gif", "svg" to "image/svg+xml", "avif" to "image/avif")

internal fun workspaceImagePath(target: String): String? {
    val path = runCatching { target.decodeURLPart() }.getOrNull()?.replaceFirst(Regex("^(?:\\./)+"), "") ?: return null
    if (path.any { it.isISOControl() || it in "\\:?#" } || path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return path.takeIf { it.substringAfterLast('.', "").lowercase() in imageTypes }
}

@OptIn(ExperimentalEncodingApi::class)
internal suspend fun loadWorkspaceImage(read: suspend (Int) -> Record): ByteArray {
    var offset = 0
    var bytes: ByteArray? = null
    var identity: List<String>? = null
    while (true) {
        val chunk = read(offset)
        require(chunk.kind == "workspace.file_chunk") { "Unexpected workspace response." }
        val size = chunk.long("size") ?: error("Missing file size.")
        require(size in 1L..10_485_760L) { "Images must be nonempty and at most 10 MiB." }
        val stamp = listOf("size", "device", "inode", "mtime").map { chunk.str(it) }
        require(stamp.none { it.isEmpty() } && (identity == null || identity == stamp)) { "The image changed while loading." }
        identity = stamp
        if (bytes == null) bytes = ByteArray(size.toInt())
        val part = Base64.decode(chunk.str("data"))
        require(part.size in 1..minOf(512 * 1024, bytes.size - offset)) { "Invalid image chunk." }
        part.copyInto(bytes, offset)
        offset += part.size
        if (offset == bytes.size) return bytes
    }
}
