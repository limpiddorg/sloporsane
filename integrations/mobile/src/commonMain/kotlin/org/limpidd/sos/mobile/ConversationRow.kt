package org.limpidd.sos.mobile

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal expect fun decomposeForSearch(value: String): String

private fun String.searchKey() = if (all { it.code < 128 }) lowercase()
    else decomposeForSearch(this).lowercase().filterNot { it.category in markCategories }
private val markCategories = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK)

private fun String.matchesTerm(term: String): Boolean {
    var next = 0
    for (letter in term) {
        val index = indexOf(letter, next)
        if (index < 0) return false
        next = index + 1
    }
    return true
}

internal const val ConversationBatchSize = 20
internal data class ConversationPage(val pinned: List<Record>, val others: List<Record>, val hasMore: Boolean)

private val searchSpaces = Regex("\\s+")

internal fun splitTags(value: String) = value.lowercase().split(searchSpaces).filter(String::isNotBlank).toSet()

internal class ConversationIndex(val sessions: List<Record>) {
    val pins = buildSet {
        for (session in sessions) if (session.flag("pinned")) add(session.str("id"))
    }
    val tags = buildMap {
        for (session in sessions) {
            val words = session.words("tags")
            if (words.isNotEmpty()) put(session.str("id"), words.toSet())
        }
    }
    val availableTags = tags.values.flatten().distinct().sorted()
    // Decode each timestamp once. Both the bounded first page and the full order use the same keys.
    private val times = LongArray(sessions.size) { i ->
        sessions[i].str("lastUserMessageAt").toLongOrNull() ?: sessions[i].str("updatedAt").toLongOrNull() ?: 0L
    }
    private val ordered by lazy { sessions.indices.sortedWith { a, b -> times[b].compareTo(times[a]) } }
    private class SearchEntry(val title: String, val workspace: String)
    private val searchable by lazy {
        val workspaces = mutableMapOf<String, String>()
        sessions.map { session ->
            val path = session.str("workspace")
            SearchEntry(session.str("title").searchKey(), workspaces.getOrPut(path) { path.searchKey() })
        }
    }

    // Scrolling only extends a view of the same ordered results.
    inner class Selection(private val query: String, private val pins: Set<String>, private val filter: Set<String> = emptySet()) {
        private val recent by lazy { firstPage(pins) }
        private val matches by lazy {
            val terms = if (query.isBlank()) emptyList() else query.searchKey().split(searchSpaces).filter(String::isNotEmpty)
            val pinned = mutableListOf<Record>()
            val others = mutableListOf<Record>()
            for (i in ordered) {
                val session = sessions[i]
                if (filter.isNotEmpty() && tags[session.str("id")]?.containsAll(filter) != true) continue
                if (terms.isNotEmpty()) {
                    val entry = searchable[i]
                    if (!terms.all { entry.title.matchesTerm(it) || entry.workspace.matchesTerm(it) }) continue
                }
                if (session.str("id") in pins) pinned += session else others += session
            }
            pinned to others
        }

        fun page(limit: Int = ConversationBatchSize): ConversationPage {
            if (limit == ConversationBatchSize && query.isBlank() && filter.isEmpty()) return recent
            val (pinned, others) = matches
            return ConversationPage(pinned, others.subList(0, minOf(limit, others.size)), others.size > limit)
        }
    }

    private fun firstPage(pins: Set<String>): ConversationPage {
        val pinned = mutableListOf<Int>()
        val recent = IntArray(ConversationBatchSize)
        var count = 0
        for (i in sessions.indices) {
            if (sessions[i].str("id") in pins) {
                pinned += i
                continue
            }
            if (count == recent.size && times[i] <= times[recent.last()]) continue
            if (count < recent.size) count++
            var position = count - 1
            while (position > 0 && times[recent[position - 1]] < times[i]) {
                recent[position] = recent[position - 1]
                position--
            }
            recent[position] = i
        }
        pinned.sortWith { a, b -> times[b].compareTo(times[a]) }
        return ConversationPage(pinned.map(sessions::get), List(count) { sessions[recent[it]] }, sessions.size > pinned.size + count)
    }
}

private val squarePen by lazy {
    PathParser().parsePathString("M12 4H5Q3 4 3 6V19Q3 21 5 21H18Q20 21 20 19V12 M9 15L10 11L19 2L22 5L13 14Z M17 4L20 7").toPath()
}
private val pin by lazy {
    PathParser().parsePathString("M14 3L21 10L18 11L14 15L13 19L5 11L9 10L13 6Z M9 15L3 21").toPath()
}

