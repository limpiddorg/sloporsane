package org.limpidd.sos.mobile

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.ktor.http.decodeURLPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.abs

@Composable
internal expect fun rememberDownload(name: String, mime: String, bytes: ByteArray, save: LoadState<Unit>): () -> Unit

@Composable
internal expect fun NativePreview(name: String, mime: String, bytes: ByteArray, navigation: FileNavigation?)

@Composable
internal expect fun PdfPreview(bytes: ByteArray, pages: PdfPages, navigation: FileNavigation?)

class PdfPages internal constructor() {
    internal var index by mutableIntStateOf(0)
    internal var count by mutableIntStateOf(0)

    // PDFKit also changes pages when the user scrolls the native view.
    fun update(index: Int, count: Int) {
        this.index = index
        this.count = count
    }
}

// Only self-contained documents. The platform view also denies navigation and has no app bridge.
internal fun isolatedHtml(source: String) = """<!doctype html><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'; worker-src 'none'">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <script>for(const k of ['RTCPeerConnection','webkitRTCPeerConnection'])Object.defineProperty(window,k,{value:undefined,writable:false,configurable:false})</script>
    """ + source

internal val imageTypes = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
    "webp" to "image/webp", "gif" to "image/gif", "svg" to "image/svg+xml", "avif" to "image/avif")

internal val videoTypes = mapOf("mp4" to "video/mp4", "webm" to "video/webm")
internal fun String.isVideoPath() = substringAfterLast('.', "").lowercase() in videoTypes

private val previewTypes = imageTypes + videoTypes + mapOf("pdf" to "application/pdf", "html" to "text/html", "htm" to "text/html",
    "md" to "text/markdown", "markdown" to "text/markdown") +
    "txt log json xml yml yaml toml ini css js jsx ts tsx svelte py java kt kts swift c h cpp hpp rs go rb sh bash sql diff patch".split(' ').associateWith { "text/plain" }

internal fun workspacePreviewPath(target: String) = runCatching { target.decodeURLPart() }.getOrNull()?.let(::workspacePath)

// Daemon save paths are already decoded. A literal %20 in a filename is not a space.
internal fun workspacePath(raw: String): String? {
    val path = raw.replaceFirst(Regex("^(?:\\./)+"), "")
    if (path.any { it.isISOControl() || it in "\\:?#" } || path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return path.takeIf { it.length <= 4096 && it.substringAfterLast('.', "").lowercase() in previewTypes }
}

private const val WorkspaceBlockSize = 512 * 1024
internal class WorkspaceChunk(val size: Long, val stamp: List<String>, val bytes: ByteArray)

@OptIn(ExperimentalEncodingApi::class)
internal suspend fun Record.workspaceChunk(offset: Int, expected: List<String>? = null): WorkspaceChunk {
    require(kind == "workspace.file_chunk") { "Unexpected workspace response." }
    val size = long("size") ?: error("Missing file size.")
    require(size in 0L..10_485_760L) { "Files must be at most 10 MiB." }
    val stamp = listOf("size", "device", "inode", "mtime").map { str(it) }
    require(stamp.none { it.isEmpty() } && (expected == null || expected == stamp)) { "The file changed while loading." }
    val data = str("data")
    require(data.length <= (WorkspaceBlockSize + 2) / 3 * 4) { "Invalid file chunk." }
    val part = withContext(Dispatchers.Default) { Base64.decode(data) }
    require(if (size == 0L) part.isEmpty() else part.size in 1..minOf(WorkspaceBlockSize, size.toInt() - offset)) {
        "Invalid file chunk."
    }
    return WorkspaceChunk(size, stamp, part)
}

internal suspend fun loadWorkspaceFile(header: WorkspaceChunk? = null, read: suspend (Int) -> Record): ByteArray {
    val first = header ?: read(0).workspaceChunk(0)
    if (first.bytes.size.toLong() == first.size) return first.bytes
    val bytes = first.bytes.copyOf(first.size.toInt())
    var offset = first.bytes.size
    while (offset < bytes.size) {
        val chunk = read(offset).workspaceChunk(offset, first.stamp)
        chunk.bytes.copyInto(bytes, offset)
        offset += chunk.bytes.size
    }
    return bytes
}

@OptIn(ExperimentalEncodingApi::class)
internal suspend fun MobileController.desktopImage(sessionId: String, id: String): ImageAsset {
    val response = ask("desktop.image", "sessionId" to sessionId, "id" to id)
    val image = response.obj("image")
    require(response.kind == "desktop.image" && ("sessionId" !in response || response.str("sessionId") == sessionId) &&
        image.str("id") == id && image.str("mime") == "image/png") {
        "Unexpected screenshot response."
    }
    return withContext(Dispatchers.Default) {
        val data = image.str("data")
        val bytes = Base64.decode(data)
        require(bytes.size in 24..ImageLimit && bytes[0] == 0x89.toByte() && bytes.decodeToString(1, 4) == "PNG") { "Invalid screenshot." }
        ImageAsset("Desktop screenshot.png", "image/png", data, bytes.size)
    }
}

class FileNavigation internal constructor(internal val index: Int, internal val count: Int, private val select: (Int) -> Unit) {
    fun move(step: Int) {
        val target = index + step
        if (target in 0 until count) select(target)
    }
}

internal fun Modifier.fileSwipes(navigation: FileNavigation?): Modifier {
    if (navigation == null) return this
    return pointerInput(navigation) {
        val threshold = 64.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            while (true) {
                // Let nested scroll, text selection and multi-touch own their whole gesture.
                val change = awaitPointerEvent().changes.singleOrNull() ?: return@awaitEachGesture
                if (change.isConsumed || change.id != down.id) return@awaitEachGesture
                val delta = change.position - down.position
                if (abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) > abs(delta.x)) return@awaitEachGesture
                val horizontal = abs(delta.x) >= threshold && abs(delta.x) > 1.5f * abs(delta.y)
                if (horizontal) change.consume()
                if (!change.pressed) {
                    if (horizontal) navigation.move(if (delta.x < 0) 1 else -1)
                    return@awaitEachGesture
                }
            }
        }
    }
}

