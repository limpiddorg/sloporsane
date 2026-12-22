package org.limpidd.sos.mobile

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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import kotlin.io.encoding.Base64

internal data class UserImage(val message: String, val id: String, val name: String, val mime: String)

// A supplied filename is a label, never a path or a way to select the HTML renderer.
internal fun MessageRow.userImages(): List<UserImage> {
    val message = record.str("id")
    if (message.isBlank() || record.str("role") != "user" || checkpoint || record.flag("recap")) return emptyList()
    return record.items("images").mapNotNull { image ->
        val id = image.str("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val mime = image.str("mime")
        val extension = when (mime) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            else -> return@mapNotNull null
        }
        val label = image.str("name").substringAfterLast('/').substringAfterLast('\\')
            .filterNot(Char::isISOControl).trim().ifBlank { "Image" }
        val name = if (imageTypes[label.substringAfterLast('.', "").lowercase()] == mime) label else "$label.$extension"
        UserImage(message, id, name, mime)
    }
}

internal fun UserImage.bytes(session: String, reply: Record): ByteArray {
    val image = reply.obj("image")
    val data = image.str("data")
    require(reply.kind == "message.image" && reply.str("sessionId") == session && reply.str("messageId") == message &&
        image.str("id") == id && image.str("mime") == mime && data.length <= (ImageLimit + 2) / 3 * 4) {
        "Unexpected attachment response."
    }
    return Base64.decode(data).also { require(it.size <= ImageLimit && it.isRasterImage()) { "Invalid image attachment." } }
}

// Shared only by the mounted conversation, never by drafts, saved state or other sessions.
internal class ConversationFiles(
    private val workspace: suspend (String, Int) -> Record,
    private val attachment: suspend (UserImage) -> ByteArray,
) {
    val slots = Semaphore(2)
    private val visible = linkedMapOf<Any, ByteArray>()
    private val cards = mutableMapOf<Any, Int>()
    private val loading = mutableMapOf<Any, Mutex>()
    suspend fun file(path: String) = read(path) { loadWorkspaceFile { workspace(path, it) } }
    suspend fun video(path: String, thumbnail: Boolean = false) = WorkspaceVideo.open(path, thumbnail) { workspace(path, it) }
    suspend fun image(reference: UserImage) = read(reference) { attachment(reference) }

    // Both viewer and cards run on the UI dispatcher. A tap during a thumbnail read
    // waits for its bytes, or retries if the original card was cancelled.
    private suspend fun read(source: Any, fetch: suspend () -> ByteArray): ByteArray {
        val lock = loading.getOrPut(source) { Mutex() }
        try {
            return lock.withLock {
                visible[source] ?: fetch().also { if (source in cards) keep(source, it) }
            }
        } finally {
            if (!lock.isLocked) loading.remove(source)
        }
    }

    private fun keep(source: Any, bytes: ByteArray) {
        visible[source] = bytes
        while (visible.values.sumOf { it.size } > 10 * 1024 * 1024) visible.remove(visible.keys.first())
    }

    fun retain(source: Any) { cards[source] = (cards[source] ?: 0) + 1 }
    fun release(source: Any) {
        val count = cards[source] ?: return
        if (count > 1) cards[source] = count - 1
        else { cards.remove(source); visible.remove(source) }
    }
}

internal val LocalConversationFiles = staticCompositionLocalOf<ConversationFiles?> { null }

internal data class MediaLink(val label: String, val link: LinkAnnotation.Clickable)
internal data class MediaRun(val start: Int, val end: Int, val links: List<MediaLink>) {
    val video get() = links.singleOrNull()?.takeIf { it.link.tag.isVideoPath() }
}

// Use only the same clickable workspace links the Markdown renderer produced. Never scan raw text.
internal fun AnnotatedString.mediaRuns(): List<MediaRun> {
    val all = getLinkAnnotations(0, length).sortedBy { it.start }
    // Nested image-in-link constructs have competing destinations. Leave the original control alone.
    for (i in 1 until all.size) if (all[i].start < all[i - 1].end) return emptyList()
    val links = all.mapNotNull { range ->
        val link = range.item as? LinkAnnotation.Clickable ?: return@mapNotNull null
        val type = link.tag.substringAfterLast('.', "").lowercase()
        if (type !in videoTypes && (type !in imageTypes || type == "svg")) return@mapNotNull null
        AnnotatedString.Range(link, range.start, range.end)
    }
    return buildList {
        var first = 0
        for ((index, current) in links.withIndex()) {
            val next = links.getOrNull(index + 1)
            // A video always has its own Play control and separates adjacent image stacks.
            if (next != null && !current.item.tag.isVideoPath() && !next.item.tag.isVideoPath() &&
                text.substring(current.end, next.start).isBlank()) continue
            add(MediaRun(links[first].start, current.end, links.subList(first, index + 1).map { range ->
                MediaLink(text.substring(range.start, range.end).ifBlank { range.item.tag.substringAfterLast('/') }, range.item)
            }))
            first = index + 1
        }
    }
}

