package org.limpidd.sos.mobile

import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.session_anchor
import org.limpidd.sos.mobile.resources.session_hand
import org.limpidd.sos.mobile.resources.session_sail
import kotlin.math.roundToInt
import kotlin.time.TimeMark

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
private const val SessionGraceMs = 10 * 60_000L
internal data class ConversationPage(val rows: List<Record>, val hasMore: Boolean,
                                     val pinned: List<Record> = emptyList(), val refreshAt: Long? = null,
                                     val displayedRows: List<Record> = rows) {
    val exiting = if (displayedRows.size == rows.size) emptyList() else (displayedRows - rows.toSet()).map { it.str("id") }
}

private val searchSpaces = Regex("\\s+")

private fun sessionTerms(query: String) = if (query.isBlank()) emptyList() else query.searchKey().split(searchSpaces).filter(String::isNotEmpty)

internal fun sessionTitleFilter(query: String): (String) -> Boolean {
    val terms = sessionTerms(query)
    return { title -> terms.isEmpty() || terms.all(title.searchKey()::matchesTerm) }
}

internal fun splitTags(value: String) = value.lowercase().split(searchSpaces).filter(String::isNotBlank).toSet()

internal class ConversationIndex(val catalog: List<Record>, crewmateIds: Set<String> = emptySet()) {
    val sessions = catalog.filterNot { it.flag("dive") || it.flag("voyage") || it.str("id") in crewmateIds }.distinctBy { it.str("id") }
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
        private val recent by lazy { firstPage() }
        private val matches by lazy {
            val terms = sessionTerms(query)
            val rows = mutableListOf<Record>()
            for (i in ordered) {
                val session = sessions[i]
                if (filter.isNotEmpty() && tags[session.str("id")]?.containsAll(filter) != true) continue
                if (terms.isNotEmpty()) {
                    val entry = searchable[i]
                    if (!terms.all { entry.title.matchesTerm(it) || entry.workspace.matchesTerm(it) }) continue
                }
                rows += session
            }
            rows
        }
        private val compactGroups by lazy { matches.partition { it.str("id") in pins } }

        // Exceptions can be anywhere in the catalog, including beyond the first search page.
        fun compact(activity: Record, now: Long, workingId: String? = null, previous: List<Record> = emptyList(),
                    selectedId: String? = null): ConversationPage {
            val (pinned, others) = compactGroups
            var refreshAt: Long? = null
            val visible = others.filterIndexed { position, session ->
                if (position < 5 || session.flag("unseenCompletion")) return@filterIndexed true
                val id = session.str("id")
                if (id == selectedId) return@filterIndexed true
                val status = activity.obj(id)
                if (id == workingId || status.flag("working") || status.str("waitingFor").isNotEmpty()) return@filterIndexed true
                val latest = maxOf(session.long("lastActiveEndedAt") ?: 0L, session.long("lastOpenedAt") ?: 0L)
                if (latest <= 0L) return@filterIndexed false
                val deadline = latest + SessionGraceMs
                if (deadline <= now) return@filterIndexed false
                refreshAt = minOf(refreshAt ?: deadline, deadline)
                true
            }
            // Retain departing rows only for display, using the current catalog's order, metadata and pins.
            val retained = visible.mapTo(mutableSetOf()) { it.str("id") }
            val rows = if (previous.all { it.str("id") in retained }) visible else {
                previous.mapTo(retained) { it.str("id") }
                others.filter { it.str("id") in retained }
            }
            return ConversationPage(visible, others.size > visible.size, pinned, refreshAt, rows)
        }