private class ViewerItem(selection: ViewerSelection, select: (ViewerSelection) -> Unit) {
    val index = selection.index
    val source = selection.files[index]
    val mime = previewTypes.getValue(source.name.substringAfterLast('.').lowercase())
    val file = LoadState<ByteArray>()
    val video = LoadState<WorkspaceVideo>()
    val pages = PdfPages()
    val navigation = if (selection.files.size == 1) null else FileNavigation(index, selection.files.size) {
        select(selection.copy(index = it))
    }
}

@Composable
internal fun fileViewer(annotate: ((AnnotationRequest) -> Unit)? = null): (ViewerSelection) -> Unit {
    var selected by remember { mutableStateOf<ViewerSelection?>(null) }
    selected?.let { selection ->
        val item = remember(selection) {
            ViewerItem(selection) { if (selected === selection) selected = it }
        }
        // Cancel reads on selection, not at the end of the outgoing preview's animation.
        LaunchedEffect(item) {
            val play = item.source.video
            if (play != null) item.video.run(play) else item.file.run(item.source.load)
        }
        Dialog({ selected = null }, DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().padding(8.dp)) {
                    val save = remember(item) { LoadState<Unit>() }
                    val download = key(item) { rememberFileDownload(item, save) }
                    val bytes = item.file.value
                    FileToolbar(item.source.name, item.pages, download, save.busy, item.navigation) { selected = null }
                    if (annotate != null && item.mime in imageTypes.values && item.mime != "image/svg+xml" &&
                        bytes != null && bytes.isRasterImage()) {
                        TextButton(onClick = {
                            annotate(AnnotationRequest(AnnotationSource(item.source.name, bytes)) { selected = null })
                        }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                            ChatIcon.Pencil.Draw(LocalContentColor.current)
                            Spacer(Modifier.width(6.dp))
                            Text("Annotate")
                        }
                    }
                    Failure(save.error) { save.error = "" }
                    if (item.navigation == null || LocalReducedMotion.current) {
                        key(item) { FilePreview(item) }
                    } else {
                        AnimatedContent(item, Modifier.fillMaxSize().clipToBounds(), transitionSpec = {
                            val direction = if (targetState.index > initialState.index) 1 else -1
                            (slideInHorizontally(tween(190)) { it * direction } togetherWith
                                slideOutHorizontally(tween(190)) { -it * direction }).using(null)
                        }) { preview ->
                            // Never keep a native player or its network reads alive in an outgoing slide.
                            if (preview === item || preview.source.video == null) FilePreview(preview)
                        }
                    }
                }
            }
        }
    }
    return remember { { source -> selected = source } }
}

