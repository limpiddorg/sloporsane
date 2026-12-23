package org.limpidd.sos.mobile

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal data class ViewerFile(val name: String, val video: (suspend () -> WorkspaceVideo)? = null, val load: suspend () -> ByteArray)
internal data class ViewerSelection(val files: List<ViewerFile>, val index: Int)

internal val MobileState.canPreviewWorkspaceFiles get() = sessionReady && !restoring && !connecting && !archive &&
    !implementationView && !session.flag("frozen") && sessionId.isNotBlank() && discussionId == sessionId &&
    info.str("active_implementation_id").isEmpty()

internal data class WorkspaceTarget(val endpoint: String, val session: String, val workspace: String, val sessionWorkspace: String, val epoch: Int)
private val MobileState.fileContext get() = WorkspaceTarget(endpoint, sessionId, info.str("workspace"), session.str("workspace"), detailsEpoch)
internal val MobileState.workspaceTarget get() = if (canPreviewWorkspaceFiles) fileContext else null
internal val MobileState.annotationTarget get() = if (canCompose && !restoring && !connecting && !session.flag("frozen") && bashPrompt == null)
    fileContext else null

@Composable
internal fun rememberConversationFiles(state: MobileState, controller: MobileController): ConversationFiles? {
    val target = state.workspaceTarget ?: return null
    return remember(controller, target) { controller.workspaceFiles(target) }
}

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

private fun WorkspaceLink.viewerFile(
    workspace: suspend (String) -> ByteArray, video: (suspend (String) -> WorkspaceVideo)?,
): ViewerFile {
    val play: (suspend () -> WorkspaceVideo)? = if (video != null && path.isVideoPath()) {
        { video(path) }
    } else null
    return ViewerFile(path.substringAfterLast('/'), play) { workspace(path) }
}

// Validation outputs are separate documents, not messages in the validator's chat.
internal fun ConversationFiles.outputSelection(text: String, link: WorkspaceLink, markdown: MarkdownCache): ViewerSelection? {
    val links = markdown.workspaceLinks(text)
    val index = links.indexOf(link)
    if (index < 0) return null
    return ViewerSelection(links.map { it.viewerFile(::file) { path -> video(path) } }, index)
}

// Snapshot the projected turn on tap. Position is a Markdown offset or an Activity's screenshot ordinal,
// not a path or image ID: the same resource may appear more than once.
@OptIn(ExperimentalEncodingApi::class)
internal fun List<TimelineRow>.turnSelection(
    rowKey: String, position: Int, markdown: MarkdownCache, flow: FlowRunDiscussion? = null,
    workspace: (suspend (String) -> ByteArray)? = null, screenshot: (suspend (String) -> ImageAsset)? = null,
    preview: ImageAsset? = null, unavailable: Set<String> = emptySet(), attachment: (suspend (UserImage) -> ByteArray)? = null,
    video: (suspend (String) -> WorkspaceVideo)? = null,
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
                if (attachment != null) row.userImages().forEachIndexed { number, reference ->
                    if (index == rowIndex && position == number) selected = files.size
                    files += ViewerFile(reference.name) { attachment(reference) }
                }
                if (workspace == null || !row.rendersWorkspaceLinks) continue
                val text = flow?.results?.get(row.key)?.output ?: row.text
                for (link in markdown.workspaceLinks(text, exports)) {
                    if (index == rowIndex && position == link.offset) selected = files.size
                    files += link.viewerFile(workspace, video)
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
                            unavailable: Set<String> = emptySet(), files: ConversationFiles?,
                            annotate: ((AnnotationRequest) -> Unit)? = null): (String, Int, ImageAsset?) -> Unit {
    val endpoint = state.endpoint
    val session = state.sessionId
    val open = key(endpoint, session, state.sessionReady, state.restoring, files, markdown) {
        fileViewer(annotate.takeIf { files != null && !child })
    }
    val currentRows by rememberUpdatedState(rows)
    val currentFlow by rememberUpdatedState(flow)
    val failed by rememberUpdatedState(unavailable)
    return remember(open, controller, markdown, child) {
        val loadFile: (suspend (String) -> ByteArray)? = files?.let { it::file }
        val video: (suspend (String) -> WorkspaceVideo)? = files?.let { { path -> it.video(path) } }
        val attachment: (suspend (UserImage) -> ByteArray)? = if (files == null || child) null else files::image
        // The child reader displays assistant links, but does not render screenshot previews.
        val loadImage: (suspend (String) -> ImageAsset)? = if (child) null else { id ->
            val current = controller.state.value
            check(current.endpoint == endpoint && current.sessionId == session && current.sessionReady && !current.restoring) {
                "The session is unavailable."
            }
            controller.desktopImage(session, id)
        }
        return@remember { row: String, position: Int, image: ImageAsset? ->
            currentRows.turnSelection(row, position, markdown, currentFlow, loadFile, loadImage, image, failed, attachment, video)?.let(open)
        }
    }
}
