package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.ktor.http.decodeURLPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Composable
internal expect fun rememberDownload(name: String, mime: String, bytes: ByteArray, save: LoadState<Unit>): () -> Unit

@Composable
internal expect fun NativePreview(name: String, mime: String, bytes: ByteArray)

@Composable
internal expect fun PdfPreview(bytes: ByteArray, pages: PdfPages)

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

private val previewTypes = imageTypes + mapOf("pdf" to "application/pdf", "html" to "text/html", "htm" to "text/html",
    "md" to "text/markdown", "markdown" to "text/markdown") +
    "txt log json xml yml yaml toml ini css js jsx ts tsx svelte py java kt kts swift c h cpp hpp rs go rb sh bash sql diff patch".split(' ').associateWith { "text/plain" }

internal fun workspacePreviewPath(target: String): String? {
    val path = runCatching { target.decodeURLPart() }.getOrNull()?.replaceFirst(Regex("^(?:\\./)+"), "") ?: return null
    if (path.any { it.isISOControl() || it in "\\:?#" } || path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return path.takeIf { it.length <= 4096 && it.substringAfterLast('.', "").lowercase() in previewTypes }
}

@OptIn(ExperimentalEncodingApi::class)
internal suspend fun loadWorkspaceFile(read: suspend (Int) -> Record): ByteArray {
    var offset = 0
    var bytes: ByteArray? = null
    var identity: List<String>? = null
    while (true) {
        val chunk = read(offset)
        require(chunk.kind == "workspace.file_chunk") { "Unexpected workspace response." }
        val size = chunk.long("size") ?: error("Missing file size.")
        require(size in 0L..10_485_760L) { "Files must be at most 10 MiB." }
        val stamp = listOf("size", "device", "inode", "mtime").map { chunk.str(it) }
        require(stamp.none { it.isEmpty() } && (identity == null || identity == stamp)) { "The file changed while loading." }
        identity = stamp
        if (bytes == null) bytes = ByteArray(size.toInt())
        val part = Base64.decode(chunk.str("data"))
        if (size == 0L && part.isEmpty()) return bytes
        require(part.size in 1..minOf(512 * 1024, bytes.size - offset)) { "Invalid file chunk." }
        part.copyInto(bytes, offset)
        offset += part.size
        if (offset == bytes.size) return bytes
    }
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

@Composable
internal fun workspaceFileViewer(controller: MobileController, sessionId: String) =
    fileViewer<String>({ it.substringAfterLast('/') }) { path ->
        loadWorkspaceFile { offset ->
            controller.ask("workspace.file", "sessionId" to sessionId, "path" to path, "offset" to offset)
        }
    }

@OptIn(ExperimentalEncodingApi::class)
@Composable
internal fun desktopImageViewer() = fileViewer<ImageAsset>({ it.name }) { image ->
    withContext(Dispatchers.Default) { Base64.decode(image.base64) }
}

@Composable
private fun <T : Any> fileViewer(filename: (T) -> String, load: suspend (T) -> ByteArray): (T) -> Unit {
    var selected by remember { mutableStateOf<T?>(null) }
    selected?.let { source ->
        val name = filename(source)
        val mime = previewTypes.getValue(name.substringAfterLast('.').lowercase())
        val file = remember(source) { LoadState<ByteArray>() }
        LaunchedEffect(source) { file.run { load(source) } }
        Dialog({ selected = null }, DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().padding(8.dp)) {
                    val bytes = file.value
                    val pages = remember(source) { PdfPages() }
                    val save = remember(source) { LoadState<Unit>() }
                    val download = bytes?.let { rememberDownload(name, mime, it, save) }
                    FileToolbar(name, pages, download, save.busy) { selected = null }
                    Failure(save.error) { save.error = "" }
                    when {
                        file.error.isNotEmpty() -> Failure(file.error)
                        bytes == null -> Progress("Loading file…")
                        bytes.isEmpty() -> Text("Empty file")
                        mime == "application/pdf" -> PdfPreview(bytes, pages)
                        mime == "text/markdown" || mime == "text/plain" -> TextPreview(name, mime, bytes)
                        else -> NativePreview(name, mime, bytes)
                    }
                }
            }
        }
    }
    return remember { { source -> selected = source } }
}

@Composable
internal fun FileToolbar(name: String, pages: PdfPages, download: (() -> Unit)?, saving: Boolean, close: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (pages.count > 0) {
            IconButton({ pages.index-- }, Modifier.semantics { contentDescription = "Previous page" }, enabled = pages.index > 0) {
                Chevron(LocalContentColor.current, 90f)
            }
            Text("${pages.index + 1} / ${pages.count}", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            IconButton({ pages.index++ }, Modifier.semantics { contentDescription = "Next page" }, enabled = pages.index + 1 < pages.count) {
                Chevron(LocalContentColor.current, -90f)
            }
        }
        Row(if (pages.count > 0) Modifier.weight(1f) else Modifier, horizontalArrangement = Arrangement.End) {
            if (download != null) {
                IconButton(download, Modifier.semantics { contentDescription = "Download file" }, enabled = !saving) {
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
