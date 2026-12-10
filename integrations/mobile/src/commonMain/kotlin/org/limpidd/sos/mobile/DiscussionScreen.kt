@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
    animateWaves: Boolean = true,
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
    val extras = if (state.unconfirmed != null || state.queued != null || state.uncertainSend) 1 else 0
    val emptyChat = state.sessionId.isEmpty() && state.unavailableSession.isEmpty() && !state.implementationView &&
        !state.historyBusy && rows.isEmpty() && extras == 0 && !state.busy && state.retry.isEmpty()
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

    val background = MaterialTheme.colorScheme.background
    val gradient = remember(background) { Brush.verticalGradient(listOf(background, WorkspaceBottom)) }
    Column(Modifier.fillMaxSize().background(gradient), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f).widthIn(max = 832.dp).fillMaxWidth()) {
            LazyColumn(state = list, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = if (state.latest) 14.dp else 56.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item(key = "header") {
                    val reconnect = !state.connected && !state.connecting
                    val older = state.page.flag("hasOlder")
                    val canJumpInHistory = (state.page.int("total") ?: 0) > 20 || older || !state.latest
                    if (emptyChat) Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (state.mode == "slop") "Describe it. Let SOS build." else "Build together, step by step.",
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal), textAlign = TextAlign.Center)
                            if (reconnect) Muted("Open the menu to connect a daemon.")
                        }
                    } else if (reconnect || state.unavailableSession.isNotEmpty() || state.implementationView ||
                        state.info.str("active_implementation_id").isNotEmpty() || canJumpInHistory || state.historyBusy ||
                        seeking.busy || seeking.error.isNotEmpty()) Panel(color = Ink) {
                        if (reconnect) TextButton(onClick = onConnect) { Text("Reconnect or choose a daemon") }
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
                            if (older) TextButton(onClick = { page("before") }, enabled = state.sessionReady) { Text("Earlier messages") }
                            if (canJumpInHistory) {
                                TextButton(onClick = {
                                    if (state.page.int("total") != null) seek = state.page
                                    else scope.launch { seeking.run { controller.latestBounds().also { seek = it } } }
                                }, enabled = state.sessionReady && !seeking.busy) { Text("Jump in history") }
                            }
                        }
                        if (seeking.busy) Progress("Loading history bounds…")
                        Failure(seeking.error)
                        if (state.historyBusy) Progress("Loading history…")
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
                        state.queued?.let { draft -> Panel {
                            Text("Pending", color = Sky); if (draft.text.isNotBlank()) Text(draft.text); draft.images.forEach { Muted(it.name) }
                            TextButton(onClick = controller::unqueue) { Text("Move back to draft") }
                        } }
                    }
                }
                if (!state.latest) item(key = "later") {
                    TextButton(onClick = { page("after") }, enabled = state.sessionReady) { Text("Later messages") }
                }
            }
            if (!state.historyBusy && (!state.latest || list.canScrollForward && rows.isNotEmpty())) {
                FilledTonalIconButton(
                    onClick = {
                        if (state.latest) scope.launch { list.animateScrollToItem(bottom - 1) }
                        else page("latest")
                    },
                    enabled = state.latest || state.sessionReady,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)
                        .semantics { contentDescription = "Jump to latest messages" },
                ) { VerticalArrow(Modifier.rotate(180f)) }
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
        if (!state.archive) {
            if (state.retry.isNotEmpty() || state.busy) Box(Modifier.widthIn(max = 832.dp).padding(horizontal = 16.dp, vertical = 4.dp)) {
                if (state.retry.isNotEmpty()) RetryNotice(state.retry)
                else ChatStatus(when {
                    state.automaticCompaction || state.work == Work.COMPACT -> "Compaction ${state.compactionAttempt}".trim()
                    else -> state.work.label
                })
            }
        }
        Box(Modifier.fillMaxWidth()) {
            if (!state.archive) WorkspaceWaves(Modifier.matchParentSize(), animateWaves)
            Column(Modifier.widthIn(max = 832.dp).fillMaxWidth().align(Alignment.TopCenter)) {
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
                if (state.unavailableSession.isEmpty()) {
                    val workspace = state.info.str("workspace").ifEmpty { state.session.str("workspace") }
                    if (workspace.isNotEmpty()) WorkspacePath(workspace)
                }
            }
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
private fun ChatStatus(label: String) {
    Surface(Modifier.fillMaxWidth(), shape = CompactShape, color = Slate,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(6.dp)) { drawCircle(Lagoon) }
            if (LocalReducedMotion.current) Muted(label)
            else Crossfade(label, animationSpec = tween(180, easing = CubicBezierEasing(.16f, 1f, .3f, 1f))) { Muted(it) }
        }
    }
}

