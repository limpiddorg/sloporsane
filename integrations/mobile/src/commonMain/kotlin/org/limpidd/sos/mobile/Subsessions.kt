package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal inline fun forEachSubsessionTurn(rows: List<TimelineRow>, visit: (List<TimelineRow>, Record) -> Unit) {
    var start = 0
    for (end in 1..rows.size) {
        val next = rows.getOrNull(end)
        if (next != null && !next.startsTurn) continue
        val turn = rows.subList(start, end)
        start = end
        // A history page can start mid-turn, with the original summary on its first retained row.
        val first = when (val row = turn.first()) {
            is MessageRow -> row.record
            is ActivityRow -> row.summary
        }
        if ("subsessions" in first) visit(turn, first.obj("subsessions"))
    }
}

internal fun List<TimelineRow>.drawerTarget(after: String, follow: Boolean): String? =
    if (follow) last().key else lastOrNull { it.key == after || it is MessageRow && it.record.str("id") == after }?.key

internal fun subsessionGroups(rows: List<TimelineRow>, latest: Boolean = true): Map<String, Record> = buildMap {
    forEachSubsessionTurn(rows) { turn, summary ->
        val items = summary.items("items").associateBy { it.str("id") }
        if (items.values.none { it.str("parentId").isEmpty() }) return@forEachSubsessionTurn
        val drawers = summary.items("drawers")
        if ("drawers" !in summary) {
            // Legacy journals did not record where a child finished.
            val target = if (summary.flag("running")) turn.last() else turn.firstOrNull {
                it is ActivityRow && (it.items.isNotEmpty() || (it.summary.int("count") ?: 0) > 0)
            }
            if (target != null) put(target.key, summary)
        }
        for (drawer in drawers) {
            val after = drawer.str("after")
            val children = drawer.words("ids").mapNotNull(items::get)
            val roots = children.filter { it.str("parentId").isEmpty() }
            if (roots.isEmpty()) continue
            // A finished descendant stays with its running root as the turn advances.
            val follow = latest && drawer.flag("running") && roots.all { it.flag("running") }
            val target = turn.drawerTarget(after, follow) ?: continue
            put(target, JsonObject(drawer + obj("turn" to summary.str("turn"), "items" to children, "flows" to summary["flows"])))
        }
    }
}

// Keep the receipt time outside lazy rows: opening the reader or scrolling a drawer
// out of view must not restart a running clock.
internal class SubsessionGroup(val summary: Record, val children: Map<String, List<Record>>,
                               val expanded: List<MutableState<Boolean>>,
                               val branches: Map<String, MutableState<Boolean>>,
                               val received: TimeMark = TimeSource.Monotonic.markNow()) {
    val roots = children.getValue("")
}

private data class ExpansionKey(val turn: String, val id: String, val branch: Boolean)

@Composable
internal fun rememberSubsessions(rows: List<TimelineRow>, latest: Boolean = true): Map<String, SubsessionGroup> {
    val groups = remember(rows, latest) { subsessionGroups(rows, latest) }
    // Keep all toggles at the same Compose level so moving between drawers preserves them.
    val toggles = remember(groups) {
        groups.values.flatMap { summary ->
            summary.items("items").map { item ->
                val parent = item.str("parentId")
                ExpansionKey(summary.str("turn"), parent.ifEmpty { item.str("id") }, branch = parent.isNotEmpty())
            }
        }.distinct()
    }.associateWith { key(it) { rememberSaveable { mutableStateOf(false) } } }
    return groups.mapValues { (_, summary) ->
        val turn = summary.str("turn")
        val children = remember(summary) { summary.items("items").groupBy { it.str("parentId") } }
        val expanded = children.getValue("").map { item ->
            toggles.getValue(ExpansionKey(turn, item.str("id"), branch = false))
        }
        // A root joining an open drawer must also stay open if it later splits off.
        SideEffect { if (expanded.any { it.value }) expanded.forEach { it.value = true } }
        val branches = (children.keys - "").associateWith { id ->
            toggles.getValue(ExpansionKey(turn, id, branch = true))
        }
        key(turn, summary.str("after")) { remember(summary) { SubsessionGroup(summary, children, expanded, branches) } }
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
        val count = if (group.roots.size == 1) "1 subsession" else "${group.roots.size} subsessions"
        Muted("• $count • ${metrics(summary)}")
    }
    if (expanded) Column(Modifier.fillMaxWidth().padding(start = timelineIndent(mode) + 6.dp).activityBody()) {
        SubsessionRows(group, group.roots, 0, ::metrics, read)
    }
}