// Blank lines and simple list markers alone don't separate pictures. Keep nested lists,
// checkboxes, code and paragraphs with other content in the regular block renderer.
internal fun imageGroups(nodes: List<ASTNode>, source: String, inline: (String, Int) -> AnnotatedString): Map<Int, List<MediaLink>> {
    val groups = mutableMapOf<Int, List<MediaLink>>()
    val pending = mutableListOf<Pair<Int, List<MediaLink>>>()
    fun flush() {
        if (pending.size > 1) {
            groups[pending.first().first] = pending.flatMap { it.second }
            pending.drop(1).forEach { groups[it.first] = emptyList() }
        }
        pending.clear()
    }
    nodes.forEachIndexed { index, node ->
        if (node.type == MarkdownTokenTypes.EOL) return@forEachIndexed
        val paragraph = if (node.type != MarkdownElementTypes.LIST_ITEM) node else node.children.filterNot {
            it.type == MarkdownTokenTypes.LIST_BULLET || it.type == MarkdownTokenTypes.LIST_NUMBER ||
                source.substring(it.startOffset, it.endOffset).isBlank()
        }.singleOrNull()
        val links = if (paragraph?.type == MarkdownElementTypes.PARAGRAPH) {
            val text = source.substring(paragraph.startOffset, paragraph.endOffset).trimEnd()
            if ('[' !in text) null else {
                val annotated = inline(text, paragraph.startOffset)
                annotated.mediaRuns().singleOrNull()?.takeIf {
                    it.video == null && annotated.text.take(it.start).isBlank() && annotated.text.drop(it.end).isBlank()
                }?.links
            }
        } else null
        if (links == null) flush() else pending += index to links
    }
    flush()
    return groups
}

@Composable
internal fun LinkedImages(files: ConversationFiles, links: List<MediaLink>) {
    ImageStack(links.size) { index ->
        val (label, link) = links[index]
        ConversationThumbnail(files, link.tag, label, load = { files.file(link.tag) }) {
            link.linkInteractionListener?.onClick(link)
        }
    }
}

private data class StackPosition(val index: Int, val size: Int)
private val LocalStackPosition = staticCompositionLocalOf { StackPosition(0, 1) }

@Composable
internal fun ImageStack(size: Int, content: @Composable (Int) -> Unit) {
    if (size == 0) return
    Column(Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy((-12).dp)) {
        repeat(size) { index ->
            CompositionLocalProvider(LocalStackPosition provides StackPosition(index, size)) {
                Box(Modifier.zIndex(-index.toFloat()).padding(start = (minOf(4, index) * 5).dp)) { content(index) }
            }
        }
    }
}

@Composable
internal fun ImageCard(label: String, open: (() -> Unit)?, thumbnail: @Composable BoxScope.() -> Unit) {
    val position = LocalStackPosition.current
    val first = position.index == 0
    val surface = Modifier.fillMaxWidth().clip(CompactShape).background(Ink)
        .border(1.dp, Sky.copy(alpha = .16f), CompactShape)
        .then(if (open == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "Open image", onClick = open))
    val caption = @Composable {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), color = Sky, style = MaterialTheme.typography.labelLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (position.size > 1) Muted("${position.index + 1} of ${position.size}")
        }
    }
    if (first) Column(surface.padding(4.dp)) {
        Box(Modifier.fillMaxWidth().height(164.dp), contentAlignment = Alignment.Center, content = thumbnail)
        caption()
    } else Row(surface.padding(start = 8.dp, top = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(64.dp, 48.dp), contentAlignment = Alignment.Center, content = thumbnail)
        caption()
    }
}

// A long message is one LazyColumn item. Gate each image by its clipped bounds, not row composition.
@Composable
internal fun ConversationThumbnail(files: ConversationFiles, source: Any, label: String,
                                   load: suspend () -> ByteArray, open: () -> Unit) {
    val decode = thumbnailDecoder()
    key(files, source) {
        var visible by remember { mutableStateOf(false) }
        Box(Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }) {
            ImageCard(label, open) {
                if (visible) {
                    val thumbnail = remember { LoadState<ImageBitmap>() }
                    DisposableEffect(Unit) {
                        files.retain(source)
                        onDispose { files.release(source) }
                    }
                    LaunchedEffect(Unit) {
                        thumbnail.run {
                            files.slots.withPermit {
                                val bytes = load()
                                withContext(Dispatchers.Default) {
                                    require(bytes.isRasterImage())
                                    requireNotNull(decode(bytes, 512))
                                }
                            }
                        }
                    }
                    val bitmap = thumbnail.value
                    when {
                        bitmap != null -> Image(bitmap, "Image preview", Modifier.fillMaxSize())
                        thumbnail.error.isNotEmpty() -> Text("Preview unavailable", style = MaterialTheme.typography.labelSmall)
                        else -> LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

// Do not send markup disguised with a raster extension to a platform decoder.
internal fun ByteArray.isRasterImage(): Boolean = size >= 12 && when {
    this[0] == 0x89.toByte() && decodeToString(1, 8) == "PNG\r\n\u001a\n" -> true
    this[0] == 0xff.toByte() && this[1] == 0xd8.toByte() && this[2] == 0xff.toByte() -> true
    decodeToString(0, 4) == "RIFF" && decodeToString(8, 12) == "WEBP" -> true
    decodeToString(0, 6) in listOf("GIF87a", "GIF89a") -> true
    else -> decodeToString(4, 12) in listOf("ftypavif", "ftypavis")
}
