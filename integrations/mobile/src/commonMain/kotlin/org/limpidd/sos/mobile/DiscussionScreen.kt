@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

@Composable
internal fun DiscussionScreen(
    state: MobileState,
    controller: MobileController,
    command: (String) -> Boolean,
    onParent: () -> Unit,
    onSide: (String) -> Unit,
    onPickSkills: () -> Unit,
    onConnect: () -> Unit,
    onSessions: () -> Unit,
    incomingSkill: String,
    consumeSkill: () -> Unit,
    locate: Pair<String, String>?,
    consumeLocate: () -> Unit,
) {
    var showStop by remember { mutableStateOf(false) }
    var pace by remember(state.sessionId) { mutableStateOf<(String) -> Unit>({}) }
    var choosingPace by remember(state.sessionId) { mutableStateOf(false) }
    var expandDraft by remember(state.sessionId) { mutableStateOf(false) }
    var confirmResend by remember { mutableStateOf(false) }
    var seek by remember { mutableStateOf<Record?>(null) }
    val seeking = remember { LoadState<Record>() }
    val rows = remember(state.records) { project(state.records) }
    val list = key(state.sessionId) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val lastAnswer = rows.filterIsInstance<MessageRow>().lastOrNull { it.record.str("role") == "assistant" }?.text.orEmpty()
    var forceJump by remember(state.sessionId) { mutableIntStateOf(0) }
    val extras = if (state.unconfirmed != null || state.queued != null || state.busy || state.retry.isNotEmpty() || state.uncertainSend) 1 else 0
    val bottom = 1 + rows.size + extras + if (state.latest) 0 else 1
    FollowLatest(list, state.latest, rows.lastOrNull()?.key, bottom - 1, forceJump)

    LaunchedEffect(incomingSkill) {
        if (incomingSkill.isNotEmpty()) {
            val text = state.draft.text.trimStart()
            val chain = leadingSkills(text, state.info.items("skills"))
            if (chain.size < 6) {
                controller.editDraft(listOf(chain.joinToString(" "), incomingSkill, text.dropSkillPrefix(chain)).filter(String::isNotEmpty).joinToString(" "))
            } else controller.error("You can invoke up to six leading skills.")
            consumeSkill()
        }
    }

    LaunchedEffect(locate, state.historyBusy, state.connected) {
        val (anchor, pageAnchor) = locate ?: return@LaunchedEffect
        if (state.historyBusy || !state.connected) return@LaunchedEffect
        consumeLocate()
        controller.task {
            fun locateRow() = project(controller.state.value.records).indexOfFirst { row ->
                row.key == anchor || row is MessageRow && row.record.str("id") in listOf(anchor, pageAnchor)
            }
            if (locateRow() < 0 && pageAnchor.isNotEmpty()) controller.loadPage("before", pageAnchor)
            val index = locateRow()
            if (index >= 0) list.requestScrollToItem(index + 1)
        }
    }

    fun page(direction: String, anchor: String? = null) {
        controller.task {
            val anchorItem = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index in 1..rows.size }
            controller.loadPage(direction, anchor)
            val after = project(controller.state.value.records)
            val index = after.indexOfFirst { it.key == anchorItem?.key }.takeIf { direction in setOf("before", "after") && it >= 0 }
            when {
                index != null -> list.requestScrollToItem(index + 1, -(anchorItem?.offset ?: 0).coerceAtMost(0))
                direction == "latest" -> forceJump++
                direction == "at" || direction == "before" -> list.requestScrollToItem(0)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "header") {
                Panel(color = Ink) {
                    Section(state.session.str("title").ifBlank { when {
                        state.unavailableSession.isNotEmpty() -> "Conversation not attached"
                        state.implementationView -> "Implementation planning"
                        else -> "New conversation"
                    } })
                    val workspace = state.info.str("workspace").ifEmpty { state.session.str("workspace") }
                    if (workspace.isNotEmpty()) Muted(workspace)
                    if (!state.connected && !state.connecting) TextButton(onClick = onConnect) { Text("Reconnect or choose a daemon") }
                    if (state.unavailableSession.isNotEmpty()) {
                        Muted("Any unsent draft stays with its original session. Resume it or explicitly start a new conversation.")
                        FlowActions {
                            TextButton(onClick = controller::retry, enabled = !state.connecting) { Text("Retry reattachment") }
                            TextButton(onClick = onSessions, enabled = state.connected) { Text("Choose a session") }
                        }
                    }
                    if (state.implementationView) {
                        FlowActions {
                            TextButton(onClick = onParent) { Text("Discussion preview") }
                            if (!state.constructing) TextButton(onClick = { controller.task { controller.switchImplementation() } }, enabled = !state.busy) { Text("Back to discussion") }
                        }
                    } else if (state.info.str("active_implementation_id").isNotEmpty()) {
                        TextButton(onClick = { controller.openImplementation("", state.info.str("active_implementation_id")) }, enabled = !state.busy) { Text("Open active implementation") }
                    }
                    FlowActions {
                        if (state.page.flag("hasOlder")) TextButton(onClick = { page("before") }, enabled = state.sessionReady) { Text("Earlier messages") }
                        if ((state.page.int("total") ?: 0) > 20 || state.page.flag("hasOlder") || !state.latest) {
                            TextButton(onClick = {
                                if (state.page.int("total") != null) seek = state.page
                                else scope.launch { seeking.run { controller.latestBounds().also { seek = it } } }
                            }, enabled = state.sessionReady && !seeking.busy) { Text("Jump in history") }
                        }
                    }
                    if (seeking.busy) Progress("Loading history bounds…")
                    Failure(seeking.error)
                    if (state.historyBusy) Progress("Loading history…")
                    if (state.canCompose && state.sessionId.isEmpty()) Muted("Send a message to start a session. The daemon keeps its history.")
                }
            }
            itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                when (row) {
                    is MessageRow -> {
                        val parent = !state.implementationView
                        if (!state.implementationView || row.record["implementation_plan"] !is JsonObject) MessageCard(row) {
                            if (parent) ObjectiveAt(row.record.str("id"), state, controller) { id ->
                                pace = { choice -> controller.openImplementation(id, pace = choice) }; choosingPace = true
                            }
                        }
                    }
                    is ActivityRow -> ActivityCard(row, state, controller, mutable = !state.archive, active = index == rows.lastIndex && state.busy && state.latest,
                        details = controller::activity)
                }
                if (row is MessageRow && row.lastPart) {
                    val anchor = row.record.str("id")
                    for (thread in state.threads.values.filter { !it.branch.flag("review") && it.branch.str("anchor") in listOf(row.key, anchor) }) {
                        TextButton(onClick = { onSide(thread.branch.str("id")) }) { Text("Side conversation · ${thread.branch.str("id")}") }
                    }
                }
            }
            if (extras != 0) item(key = "live-status") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.unconfirmed?.let { draft -> Panel { Muted("Waiting for acceptance"); if (draft.text.isNotBlank()) Text(draft.text); draft.images.forEach { Muted(it.name) } } }
                    if (state.uncertainSend) Failure("The last send was not confirmed. Check the conversation before resending the restored draft.")
                    if (state.retry.isNotEmpty()) RetryNotice(state.retry)
                    else if (state.busy) Progress(when {
                        state.automaticCompaction || state.work == Work.COMPACT -> "Compaction ${state.compactionAttempt}".trim()
                        else -> state.work.label
                    })
                    state.queued?.let { draft -> Panel {
                        Text("Pending", color = Sky); if (draft.text.isNotBlank()) Text(draft.text); draft.images.forEach { Muted(it.name) }
                        TextButton(onClick = controller::unqueue) { Text("Move back to draft") }
                    } }
                }
            }
            if (!state.latest) item(key = "later") {
                FlowActions {
                    TextButton(onClick = { page("after") }, enabled = state.sessionReady) { Text("Later messages") }
                    Button(onClick = { page("latest") }, enabled = state.sessionReady) { Text("Back to latest") }
                }
            }
        }
        if (state.implementationView && !state.constructing) {
            val plan = state.info.obj("implementation_plan")
            if (plan.isNotEmpty() || !state.busy) Box(Modifier.padding(horizontal = 12.dp)) {
                Panel(color = MaterialTheme.colorScheme.primaryContainer) {
                    if (plan.isNotEmpty()) {
                        var showPlan by remember { mutableStateOf(false) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { showPlan = true }, modifier = Modifier.weight(1f)) { Text("Read implementation plan") }
                            if (!state.archive) Button(onClick = {
                                pace = { choice -> controller.task { controller.implementation("implementation.start", "pace" to choice) } }; choosingPace = true
                            }, enabled = state.connected && state.info.flag("implementation_plan_ready") && !state.busy) { Text("Implement") }
                        }
                        if (showPlan) AlertDialog(onDismissRequest = { showPlan = false }, title = { Text("Implementation plan") },
                            text = { Column(Modifier.heightIn(max = 460.dp).verticalScrollCompat()) { Markdown(plan.text()) } },
                            confirmButton = { TextButton(onClick = { showPlan = false }) { Text("Done") } })
                    } else if (!state.archive) TextButton(onClick = { controller.requestPlan() }, enabled = state.canCompose) { Text("Generate implementation plan") }
                }
            }
        }
        if (state.archive) Box(Modifier.padding(16.dp)) { Muted("Archived implementation · Read only") }
        else Composer(state, controller, lastAnswer, onPickSkills, onEdit = { expandDraft = true }, onStop = { showStop = true }, onSend = {
            if (!state.draft.commands || !command(state.draft.text)) {
                if (!state.draft.blank) {
                    if (state.uncertainSend && !state.busy) confirmResend = true
                    else {
                        controller.submit()
                        focus.clearFocus()
                        if (state.latest) forceJump++
                    }
                }
            }
        })
        if (state.latest && list.canScrollForward && !state.historyBusy && rows.isNotEmpty()) {
            TextButton(onClick = { scope.launch { list.animateScrollToItem((bottom - 1).coerceAtLeast(0)) } }, modifier = Modifier.align(Alignment.End).padding(end = 10.dp)) { Text("↓ Latest") }
        }
    }
    seek?.let { HistorySeek(it, { seek = null }) { position -> page("at", position.toString()) } }
    if (confirmResend) Confirm("Send this draft again?", "The previous send may already be in the daemon’s history. Sending now starts a new turn in the displayed conversation.",
        "Send draft", { confirmResend = false }) { controller.submit(); focus.clearFocus(); forceJump++ }
    if (showStop) Confirm("Stop execution?", "The daemon will cancel the current operation. Accepted messages remain in history.", "Stop", { showStop = false }) { controller.cancel() }
    if (choosingPace) PaceDialog({ choosingPace = false }) { choice -> choosingPace = false; pace(choice) }
    if (expandDraft) DraftEditor(state.draft.text, { expandDraft = false }) { controller.editDraft(it, state.draft.commands); expandDraft = false }
}