@Composable
private fun SubsessionRows(group: SubsessionGroup, items: List<Record>, depth: Int, metrics: (Record) -> String,
                           read: (Pair<String, String>) -> Unit) {
    for (item in items) key(item.str("id")) {
        val id = item.str("id")
        val branch = group.branches[id]
        val expanded = branch?.value == true
        val toggle = if (branch == null) Modifier else Modifier.clickable(role = Role.Button) { branch.value = !expanded }
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
        // Limit indentation, not nesting, so names and Read still fit on a narrow phone.
        Row(Modifier.fillMaxWidth().padding(start = (depth.coerceAtMost(4) * 12).dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp).then(toggle), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (branch != null) Chevron(MaterialTheme.colorScheme.onSurfaceVariant, if (expanded) 0f else -90f)
                else Spacer(Modifier.width(14.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.str("name"), Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall)
                        if (item.flag("running")) LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Muted(metrics(item))
                }
            }
            ConnectionAction("Read", true) { read(group.summary.str("turn") to id) }
        }
        if (expanded) SubsessionRows(group, group.children.getValue(id), depth + 1, metrics, read)
    }
}

internal class SubsessionNavigation {
    var selection by mutableStateOf<Pair<String, String>?>(null)
    var job by mutableStateOf<Pair<String, String>?>(null)
    val active get() = job ?: selection

    fun back() {
        if (job != null) job = null else selection = null
    }
}

@Composable
internal fun SubsessionReader(reading: SubsessionNavigation, drawers: TurnDrawers, state: MobileState,
                              controller: MobileController, session: String, onSessions: () -> Unit,
                              workspaceFiles: Boolean = false, desktop: DesktopViewer? = null, jobPage: Boolean = false) {
    val selection = (if (jobPage) reading.job else reading.selection) ?: return
    val (turn, id) = selection
    val source = drawers.reader(turn, id)
    if (source == null) {
        LaunchedEffect(selection) {
            reading.job = null
            if (!jobPage) reading.selection = null
        }
        return
    }
    val item = source.item
    val running = item.flag("running")
    val started = source.received - (item.long("duration_ms") ?: 0L).milliseconds
    val list = rememberLazyListState()
    val load = remember(selection) { LoadState<List<Record>>() }
    val revision by rememberUpdatedState(if (reading.active == selection) item.int("revision") ?: 0 else null)
    LaunchedEffect(session, selection) {
        // While reading a job, retain the caller but defer its transcript updates until Back.
        snapshotFlow { revision }.filterNotNull().distinctUntilChanged().collect {
            load.run {
                val records = load.value.orEmpty()
                records + controller.subsession(session, turn, id, records.size)
            }
        }
    }
    val records = load.value.orEmpty()
    // Graph updates need not change the caller's transcript revision.
    val flows = remember(records, source.flows) { childFlows(records, turn, id, source.flows) }
    val boundaries = remember(flows) { flows.mapNotNull { it.afterOffset }.toSet() }
    val projection = remember(selection, boundaries) { TimelineProjection(splitAfter = boundaries) }
    val rows = projection.update(records)
    val nested = rememberDrawers(emptyMap(), flows.groupBy(projection::flowTarget))
    FollowLatest(list, true, rows.lastOrNull()?.key, rows.size + 2 + (desktop?.rowCount ?: 0))
    val history = rememberSaveableStateHolder()
    if (!jobPage && reading.job != null) {
        SubsessionReader(reading, nested, state, controller, session, onSessions,
            workspaceFiles = workspaceFiles && reading.job?.first == turn, jobPage = true)
        return
    }
    val background = MaterialTheme.colorScheme.background
    val fade = remember(background) { Brush.verticalGradient(0f to background, .7f to background, 1f to background.copy(alpha = 0f)) }
    val markdown = remember(selection) { MarkdownCache() }
    val files = if (workspaceFiles) rememberConversationFiles(state, controller) else null
    val open = if (files != null) turnFileViewer(state, controller, rows, markdown, child = true, files = files) else null
    val headerHeight = 104.dp
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(background, WorkspaceBottom)))
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)), contentAlignment = Alignment.TopCenter) {
        history.ParentTimeline(list, Modifier.widthIn(max = 832.dp).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = headerHeight, bottom = 72.dp)) {
            item {
                Failure(load.error)
                if (load.busy && load.value == null) Progress("Loading subsession…")
            }
            itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                TimelineGap(rows.getOrNull(index - 1), row)
                when (row) {
                    is MessageRow -> MessageCard(row, markdown, open?.let { show ->
                        WorkspaceLinks { link -> show(row.key, link.offset, null) }
                    }, child = true, files = files)
                    is ActivityRow -> ActivityCard(row, state, controller, mutable = false,
                        active = index == rows.lastIndex && running, turnStart = started)
                }
                nested.After(row) { reading.job = it }
            }
            item(key = "pending:activity") {
                val tail = rows.lastOrNull()
                if (running && tail !is ActivityRow && !nested.runningAfter(tail?.key.orEmpty())) ActivityCard(
                    ActivityRow("pending:activity", mode = tail?.mode.orEmpty()), state, controller,
                    mutable = false, active = true, turnStart = started)
                if (tail == null) nested.After(null) { reading.job = it }
            }
            if (desktop != null) desktopRows(desktop, rows.lastOrNull()?.mode.orEmpty())
            item(key = "history-end") { Spacer(Modifier.height(0.dp)) }
        }
        Column(Modifier.widthIn(max = 832.dp).fillMaxWidth().height(headerHeight).background(fade).padding(top = 4.dp)) {
            Row(Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                ConversationMenu(onSessions)
                TextButton(onClick = reading::back) {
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
