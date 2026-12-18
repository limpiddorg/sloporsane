package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

// One drawer per turn, even if assistant text splits the activity into multiple groups.
internal fun subsessionGroups(rows: List<TimelineRow>): Map<String, Record> = buildMap {
    var pending: Record? = null
    for (row in rows) {
        if (row is MessageRow && row.record.str("role") == "user") {
            pending = row.record.obj("subsessions").takeIf { it.items("items").isNotEmpty() }
        } else if (row is ActivityRow && pending != null && (row.items.isNotEmpty() || (row.summary.int("count") ?: 0) > 0)) {
            put(row.key, pending)
            pending = null
        }
    }
}

@Composable
internal fun SubsessionDrawer(mode: String, summary: Record, read: (Pair<String, String>) -> Unit) {
    val turn = summary.str("turn")
    val items = summary.items("items")
    val active = summary.flag("running")
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    var expanded by rememberSaveable(turn) { mutableStateOf(false) }
    val delta by produceState(0L, summary) {
        val mark = TimeSource.Monotonic.markNow()
        value = 0L
        while (active) {
            delay(250)
            value = mark.elapsedNow().inWholeMilliseconds
        }
    }
    fun metrics(row: Record): String {
        val elapsed = (row.long("duration_ms") ?: 0L) + if (row.flag("running")) delta else 0L
        val messages = row.int("messages") ?: 0
        return "${duration(elapsed)} • $messages " + if (messages == 1) "message" else "messages"
    }
    TimelineHeader(mode, active, expanded, color, { expanded = !expanded }) {
        if (active) LoadingBuoy(color)
        val count = if (items.size == 1) "1 subsession" else "${items.size} subsessions"
        Muted("$count • ${metrics(summary)}")
    }
    if (expanded) Column(Modifier.fillMaxWidth().activityBody()) {
        val names = remember(items) { items.associate { it.str("id") to it.str("name") } }
        items.forEach { item ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val parent = names[item.str("parentId")]
                val label = if (parent == null) item.str("name") else "$parent › ${item.str("name")}"
                Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                Muted(metrics(item))
                TextButton(onClick = { read(turn to item.str("id")) }) { Text("Read") }
            }
        }
    }
}

@Composable
internal fun SubsessionReader(selection: Pair<String, String>?, groups: Map<String, Record>, state: MobileState,
                              controller: MobileController, session: String, back: () -> Unit) {
    val (turn, id) = selection ?: return
    val summary = groups.values.firstOrNull { it.str("turn") == turn } ?: return
    val item = summary.items("items").firstOrNull { it.str("id") == id } ?: return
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
                if (!list.canScrollForward) list.requestScrollToItem(rows.size)
                rows
            }
        }
    }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = back) { Text("Back") }
                    Text(item.str("name"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Failure(load.error)
                if (load.busy && load.value == null) Progress("Loading subsession…")
                val rows = load.value.orEmpty()
                LazyColumn(Modifier.fillMaxSize(), state = list) {
                    itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                        TimelineGap(rows.getOrNull(index - 1), row)
                        when (row) {
                            is MessageRow -> MessageCard(row, child = true)
                            is ActivityRow -> ActivityCard(row, state, controller, mutable = false,
                                active = index == rows.lastIndex && item.flag("running"))
                        }
                    }
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
    }
}