@Composable
private fun WorkspacePath(path: String) {
    var showFullPath by remember(path) { mutableStateOf(false) }
    LeadingEllipsisText(path, modifier = Modifier.padding(horizontal = 16.dp)
        .clickable(role = Role.Button, onClickLabel = "Show full workspace path") { showFullPath = true }
        .padding(vertical = 8.dp),
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (showFullPath) AlertDialog(onDismissRequest = { showFullPath = false }, title = { Text("Workspace path") }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScrollCompat()) {
            SelectionContainer { Text(path) }
        }
    }, confirmButton = { TextButton(onClick = { showFullPath = false }) { Text("Done") } })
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
    var draftFocused by remember { mutableStateOf(false) }
    val canChangeModel = state.sessionReady && !state.archive
    val focus = LocalFocusManager.current
    var modelSettings by remember(state.endpoint, state.sessionId, canChangeModel) { mutableStateOf(false) }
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
    val resize = if (LocalReducedMotion.current) Modifier else Modifier.animateContentSize(tween(240, easing = CubicBezierEasing(.22f, 1f, .36f, 1f)))
    Box(Modifier.fillMaxWidth().then(resize)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = CompactShape,
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = if (draftFocused) 0.18f else 0.10f)),
            ) {
                Column(Modifier.padding(4.dp)) {
                    val textStyle = MaterialTheme.typography.bodyLarge
                    BasicTextField(input, {
                        input = it
                        controller.editDraft(it.text, draft.commands)
                    }, modifier = Modifier.fillMaxWidth().onFocusChanged { draftFocused = it.isFocused },
                        enabled = !state.archive && state.unavailableSession.isEmpty(),
                        readOnly = !enabled, maxLines = 5, textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { innerTextField ->
                            Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 4.dp)) {
                                if (input.text.isEmpty()) Text(when {
                                    state.unavailableSession.isNotEmpty() -> "Resume a session to send"
                                    !state.implementationView && state.info.str("active_implementation_id").isNotEmpty() -> "Finish implementation first"
                                    state.busy -> "Draft next message"
                                    else -> "Message SOS"
                                }, style = textStyle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                innerTextField()
                            }
                        },
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            IconButton(
                                onClick = { tools = true }, enabled = enabled,
                                modifier = Modifier.semantics { contentDescription = "Composer tools" },
                            ) {
                                val color = LocalContentColor.current
                                Canvas(Modifier.size(20.dp)) {
                                    val arm = 6.dp.toPx()
                                    val weight = 1.5.dp.toPx()
                                    drawLine(color, center - Offset(arm, 0f), center + Offset(arm, 0f), weight, StrokeCap.Round)
                                    drawLine(color, center - Offset(0f, arm), center + Offset(0f, arm), weight, StrokeCap.Round)
                                }
                            }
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
                        val slop = state.mode == "slop"
                        Button(
                            onClick = { controller.setMode(if (slop) "sane" else "slop") },
                            enabled = enabled && !state.implementationView,
                            shape = CompactShape,
                            colors = ButtonDefaults.buttonColors(containerColor = if (slop) SlopModeColor else SaneModeColor,
                                contentColor = Ink),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.semantics {
                                role = Role.Switch
                                toggleableState = if (slop) ToggleableState.On else ToggleableState.Off
                                contentDescription = if (slop) "Switch to Sane mode" else "Switch to Slop mode"
                            },
                        ) { Text(if (slop) "Slop" else "Sane") }
                        val usage = contextUsage(state.info)
                        Text(usage?.percentage ?: "-", Modifier.padding(start = 6.dp)
                            .semantics { contentDescription = usage?.let { "Context used: $it" } ?: "Context usage unavailable" },
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                        Row(Modifier.weight(1f).heightIn(min = 48.dp)
                            .clickable(enabled = canChangeModel, role = Role.Button, onClickLabel = "Change model and context") {
                                focus.clearFocus()
                                modelSettings = true
                            }
                            .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.End) {
                            AgentContext(state.info, Modifier.weight(1f, fill = false), showUsage = false)
                            if (canChangeModel) Chevron(MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (state.busy && state.connected) IconButton(onClick = onStop, enabled = state.work != Work.CANCELLING,
                            modifier = Modifier.semantics { contentDescription = "Stop execution" }) {
                            val color = LocalContentColor.current
                            Canvas(Modifier.size(14.dp)) { drawRect(color) }
                        }
                        if (state.busy && !draft.text.trimStart().startsWith('/')) {
                            Button(onClick = onSend, enabled = !disabledSend, shape = CompactShape,
                                contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Queue") }
                        } else {
                            FilledIconButton(
                                onClick = onSend, enabled = !disabledSend, shape = CompactShape,
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.onSurface,
                                    contentColor = MaterialTheme.colorScheme.background,
                                    disabledContainerColor = Color(0xFF2E343B), disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                modifier = Modifier.semantics { contentDescription = "Send message" },
                            ) { VerticalArrow() }
                        }
                    }
                }
            }
        }
    }
    if (modelSettings) ModelSettingsSheet(state, controller, close = { modelSettings = false })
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
private fun VerticalArrow(modifier: Modifier = Modifier) {
    val color = LocalContentColor.current
    Canvas(modifier.size(20.dp)) {
        val arm = 6.dp.toPx()
        val tip = center - Offset(0f, arm)
        val wing = 5.dp.toPx()
        val weight = 1.5.dp.toPx()
        drawLine(color, tip, center + Offset(0f, arm), weight, StrokeCap.Round)
        drawLine(color, tip, tip + Offset(-wing, wing), weight, StrokeCap.Round)
        drawLine(color, tip, tip + Offset(wing, wing), weight, StrokeCap.Round)
    }
}

@Composable
internal fun AgentContext(info: Record, modifier: Modifier = Modifier, showUsage: Boolean = true) {
    Column(modifier) {
        Text(info.str("model").ifEmpty { "No model" }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
        val context = if (showUsage) contextUsage(info)?.let { " · $it" }.orEmpty() else ""
        Text(reasoningLabel(info.str("reasoning")) + context, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private data class ContextUsage(val used: Long, val capacity: Long) {
    val percentage get() = "${(used * 100.0 / capacity).roundToInt()}%"
    override fun toString() = "$used / $capacity ($percentage)"
}

private fun contextUsage(info: Record): ContextUsage? {
    val used = info.long("last_turn_used_context") ?: return null
    val capacity = info.long("total_context")?.takeIf { it > 0 } ?: return null
    return ContextUsage(used, capacity)
}

@Composable
private fun DraftEditor(text: String, close: () -> Unit, save: (String) -> Unit) {
    var draft by remember { mutableStateOf(text) }
    AlertDialog(onDismissRequest = close, title = { Text("Edit draft") }, text = {
        OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 470.dp), label = { Text("Message") })
    }, confirmButton = { Button(onClick = { save(draft) }) { Text("Keep draft") } }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
