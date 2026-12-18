package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal fun subsessionGroups(rows: List<TimelineRow>, latest: Boolean = true): Map<String, Record> = buildMap {
    var start = 0
    for (end in 1..rows.size) {
        val next = rows.getOrNull(end)
        if (next != null && !(next is MessageRow && next.record.str("role") == "user")) continue
        val turn = rows.subList(start, end)
        start = end
        val summary = (turn.firstOrNull { it is MessageRow } as? MessageRow)?.record?.obj("subsessions") ?: continue
        val items = summary.items("items").associateBy { it.str("id") }
        if (items.isEmpty()) continue
        val drawers = summary.items("drawers")
        if (drawers.isEmpty()) {
            // Legacy journals did not record where a child finished.
            val target = if (summary.flag("running")) turn.last() else turn.firstOrNull {
                it is ActivityRow && (it.items.isNotEmpty() || (it.summary.int("count") ?: 0) > 0)
            }
            if (target != null) put(target.key, summary)
        }
        for (drawer in drawers) {
            val after = drawer.str("after")
            val children = drawer.words("ids").mapNotNull { id ->
                val item = items[id] ?: return@mapNotNull null
                val parent = items[item.str("parentId")] ?: return@mapNotNull item
                JsonObject(item + obj("parentName" to parent.str("name")))
            }
            val follow = latest && drawer.flag("running") && children.all { it.flag("running") }
            val target = if (follow) turn.last() else turn.lastOrNull {
                it.key == after || it is MessageRow && it.record.str("id") == after
            } ?: continue
            if (children.isNotEmpty()) put(target.key, JsonObject(drawer + obj("turn" to summary.str("turn"), "items" to children)))
        }
    }
}

// Keep the receipt time outside lazy rows: opening the reader or scrolling a drawer
// out of view must not restart a running clock.
internal class SubsessionGroup(val summary: Record, val expanded: List<MutableState<Boolean>>,
                               val received: TimeMark = TimeSource.Monotonic.markNow()) {
    fun started(item: Record) = received - (item.long("duration_ms") ?: 0L).milliseconds
}

@Composable
internal fun rememberSubsessions(rows: List<TimelineRow>, latest: Boolean = true): Map<String, SubsessionGroup> {
    val groups = remember(rows, latest) { subsessionGroups(rows, latest) }
    return groups.mapValues { (_, summary) ->
        val turn = summary.str("turn")
        // Keep expansion with the children so both halves of an open drawer stay open.
        val expanded = summary.items("items").map { item ->
            key(turn, item.str("id")) { rememberSaveable { mutableStateOf(false) } }
        }
        key(turn, summary.str("after")) { remember(summary) { SubsessionGroup(summary, expanded) } }
    }
}

// Save the parent's lazy item state while the child occupies the conversation area.
@Composable
internal fun SaveableStateHolder.ParentTimeline(state: LazyListState, modifier: Modifier, contentPadding: PaddingValues,
                                               content: LazyListScope.() -> Unit) {
    SaveableStateProvider("parent") {
        LazyColumn(modifier, state = state, contentPadding = contentPadding, content = content)
    }
}

@Composable
internal fun SubsessionDrawer(mode: String, group: SubsessionGroup, read: (Pair<String, String>) -> Unit) {
    val summary = group.summary
    val turn = summary.str("turn")
    val items = summary.items("items")
    val active = summary.flag("running")
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val expanded = group.expanded.any { it.value }
    val delta by produceState(group.received.elapsedNow().inWholeMilliseconds, group) {
        while (active) {
            value = group.received.elapsedNow().inWholeMilliseconds
            delay(250)
        }
    }
    fun metrics(row: Record): String {
        val elapsed = (row.long("duration_ms") ?: 0L) + if (row.flag("running")) delta else 0L
        val messages = row.int("messages") ?: 0
        return "${duration(elapsed)} • $messages " + if (messages == 1) "message" else "messages"
    }
    TimelineHeader(mode, active, expanded, color, { group.expanded.forEach { it.value = !expanded } }) {
        Muted("Subsessions")
        if (active) LoadingBuoy(color)
        val count = if (items.size == 1) "1 subsession" else "${items.size} subsessions"
        Muted("• $count • ${metrics(summary)}")
    }
    if (expanded) Column(Modifier.fillMaxWidth().padding(start = timelineIndent(mode) + 6.dp).activityBody()) {
        items.forEach { item ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val parent = item.str("parentName")
                    val label = if (parent.isEmpty()) item.str("name") else "$parent › ${item.str("name")}"
                    Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                    if (item.flag("running")) LoadingBuoy(color)
                    Muted("• ${metrics(item)}")
                }
                ConnectionAction("Read", true) { read(turn to item.str("id")) }
            }
        }
    }
}

