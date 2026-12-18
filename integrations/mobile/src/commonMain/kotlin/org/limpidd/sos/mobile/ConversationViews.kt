package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun SideConversationScreen(state: MobileState, controller: MobileController, initialId: String, initialText: String,
                                    locate: (String, String) -> Unit) {
    var id by remember(state.sessionId) { mutableStateOf(initialId) }
    val drafts = remember(state.sessionId) { mutableStateMapOf<String, String>(initialId to initialText) }
    val listing = remember(state.sessionId) { LoadState<Record>() }
    val send = remember(state.sessionId) { LoadState<Unit>() }
    val scope = rememberCoroutineScope()
    var waitingFor by remember(state.sessionId) { mutableStateOf("") }
    val available = state.canCompose && state.sessionId.isNotBlank()
    LaunchedEffect(available, state.sessionId) {
        if (available) listing.run { controller.ask("btw.list", "sessionId" to state.sessionId) }
    }
    LaunchedEffect(state.threads, state.connected, waitingFor) {
        if (!state.connected || waitingFor in state.threads) waitingFor = ""
    }
    val threads = state.threads.values.filterNot { it.branch.flag("review") }.sortedBy { it.branch.str("id").substringAfterLast('-').toIntOrNull() ?: 0 }
    val selected = state.threads[id]?.takeUnless { it.branch.flag("review") }
    val running = waitingFor.isNotBlank() || selected?.branch?.str("status") == "running"
    val text = drafts[id].orEmpty()
    val rows = remember(selected) { project(selected?.messages.orEmpty()) }
    val list = key(id) { rememberLazyListState() }
    FollowLatest(list, true, rows.lastOrNull()?.key, rows.size)
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Panel {
            Section("Side conversations", "Read-only questions use a frozen context. Replies do not enter Discussion.")
            var picking by remember { mutableStateOf(false) }
            FlowActions {
                Box {
                    OutlinedButton(onClick = { picking = true }, enabled = !send.busy) { Text(id.ifBlank { "New side conversation" }) }
                    DropdownMenu(picking, { picking = false }) {
                        DropdownMenuItem(text = { Text("New side conversation") }, onClick = { id = ""; picking = false })
                        for (item in threads) DropdownMenuItem(text = { Text("${item.branch.str("id")} · ${item.branch.str("status")}") }, onClick = { id = item.branch.str("id"); picking = false })
                    }
                }
                selected?.branch?.takeIf { it.str("anchor").isNotEmpty() }?.let { branch ->
                    TextButton(onClick = { locate(branch.str("anchor"), branch.str("pageAnchor")) }) { Text("Show in Discussion") }
                }
            }
        }
        if (listing.busy) Progress("Loading side conversations…")
        Failure(listing.error)
        Failure(send.error)
        selected?.branch?.str("error")?.let { Failure(it) }
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item(key = "intro") {
                if (selected == null && !running) Muted(if (id.isEmpty()) "Ask a new question, or choose an existing side conversation." else "This branch is not available on the current session.")
            }
            items(rows, key = { it.key }) { row -> if (row is MessageRow) MessageCard(row) }
        }
        if (selected?.retry?.isNotEmpty() == true) RetryNotice(selected.retry)
        else if (running) Progress("Answering side question…", Lagoon)
        if (!available) Muted("Open a live conversation with at least one message to use side conversations.")
        Field("Side question", text, { drafts[id] = it }, lines = 2)
        Button(onClick = {
            val target = id
            scope.launch { send.run {
                val reply = controller.ask("btw.send", "sessionId" to state.sessionId, "branchId" to target, "text" to text)
                require(reply.kind == "btw.accepted" && reply.str("branchId").isNotBlank()) { "Unexpected side conversation response." }
                val assigned = reply.str("branchId")
                val next = drafts[target].orEmpty().takeUnless { it == text }.orEmpty()
                drafts.remove(target); if (next.isNotBlank()) drafts[assigned] = next
                waitingFor = assigned
                id = assigned
            } }
        }, enabled = available && (id.isEmpty() || selected != null) && text.isNotBlank() && !send.busy && !running,
            modifier = Modifier.padding(bottom = 8.dp)) { Text("Ask") }
    }
}

@Composable
internal fun ParentScreen(state: MobileState, controller: MobileController, back: () -> Unit,
                          reading: MutableState<Pair<String, String>?>, onSessions: () -> Unit) {
    val page = remember(state.discussionId) { LoadState<HistoryPage>() }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val preview = remember(state.discussionId) { mutableStateMapOf<Pair<String, Int?>, Record>() }
    val available = state.connected && state.implementationView && !state.historyBusy
    LaunchedEffect(available, state.discussionId) {
        if (available && page.value == null) page.run { controller.parentHistory() }
    }
    val result = page.value
    val rows = remember(result) { project(result?.messages.orEmpty()) }
    val subsessions = rememberSubsessions(rows)
    val parent = rememberSaveableStateHolder()
    reading.value?.let { selection ->
        SubsessionReader(selection, subsessions, state, controller, state.discussionId, onSessions) { reading.value = null }
        return
    }
    val bounds = result?.page ?: emptyRecord
    fun load(direction: String, cursor: String = "") {
        scope.launch {
            val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index in 1..rows.size }
            page.run {
                val next = controller.parentHistory(direction, cursor)
                val retained = project(next.messages).indexOfFirst { it.key == anchor?.key }
                list.requestScrollToItem(if (retained >= 0 && direction in setOf("before", "after")) retained + 1 else 0,
                    if (retained >= 0) -(anchor?.offset ?: 0).coerceAtMost(0) else 0)
                next
            }
        }
    }
    val parentState = state.copy(groupDetails = emptyMap(), itemDetails = emptyMap(), manualApprovals = emptyMap(), decisions = emptyMap(), detailsEpoch = 0)
    parent.ParentTimeline(list, Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item(key = "preview-header") {
            Panel(Modifier.padding(bottom = 10.dp)) {
                Section(result?.session?.str("title").orEmpty().ifBlank { "Discussion preview" }, "Read only. Finish the current implementation to resume editing Discussion.")
                FlowActions {
                    TextButton(onClick = back) { Text("Return to Implement") }
                    if (bounds.flag("hasOlder")) TextButton(onClick = { load("before", bounds.str("first")) }, enabled = available && !page.busy) { Text("Earlier messages") }
                }
                if (page.busy) Progress("Loading Discussion…")
                Failure(page.error)
                if (page.error.isNotEmpty()) TextButton(onClick = { load("latest") }, enabled = available && !page.busy) { Text("Retry") }
            }
        }
        itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
            TimelineGap(rows.getOrNull(index - 1), row)
            when (row) {
                is MessageRow -> MessageCard(row) { ObjectiveAt(row.record.str("id"), parentState, controller, readonly = true) }
                is ActivityRow -> {
                    ActivityCard(row, parentState, controller, mutable = false, details = { group, index ->
                        preview[group to index] ?: controller.parentActivity(group, index).also { preview[group to index] = it }
                    })
                }
            }
            subsessions[row.key]?.let { SubsessionDrawer(row.mode, it) { selection -> reading.value = selection } }
        }
        if (bounds.flag("hasNewer")) item(key = "preview-later") {
            FlowActions {
                TextButton(onClick = { load("after", bounds.str("last")) }, enabled = available && !page.busy) { Text("Later messages") }
                Button(onClick = { load("latest") }, enabled = available && !page.busy) { Text("Back to latest") }
            }
        }
    }
}