@Composable
internal fun FollowLatest(list: LazyListState, latest: Boolean, lastKey: String?, lastIndex: Int, force: Int = 0) {
    var following by rememberSaveable { mutableStateOf(true) }
    var appliedForce by remember(list) { mutableIntStateOf(force) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, forward) ->
            if (scrolling) following = !forward else if (!forward) following = true
        }
    }
    LaunchedEffect(list, latest, lastKey, lastIndex, force) {
        val forced = appliedForce != force
        appliedForce = force
        if (latest && (following || forced) && lastIndex > 0) list.scrollToItem(lastIndex)
    }
}

@Composable
internal fun HistorySeek(page: Record, close: () -> Unit, go: (Int) -> Unit) {
    var text by remember { mutableStateOf((page.int("start") ?: 0).plus(1).toString()) }
    val number = text.toIntOrNull()
    val total = page.int("total") ?: 0
    AlertDialog(onDismissRequest = close, title = { Text("Jump in history") }, text = {
        Column { Muted("Choose a record from 1 to $total."); Field("Record position", text, { text = it.filter(Char::isDigit) }) }
    }, confirmButton = { Button(onClick = { close(); number?.let { go(it - 1) } }, enabled = number != null && number in 1..total) { Text("Jump") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun ObjectiveAt(message: String, state: MobileState, controller: MobileController, readonly: Boolean = false, auto: (String) -> Unit = {}) {
    val turn = state.info.items("objective_plan_turns").find { it.str("message_id") == message } ?: return
    val id = turn.str("objective_id")
    val plan = state.info.items("objective_plans").find { it.str("id") == id } ?: return
    val branch = state.info.items("implementation_branches").find { it.str("objective_id") == id }
    Panel(color = MaterialTheme.colorScheme.primaryContainer) {
        Folding(if (turn.flag("updated")) "Objective plan · updated" else "Objective plan", color = Mint) {
            Markdown(plan.text())
            if (plan.str("objective_stack").isNotBlank()) { Section("Stack"); Markdown(plan.str("objective_stack")) }
            if (!readonly && branch == null) FlowActions {
                val available = state.connected && !state.busy && !state.historyBusy && state.info.str("active_implementation_id").isEmpty()
                OutlinedButton(onClick = { controller.openImplementation(id) }, enabled = available) { Text("Implementation plan") }
                Button(onClick = { auto(id) }, enabled = available) { Text("Implement (Auto plan)") }
            }
        }
        if (!readonly && branch != null) TextButton(onClick = { controller.openImplementation(id, branch.str("id")) }, enabled = state.connected && !state.busy) { Text("Implementation${if (branch.flag("frozen")) " archive" else ""}") }
    }
}

@Composable
internal fun PaceDialog(close: () -> Unit, select: (String) -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Choose a pace") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Muted("Both choices retain human validation before changes are imported.")
            OutlinedButton(onClick = { select("step_by_step") }, modifier = Modifier.fillMaxWidth()) { Text("Step by step") }
            OutlinedButton(onClick = { select("everything") }, modifier = Modifier.fillMaxWidth()) { Text("Everything") }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
private fun Composer(state: MobileState, controller: MobileController, answer: String, skillsScreen: () -> Unit,
                     onEdit: () -> Unit, onStop: () -> Unit, onSend: () -> Unit) {
    val draft = state.draft
    var input by remember(state.sessionId) { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    var tools by remember { mutableStateOf(false) }
    var quote by remember { mutableStateOf(false) }
    var editPreview by remember(draft.text) { mutableStateOf(false) }
    val attachment = rememberAttachments { result -> result.onSuccess(controller::addImage).onFailure { controller.error(it.message ?: "Could not read the image.") } }
    val enabled = state.canCompose
    val disabledSend = !enabled || draft.blank || state.answering
    LaunchedEffect(draft.text) { if (draft.text != input.text) input = TextFieldValue(draft.text, TextRange(draft.text.length)) }
    fun replace(text: String, start: Int, end: Int) {
        val value = input.text.replaceRange(start, end, text)
        input = TextFieldValue(value, TextRange(start + text.length))
        controller.editDraft(value, draft.commands)
    }
    val reference = remember(input) { Regex("(?<![\\w./\\\\-])(?<!\\w:)/[\\w-]*$").find(input.text.take(input.selection.end)) }
    val suggestionStart = reference?.range?.first ?: 0
    val matches = if (reference != null && draft.commands) {
        val all = state.info.items("skills").filter { "/${it.str("name")}" !in nativeCommands }.map { "/${it.str("name")}" to it.str("argument-hint") }
        (all + nativeCommands.map { it to "" }).filter { it.first.startsWith(reference.value) && it.first != reference.value }
            .filter { it.first !in nativeCommands || suggestionStart == 0 }.take(8)
    } else emptyList()
    Surface(color = Ink, modifier = Modifier.fillMaxWidth(), shadowElevation = 4.dp) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = state.mode == "sane", onClick = { controller.setMode("sane") }, enabled = state.canCompose && !state.implementationView,
                    label = { Text("Sane", color = Mint) })
                FilterChip(selected = state.mode == "slop", onClick = { controller.setMode("slop") }, enabled = state.canCompose && !state.implementationView,
                    label = { Text("Slop", color = Rose) })
                AgentContext(state.info, Modifier.weight(1f))
                if (state.busy && state.connected) TextButton(onClick = onStop, enabled = state.work != Work.CANCELLING) { Text("Stop", color = Rose) }
            }
            if (matches.isNotEmpty()) FlowActions {
                for ((name, hint) in matches) SuggestionChip(onClick = {
                    val tail = input.text.drop(input.selection.end).takeWhile { it.isLetterOrDigit() || it in "_-" }.length
                    replace("$name ", suggestionStart, input.selection.end + tail)
                }, label = { Text(listOf(name, hint).filter(String::isNotBlank).joinToString(" "), maxLines = 1) })
            }
            if (draft.images.isNotEmpty()) FlowActions {
                draft.images.forEachIndexed { index, asset ->
                    var inspect by remember(asset) { mutableStateOf(false) }
                    AssistChip(onClick = { inspect = true }, label = { Text(asset.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, modifier = Modifier.widthIn(max = 200.dp))
                    if (inspect) AlertDialog(onDismissRequest = { inspect = false }, title = { Text(asset.name) },
                        text = {
                            val preview = attachmentPreview(asset)
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (preview != null) Image(preview, contentDescription = "Attached image preview", modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp))
                                Muted("${asset.mime} · ${asset.size / 1024} KiB")
                            }
                        },
                        confirmButton = { TextButton(onClick = { inspect = false }) { Text("Done") } },
                        dismissButton = { TextButton(onClick = { inspect = false; controller.removeImage(index) }) { Text("Remove", color = Rose) } })
                }
            }
            val pasted = draft.text.length >= 200 || draft.text.count { it == '\n' } >= 2
            if (pasted) TextButton(onClick = { editPreview = true }) { Text("Preview draft · ${draft.text.length} characters") }
            if (!draft.commands) Muted("Literal text · slash actions disabled")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    OutlinedButton(onClick = { tools = true }, enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("+") }
                    DropdownMenu(expanded = tools, onDismissRequest = { tools = false }) {
                        DropdownMenuItem(text = { Text("Attach image") }, onClick = { tools = false; attachment.pick() })
                        DropdownMenuItem(text = { Text("Paste image") }, onClick = { tools = false; attachment.paste() })
                        DropdownMenuItem(text = { Text("Quote last answer") }, enabled = answer.isNotBlank(), onClick = { tools = false; quote = true })
                        DropdownMenuItem(text = { Text("Edit full draft") }, onClick = { tools = false; onEdit() })
                        DropdownMenuItem(text = { Text("Browse skills") }, onClick = { tools = false; skillsScreen() })
                        DropdownMenuItem(text = { Text(if (draft.commands) "Use literal text" else "Interpret slash commands") }, onClick = {
                            tools = false; controller.editDraft(draft.text, !draft.commands)
                        })
                    }
                }
                OutlinedTextField(input, {
                    input = it
                    controller.editDraft(it.text, draft.commands)
                }, modifier = Modifier.weight(1f), enabled = !state.archive && state.unavailableSession.isEmpty(),
                    readOnly = !enabled, maxLines = 5, shape = RoundedCornerShape(18.dp),
                    placeholder = { Text(when {
                        state.unavailableSession.isNotEmpty() -> "Resume a session to send"
                        !state.implementationView && state.info.str("active_implementation_id").isNotEmpty() -> "Finish implementation first"
                        state.busy -> "Draft next message"
                        else -> "Message SOS"
                    }, maxLines = 1, overflow = TextOverflow.Ellipsis) })
                Button(onClick = onSend, enabled = !disabledSend, contentPadding = PaddingValues(horizontal = 12.dp)) { Text(if (state.busy && !draft.text.trimStart().startsWith('/')) "Queue" else "Send") }
            }
        }
    }
    if (quote) AlertDialog(onDismissRequest = { quote = false }, title = { Text("Quote last answer") }, text = {
        Column(Modifier.heightIn(max = 390.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            answer.lines().filter(String::isNotBlank).forEach { line ->
                TextButton(onClick = {
                    val offset = input.selection.end
                    replace((if (offset > 0 && input.text[offset - 1] != '\n') "\n" else "") + "> $line\n", offset, offset)
                    quote = false
                }) { Text(line, maxLines = 4, overflow = TextOverflow.Ellipsis) }
            }
        }
    }, confirmButton = { TextButton(onClick = { quote = false }) { Text("Cancel") } })
    if (editPreview) AlertDialog(onDismissRequest = { editPreview = false }, title = { Text("Draft preview") }, text = {
        Column(Modifier.heightIn(max = 380.dp).verticalScrollCompat()) { Text(draft.text) }
    }, confirmButton = { TextButton(onClick = { editPreview = false; onEdit() }) { Text("Edit") } }, dismissButton = { TextButton(onClick = { editPreview = false }) { Text("Close") } })
}

@Composable
internal fun AgentContext(info: Record, modifier: Modifier = Modifier) {
    val used = info.long("last_turn_used_context")
    val total = info.long("total_context")?.takeIf { it > 0 }
    Column(modifier) {
        Text(info.str("model").ifEmpty { "No model" }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
        val context = if (used != null && total != null) " · $used / $total (${(used * 100.0 / total).roundToInt()}%)" else ""
        Text(reasoningLabel(info.str("reasoning")) + context, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DraftEditor(text: String, close: () -> Unit, save: (String) -> Unit) {
    var draft by remember { mutableStateOf(text) }
    AlertDialog(onDismissRequest = close, title = { Text("Edit draft") }, text = {
        OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 470.dp), label = { Text("Message") })
    }, confirmButton = { Button(onClick = { save(draft) }) { Text("Keep draft") } }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