@Composable
internal fun SubsessionReader(selection: Pair<String, String>, groups: Map<String, SubsessionGroup>, state: MobileState,
                              controller: MobileController, session: String, onSessions: () -> Unit,
                              openFile: ((String) -> Unit)? = null, back: () -> Unit) {
    val (turn, id) = selection
    val group = groups.values.firstOrNull { group ->
        group.summary.str("turn") == turn && group.summary.items("items").any { it.str("id") == id }
    }
    val item = group?.summary?.items("items")?.firstOrNull { it.str("id") == id }
    if (item == null) {
        LaunchedEffect(Unit) { back() }
        return
    }
    val running = item.flag("running")
    val started = group.started(item)
    val list = rememberLazyListState()
    val load = remember(selection) { LoadState<List<TimelineRow>>() }
    val revision by rememberUpdatedState(item.int("revision"))
    LaunchedEffect(session, selection) {
        val projection = TimelineProjection()
        var records = emptyList<Record>()
        // Coalesce updates while an earlier transfer is still in flight.
        snapshotFlow { revision }.collect {
            load.run {
                records = records + controller.subsession(session, turn, id, records.size)
                val rows = projection.update(records)
                if (!list.canScrollForward) list.requestScrollToItem(rows.size + 1)
                rows
            }
        }
    }
    val rows = load.value.orEmpty()
    val background = MaterialTheme.colorScheme.background
    val fade = remember(background) { Brush.verticalGradient(0f to background, .7f to background, 1f to background.copy(alpha = 0f)) }
    val markdown = remember(selection) { MarkdownCache() }
    val headerHeight = 104.dp
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(background, WorkspaceBottom)))
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 832.dp).fillMaxWidth(), state = list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = headerHeight, bottom = 72.dp)) {
            item {
                Failure(load.error)
                if (load.busy && load.value == null) Progress("Loading subsession…")
            }
            itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                TimelineGap(rows.getOrNull(index - 1), row)
                when (row) {
                    is MessageRow -> MessageCard(row, markdown, openFile, child = true)
                    is ActivityRow -> ActivityCard(row, state, controller, mutable = false,
                        active = index == rows.lastIndex && running, turnStart = started)
                }
            }
            item(key = "pending:activity") {
                if (running && rows.lastOrNull() !is ActivityRow) ActivityCard(
                    ActivityRow("pending:activity", mode = rows.lastOrNull()?.mode.orEmpty()), state, controller,
                    mutable = false, active = true, turnStart = started)
            }
        }
        Column(Modifier.widthIn(max = 832.dp).fillMaxWidth().height(headerHeight).background(fade).padding(top = 4.dp)) {
            Row(Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                ConversationMenu(onSessions)
                TextButton(onClick = back) {
                    ChatIcon.Back.Draw(LocalContentColor.current)
                    Spacer(Modifier.width(5.dp))
                    Text("Back")
                }
            }
            Text(item.str("name"), Modifier.padding(horizontal = 16.dp), maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
        }
        if (running) LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.align(Alignment.BottomEnd)
            .padding(end = 16.dp, bottom = 24.dp).size(42.dp, 32.dp).semantics { contentDescription = "Subsession running" })
    }
}
