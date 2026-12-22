package org.limpidd.sos.mobile

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal data class ViewerFile(val name: String, val load: suspend () -> ByteArray)
internal data class ViewerSelection(val files: List<ViewerFile>, val index: Int)

internal val MobileState.canPreviewWorkspaceFiles get() = sessionReady && !restoring && !archive && !implementationView && sessionId.isNotBlank()

private val TimelineRow.startsTurn get() = this is MessageRow && record.str("role") == "user" && !key.startsWith("steer_")

private fun List<TimelineRow>.turnRange(at: Int): IntRange {
    var first = at
    while (first > 0 && !this[first].startsTurn) first--
    var last = at
    while (last < lastIndex && !this[last + 1].startsTurn) last++
    return first..last
}

internal fun List<TimelineRow>.turnExports(at: Int, unavailable: Set<String> = emptySet()): Set<String> = buildSet {
    for (index in turnRange(at)) (this@turnExports[index] as? ActivityRow)?.desktopImages(this, unavailable)
}

// Snapshot the projected turn on tap. Position is a Markdown offset or an Activity's screenshot ordinal,
// not a path or image ID: the same resource may appear more than once.
@OptIn(ExperimentalEncodingApi::class)
internal fun List<TimelineRow>.turnSelection(
    rowKey: String, position: Int, markdown: MarkdownCache, flow: FlowRunDiscussion? = null,
    workspace: (suspend (String) -> ByteArray)? = null, screenshot: (suspend (String) -> ImageAsset)? = null,
    preview: ImageAsset? = null, unavailable: Set<String> = emptySet(),
): ViewerSelection? {
    val rowIndex = indexOfFirst { it.key == rowKey }
    if (rowIndex < 0) return null
    val exports = if (workspace != null && screenshot != null) turnExports(rowIndex, unavailable) else emptySet()
    val files = mutableListOf<ViewerFile>()
    var selected = -1
    for (index in turnRange(rowIndex)) {
        val row = this[index]
        when (row) {
            is MessageRow -> {
                if (workspace == null || !row.rendersWorkspaceLinks) continue
                val text = flow?.results?.get(row.key)?.output ?: row.text
                for (link in markdown.workspaceLinks(text, exports)) {
                    if (index == rowIndex && position == link.offset) selected = files.size
                    files += ViewerFile(link.path.substringAfterLast('/')) { workspace(link.path) }
                }
            }
            is ActivityRow -> if (screenshot != null) row.desktopImages().forEachIndexed { number, id ->
                if (id in unavailable) return@forEachIndexed
                val tapped = index == rowIndex && number == position
                if (tapped) selected = files.size
                files += ViewerFile("Desktop screenshot.png") {
                    val asset = if (tapped && preview != null) preview else screenshot(id)
                    withContext(Dispatchers.Default) { Base64.decode(asset.base64) }
                }
            }
        }
    }
    return if (selected < 0) null else ViewerSelection(files, selected)
}

@Composable
internal fun turnFileViewer(state: MobileState, controller: MobileController, rows: List<TimelineRow>,
                            markdown: MarkdownCache, flow: FlowRunDiscussion? = null, child: Boolean = false,
                            unavailable: Set<String> = emptySet()): (String, Int, ImageAsset?) -> Unit {
    val endpoint = state.endpoint
    val session = state.sessionId
    val workspace = state.info.str("workspace").takeIf { state.canPreviewWorkspaceFiles }
    val open = key(endpoint, session, workspace) { fileViewer() }
    val currentRows by rememberUpdatedState(rows)
    val currentFlow by rememberUpdatedState(flow)
    val failed by rememberUpdatedState(unavailable)
    return remember(open, controller, markdown, child) {
        val loadFile: (suspend (String) -> ByteArray)? = if (workspace == null) null else { path ->
            loadWorkspaceFile { offset ->
                val current = controller.state.value
                check(current.canPreviewWorkspaceFiles && current.endpoint == endpoint && current.sessionId == session &&
                    current.info.str("workspace") == workspace) { "The workspace changed." }
                controller.ask("workspace.file", "sessionId" to session, "path" to path, "offset" to offset)
            }
        }
        // The child reader displays assistant links, but does not render screenshot previews.
        val loadImage: (suspend (String) -> ImageAsset)? = if (child) null else { id ->
            val current = controller.state.value
            check(current.endpoint == endpoint && current.sessionId == session && current.sessionReady && !current.restoring) {
                "The session is unavailable."
            }
            controller.desktopImage(session, id)
        }
        return@remember { row: String, position: Int, image: ImageAsset? ->
            currentRows.turnSelection(row, position, markdown, currentFlow, loadFile, loadImage, image, failed)?.let(open)
        }
    }
}