@Composable
private fun rememberFileDownload(item: ViewerItem, save: LoadState<Unit>): (() -> Unit)? {
    val video = item.video.value
    val bytes = item.file.value
    if (bytes != null) {
        val export = rememberDownload(item.source.name, item.mime, bytes, save)
        // A video only reaches this state after a download tap. Open the picker once.
        if (video != null) LaunchedEffect(bytes) { export() }
        return export
    }
    if (video == null) return null
    val scope = rememberCoroutineScope()
    return { scope.launch { save.run { item.file.value = video.download() } } }
}

@Composable
private fun FilePreview(item: ViewerItem) {
    val bytes = item.file.value
    val mime = item.mime
    val navigation = item.navigation
    if (item.source.video != null) {
        val video = item.video.value
        when {
            item.video.error.isNotEmpty() -> Failure(item.video.error)
            video == null -> Progress("Loading video…")
            else -> VideoPlayer(video) { item.video.error = it }
        }
    } else if (bytes == null || bytes.isEmpty() || mime == "text/markdown" || mime == "text/plain") {
        Column(Modifier.fillMaxSize().fileSwipes(navigation)) {
            when {
                item.file.error.isNotEmpty() -> Failure(item.file.error)
                bytes == null -> Progress("Loading file…")
                bytes.isEmpty() -> Text("Empty file")
                else -> TextPreview(item.source.name, mime, bytes)
            }
        }
    } else if (mime == "application/pdf" && navigation != null) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f).fillMaxWidth()) { PdfPreview(bytes, item.pages, navigation) }
            if (item.pages.count > 0) Row(verticalAlignment = Alignment.CenterVertically) { PageControls(item.pages, "Page ") }
        }
    } else if (mime == "application/pdf") {
        PdfPreview(bytes, item.pages, null)
    } else {
        NativePreview(item.source.name, mime, bytes, navigation)
    }
}

@Composable
private fun PageControls(pages: PdfPages, prefix: String = "") {
    ViewerControls("page", pages.index, pages.count, prefix) { pages.index += it }
}

@Composable
private fun ViewerControls(unit: String, index: Int, count: Int, prefix: String = "", move: (Int) -> Unit) {
    IconButton({ move(-1) }, Modifier.semantics { contentDescription = "Previous $unit" }, enabled = index > 0) {
        Chevron(LocalContentColor.current, 90f)
    }
    Text("$prefix${index + 1} / $count", style = MaterialTheme.typography.labelLarge, maxLines = 1)
    IconButton({ move(1) }, Modifier.semantics { contentDescription = "Next $unit" }, enabled = index + 1 < count) {
        Chevron(LocalContentColor.current, -90f)
    }
}

@Composable
internal fun FileToolbar(name: String, pages: PdfPages, download: (() -> Unit)?, saving: Boolean,
                         navigation: FileNavigation? = null, close: () -> Unit) {
    Row(Modifier.fillMaxWidth().fileSwipes(navigation), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (navigation != null) {
            ViewerControls("file", navigation.index, navigation.count, move = navigation::move)
        } else if (pages.count > 0) PageControls(pages)
        Row(if (navigation != null || pages.count > 0) Modifier.weight(1f) else Modifier, horizontalArrangement = Arrangement.End) {
            if (download != null || navigation != null) {
                IconButton({ download?.invoke() }, Modifier.semantics { contentDescription = "Download file" }, enabled = download != null && !saving) {
                    ChatIcon.Download.Draw(LocalContentColor.current)
                }
            }
            IconButton(close, Modifier.semantics { contentDescription = "Close file viewer" }) {
                ChatIcon.Close.Draw(LocalContentColor.current)
            }
        }
    }
}

@Composable
private fun TextPreview(name: String, mime: String, bytes: ByteArray) {
    val text = remember(bytes) { LoadState<String>() }
    LaunchedEffect(bytes) {
        text.run { withContext(Dispatchers.Default) {
            require(bytes.size <= 1_048_576) { "Text preview is limited to 1 MiB. Download to read the full file." }
            bytes.decodeToString(throwOnInvalidSequence = true).also { require('\u0000' !in it) { "Expected a UTF-8 text file." } }
        } }
    }
    Failure(text.error)
    val content = text.value ?: return
    if (mime == "text/plain") CodeBlock(content, name, numbered = true)
    else {
        val blocks = remember(content) { LoadState<List<ASTNode>>() }
        LaunchedEffect(content) {
            blocks.run { withContext(Dispatchers.Default) {
                MarkdownCache().parse(content).children.filter { it.type != MarkdownTokenTypes.EOL }
            } }
        }
        Failure(blocks.error)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            items(blocks.value.orEmpty()) { MarkdownBlock(it, content, null) }
        }
    }
}