@Composable
private fun DrawerGlyph(path: androidx.compose.ui.graphics.Path, color: Color, filled: Boolean = false) {
    Canvas(Modifier.size(19.dp)) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            if (filled) drawPath(path, color)
            drawPath(path, color, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun NewChatIcon() = DrawerGlyph(squarePen, LocalContentColor.current)

@Composable
internal fun BrainIcon(color: Color) {
    val brain = remember { PathParser().parsePathString(
        "M12 5C12 1 6 1 6 6C3 6 2 10 3 12C0 15 3 19 5 19C6 23 12 23 12 19Z " +
        "M6 6Q6 8 8 9 M3 12Q5 11 6 12 M5 19Q5 16 8 16 M12 9Q12 12 9 13"
    ).toPath() }
    Canvas(Modifier.size(14.dp)) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(1.75f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(brain, color, style = stroke)
            scale(-1f, 1f, pivot = Offset(12f, 12f)) { drawPath(brain, color, style = stroke) }
        }
    }
}

@Composable
internal fun DaemonIcon() {
    val server = remember { PathParser().parsePathString(
        "M4 3H20Q22 3 22 5V8Q22 10 20 10H4Q2 10 2 8V5Q2 3 4 3Z M6 6.5H7 " +
            "M4 14H20Q22 14 22 16V19Q22 21 20 21H4Q2 21 2 19V16Q2 14 4 14Z M6 17.5H7"
    ).toPath() }
    DrawerGlyph(server, LocalContentColor.current)
}

@Composable
internal fun TrashIcon() {
    val trash = remember { PathParser().parsePathString(
        "M3 6H21 M9 6V3H15V6 M5 6L6 21H18L19 6 M10 10V17 M14 10V17"
    ).toPath() }
    DrawerGlyph(trash, LocalContentColor.current)
}

@Composable
internal fun sessionShimmer(active: Boolean): State<Float>? {
    if (!active || LocalReducedMotion.current) return null
    val transition = rememberInfiniteTransition(label = "Working conversations")
    return transition.animateFloat(-0.5f, 1.5f, infiniteRepeatable(tween(3000, easing = LinearEasing)), label = "Title highlight")
}

// Match the web sidebar's shared 110-degree sweep. Read the clock only while drawing the text.
private fun Modifier.sessionHighlight(phase: State<Float>?) = if (phase == null) this else
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        if (size.width > 0f) {
            val middle = Offset(size.width * phase.value, center.y)
            val spread = Offset(size.width * .42f, size.width * .153f)
            val edge = Color.White.copy(alpha = 0f)
            drawRect(Brush.linearGradient(listOf(edge, Color.White, edge), middle - spread, middle + spread), blendMode = BlendMode.SrcAtop)
        }
    }

@Composable
internal fun ConversationEllipsis() {
    val color = LocalContentColor.current
    Canvas(Modifier.size(20.dp)) {
        for (i in -1..1) drawCircle(color, 1.6.dp.toPx(), center + Offset(i * 6.dp.toPx(), 0f))
    }
}

@Composable
internal fun ConversationRow(item: Record, activity: Record, current: Boolean, busy: Boolean, shared: Boolean, pinned: Boolean, saving: Boolean,
                             shimmer: State<Float>?, open: () -> Unit, togglePin: (() -> Unit)?, rename: () -> Unit,
                             editTags: () -> Unit, delete: () -> Unit, checked: Boolean? = null) {
    val title = item.str("title").ifBlank { "Untitled conversation" }
    val elsewhere = !current && activity.str("openedBy").isNotEmpty()
    val waiting = when (activity.str("waitingFor")) {
        "permission" -> "Approval needed"
        "question" -> "Reply needed"
        "bash_prompt" -> "Input needed"
        else -> null
    }
    val working = waiting == null && (activity.flag("working") || busy)
    val unseen = !current && !elsewhere && !working && waiting == null && item.flag("unseenCompletion")
    val temporary = item.flag("ephemeral")
    val status = listOfNotNull(if (temporary) "Temporary chat" else null, if (elsewhere) "Open in ${activity.str("openedBy")}" else null,
        waiting ?: when { working -> "Working"; unseen -> "Finished while away"; else -> null }).joinToString(" · ")
    val canOpen = !saving && (!elsewhere || shared)
    val canEdit = !saving && !elsewhere
    if (checked != null) {
        Surface(shape = CompactShape, color = if (checked) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f) else Color.Transparent) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(checked, enabled = !saving && (checked || !elsewhere), role = Role.Checkbox, onValueChange = { open() })
                .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Checkbox(checked, onCheckedChange = null, enabled = !saving && (checked || !elsewhere),
                    colors = CheckboxDefaults.colors(checkedColor = Color.White, checkmarkColor = Ink))
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    color = if (elsewhere) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
            }
        }
        return
    }
    // Don't create an animated popup for every row when scrolling. Keep it through dismissal.
    var menu by remember(item.str("id"), canEdit) { mutableStateOf<Boolean?>(null) }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val tint = when {
        waiting != null -> SlopModeColor.copy(alpha = .24f)
        unseen -> Sand.copy(alpha = .18f)
        else -> Color.Transparent
    }
    Surface(shape = CompactShape, color = if (current) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f).compositeOver(tint) else tint) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            selected = current
            if (status.isNotEmpty()) stateDescription = status
        }
            .clickable(enabled = canOpen, onClick = open), verticalAlignment = Alignment.CenterVertically) {
            if (temporary) ChatIcon.TemporaryChat.Draw(secondary, Modifier.padding(start = 12.dp).size(16.dp))
            Text(title, Modifier.weight(1f).padding(start = if (temporary) 6.dp else 12.dp).sessionHighlight(if (working) shimmer else null),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                color = when { working -> Lagoon; elsewhere -> secondary; else -> MaterialTheme.colorScheme.onSurface })
            IconToggleButton(pinned, { togglePin?.invoke() }, Modifier.semantics {
                contentDescription = when {
                    togglePin == null -> "Update the daemon to pin conversations"
                    pinned -> "Unpin session: $title"
                    else -> "Pin session: $title"
                }
            }, enabled = canEdit && togglePin != null) {
                DrawerGlyph(pin, if (pinned) MaterialTheme.colorScheme.onSurface else secondary.copy(alpha = 0.7f), filled = pinned)
            }
            Box {
                IconButton({ menu = true }, Modifier.semantics { contentDescription = "More actions: $title" }, enabled = canEdit) {
                    ConversationEllipsis()
                }
                menu?.let { expanded -> DropdownMenu(expanded, { menu = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
                    DropdownMenuItem({ Text("Rename") }, { menu = false; rename() })
                    DropdownMenuItem({ Text("Tags") }, { menu = false; editTags() }, trailingIcon = { ChatIcon.Tag.Draw(Depth) })
                    DropdownMenuItem({ Text("Delete", color = Rose) }, { menu = false; delete() })
                } }
            }
        }
    }
}