        fun page(limit: Int = ConversationBatchSize): ConversationPage {
            if (limit == ConversationBatchSize && query.isBlank() && filter.isEmpty()) return recent
            return ConversationPage(matches.subList(0, minOf(limit, matches.size)), matches.size > limit)
        }
    }

    private fun firstPage(): ConversationPage {
        val recent = IntArray(ConversationBatchSize)
        var count = 0
        for (i in sessions.indices) {
            if (count == recent.size && times[i] <= times[recent.last()]) continue
            if (count < recent.size) count++
            var position = count - 1
            while (position > 0 && times[recent[position - 1]] < times[i]) {
                recent[position] = recent[position - 1]
                position--
            }
            recent[position] = i
        }
        return ConversationPage(List(count) { sessions[recent[it]] }, sessions.size > count)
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

internal enum class ConversationSignal(val description: String) {
    Approval("Approval needed"), Reply("Reply needed"), Input("Input needed"),
    Working("Working"), Finished("Finished while away"), Sail("Deletion countdown")
}

internal fun conversationSignal(waitingFor: String, working: Boolean, unseen: Boolean, expiring: Boolean = false) =
    when (waitingFor) {
        "permission" -> ConversationSignal.Approval
        "question" -> ConversationSignal.Reply
        "bash_prompt" -> ConversationSignal.Input
        else -> when {
            working -> ConversationSignal.Working
            unseen -> ConversationSignal.Finished
            expiring -> ConversationSignal.Sail
            else -> null
        }
    }

@Composable
private fun SignalSlot(signal: ConversationSignal?, expiry: TimeMark?, active: Boolean, titleColor: Color) {
    @Composable fun icon(shown: ConversationSignal?, deadline: TimeMark?) {
        Box(Modifier.size(if (shown == null) 12.dp else 48.dp, 36.dp), contentAlignment = Alignment.Center) {
            when (shown) {
                ConversationSignal.Working -> LoadingBuoy(titleColor, active = active)
                ConversationSignal.Finished -> AnimatedSignal(Res.drawable.session_anchor, Sand, Modifier.size(32.dp), active)
                ConversationSignal.Sail -> AnimatedSignal(Res.drawable.session_sail, MaterialTheme.colorScheme.onSurfaceVariant,
                    Modifier.size(36.dp), active, deadline)
                null -> Unit
                else -> AnimatedSignal(Res.drawable.session_hand, Coral, Modifier.size(32.dp), active)
            }
        }
    }
    if (!active || LocalReducedMotion.current) return icon(signal, expiry)
    AnimatedContent(signal to expiry, contentKey = { it.first }, contentAlignment = Alignment.CenterStart,
        transitionSpec = {
            val enter = when {
                initialState.first == null -> fadeIn(tween(255, 185)) + scaleIn(tween(480), .58f) +
                    slideInHorizontally(tween(480)) { -it * 22 / 48 } + slideInVertically(tween(440, 100)) { it * 13 / 36 }
                else -> fadeIn(tween(200)) + slideInVertically(tween(200)) { -it / 4 }
            }
            val exit = if (targetState.first == null) fadeOut(tween(125, 120)) + slideOutVertically(tween(245)) { it }
                else fadeOut(tween(200)) + slideOutVertically(tween(200)) { it / 4 }
            (enter togetherWith exit).using(SizeTransform(clip = false) { start, end ->
                if (start.width > end.width) tween(180, 150) else tween(480)
            })
        }) { (shown, deadline) -> icon(shown, deadline) }
}

@Composable
internal fun ConversationEllipsis() {
    val color = LocalContentColor.current
    Canvas(Modifier.size(20.dp)) {
        for (i in -1..1) drawCircle(color, 1.6.dp.toPx(), center + Offset(i * 6.dp.toPx(), 0f))
    }
}

// Keep the clock outside LazyColumn so scrolling or a new catalog cannot restart an exit.
@Composable
internal fun compactExit(finished: () -> Unit): Modifier {
    val opacity = remember { Animatable(1f) }
    val height = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        opacity.animateTo(0f, tween(1250, easing = LinearEasing))
        height.animateTo(0f, tween(1250))
        finished()
    }
    return Modifier.layout { measurable, constraints ->
        val row = measurable.measure(constraints)
        layout(row.width, (row.height * height.value).roundToInt()) { row.place(0, 0) }
    }.graphicsLayer { alpha = opacity.value }
}

@Composable
internal fun ConversationRow(item: Record, activity: Record, current: Boolean, attached: Boolean, busy: Boolean, shared: Boolean, pinned: Boolean, saving: Boolean,
                             animate: Boolean, open: () -> Unit, togglePin: (() -> Unit)?, rename: () -> Unit,
                             editTags: () -> Unit, delete: () -> Unit, checked: Boolean? = null, expiry: TimeMark? = null,
                             exit: Modifier? = null) {
    val modifier = exit ?: Modifier
    val title = item.str("title").ifBlank { "Untitled conversation" }
    val elsewhere = !attached && activity.str("openedBy").isNotEmpty()
    val temporary = item.flag("ephemeral")
    val signal = conversationSignal(activity.str("waitingFor"), activity.flag("working") || busy,
        !attached && !elsewhere && item.flag("unseenCompletion"), temporary && !attached && !elsewhere && expiry != null)
    val status = listOfNotNull(if (temporary) "Temporary chat" else null, if (elsewhere) "Open in ${activity.str("openedBy")}" else null,
        signal?.description).joinToString(" · ")
    val canOpen = !saving && exit == null && (!elsewhere || shared)
    val canEdit = !saving && exit == null && !elsewhere
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val titleColor = if (elsewhere) secondary else MaterialTheme.colorScheme.onSurface
    if (checked != null) {
        Surface(modifier, shape = CompactShape, color = if (checked) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f) else Color.Transparent) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(checked, enabled = !saving && exit == null && (checked || !elsewhere), role = Role.Checkbox, onValueChange = { open() })
                .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Checkbox(checked, onCheckedChange = null, enabled = !saving && (checked || !elsewhere),
                    colors = CheckboxDefaults.colors(checkedColor = Color.White, checkmarkColor = Ink))
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    color = titleColor)
            }
        }
        return
    }
    // Don't create an animated popup for every row when scrolling. Keep it through dismissal.
    var menu by remember(item.str("id"), canEdit) { mutableStateOf<Boolean?>(null) }
    Surface(modifier, shape = CompactShape, color = if (current) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f) else Color.Transparent) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            selected = current
            if (status.isNotEmpty()) stateDescription = status
        }
            .clickable(enabled = canOpen, onClick = open), verticalAlignment = Alignment.CenterVertically) {
            SignalSlot(signal, expiry, animate, titleColor)
            if (temporary) ChatIcon.TemporaryChat.Draw(secondary, Modifier.padding(end = 6.dp).size(16.dp))
            Text(title, Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                color = titleColor)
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
                IconButton({ menu = true }, Modifier.semantics { contentDescription = "More actions: $title" }, enabled = canEdit,
                    colors = if (exit == null) IconButtonDefaults.iconButtonColors() else
                        IconButtonDefaults.iconButtonColors(disabledContentColor = LocalContentColor.current)) {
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
