package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun MemoryIcon(mode: MemoryMode? = null, activeTint: Color = Lagoon) {
    val tint = if (mode == null || mode == MemoryMode.OFF) MaterialTheme.colorScheme.onSurfaceVariant else activeTint
    val icon = when (mode) {
        null -> ChatIcon.Book
        MemoryMode.OFF -> ChatIcon.BookOff
        MemoryMode.READ_ONLY -> ChatIcon.BookRead
        MemoryMode.READ_WRITE -> ChatIcon.BookWrite
    }
    icon.Draw(tint, Modifier.size(24.dp))
}

@Composable
internal fun MemoryModeChoices(current: MemoryMode, enabled: Boolean, activeTint: Color, choose: (MemoryMode) -> Unit) {
    Column(Modifier.selectableGroup()) {
        for (mode in MemoryMode.entries) {
            val selected = mode == current
            SettingsRow(mode.label, mode.explanation, Modifier.fillMaxWidth().clip(CompactShape)
                .background(if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f) else Color.Transparent)
                .selectable(selected, enabled = enabled, role = Role.RadioButton) { choose(mode) },
                leading = { MemoryIcon(mode, activeTint) }) {
                if (selected) Muted("Current")
            }
        }
    }
}

@Composable
internal fun MemoryButton(state: MobileState, controller: MobileController) {
    val current = state.memoryMode
    var choosing by remember(state.endpoint, state.sessionId) { mutableStateOf(false) }
    var managing by remember(choosing) { mutableStateOf(false) }
    IconButton(onClick = { choosing = true }, enabled = state.sessionReady,
        modifier = Modifier.semantics { contentDescription = "Memory: ${current.label}" }) { MemoryIcon(current, activeTint = Depth) }
    if (!choosing) return
    if (managing) {
        MemoryManager(state, controller) { managing = false }
        return
    }
    val action = remember { LoadState<Unit>() }
    val scope = rememberCoroutineScope()
    SettingsPanel("Memory", { choosing = false }, canClose = { !action.busy }, leading = { MemoryIcon() }) {
        val supported = "memoryMode" in state.info
        Muted(if (supported) "Applies to this chat and new chats." else "Update the daemon to use memory.")
        MemoryModeChoices(current, supported && state.sessionReady && !action.busy, Lagoon) { mode ->
            if (mode == current) choosing = false else scope.launch {
                action.run {
                    controller.setMemoryMode(state, mode)
                    choosing = false
                }
            }
        }
        if (action.busy) Progress("Saving…")
        Failure(action.error)
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().clickable(enabled = !action.busy, role = Role.Button) { managing = true }
            .padding(horizontal = 16.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MemoryIcon()
            Text("Manage memories", Modifier.weight(1f))
            Chevron(MaterialTheme.colorScheme.onSurfaceVariant, -90f)
        }
    }
}

@Composable
internal fun MemoryManager(state: MobileState, controller: MobileController, close: () -> Unit) {
    var scope by remember { mutableStateOf(MemoryScope.GLOBAL) }
    var id by remember(state.endpoint, state.sessionId, state.info.str("workspace"), scope) { mutableStateOf<String?>(null) }
    val selected = id
    val action = remember(selected) { LoadState<Unit>() }
    val coroutines = rememberCoroutineScope()
    val detail = remember(selected) { LoadState<Record>() }
    var editing by remember(selected) { mutableStateOf(false) }
    var deleting by remember(selected) { mutableStateOf(false) }
    val memory = detail.value
    if (selected != null && memory != null && editing) {
        SettingsPanel("Edit memory", close, canClose = { !action.busy }) {
            Muted(scope.reach)
            MemoryEditor(memory, action, state.sessionReady, cancel = { editing = false; action.error = "" }) { draft ->
                coroutines.launch {
                    action.run {
                        detail.value = controller.updateMemory(state, scope, selected, draft)
                        editing = false
                    }
                }
            }
        }
        return
    }
    SettingsPanel("Memory", close, canClose = { !action.busy }, leading = { MemoryIcon() }) {
        if ("memoryMode" !in state.info) {
            Muted("Update the daemon to use memory.")
            return@SettingsPanel
        }
        SettingsGroup {
            Row(Modifier.padding(2.dp).selectableGroup()) {
                for (tab in MemoryScope.entries) {
                    val active = scope == tab
                    Box(Modifier.weight(1f).clip(CompactShape)
                        .background(if (active) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f) else Color.Transparent)
                        .selectable(active, enabled = !action.busy && state.sessionReady, role = Role.Tab) { scope = tab; id = null }
                        .heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        Text(tab.label, style = MaterialTheme.typography.titleSmall,
                            color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        // Changing scope, selection or workspace drops late reads. Back reloads the shared list.
        key(state.endpoint, state.sessionId, state.info.str("workspace"), scope, selected) {
            if (selected == null) {
                val list = remember { LoadState<List<Record>>() }
                Muted(scope.reach)
                MemoryLoad(list, { controller.listMemories(state, scope) }) { rows ->
                    if (rows.isEmpty()) Muted("No memories in this scope.")
                    else SettingsGroup {
                        LazyColumn(Modifier.heightIn(max = 420.dp)) {
                            itemsIndexed(rows) { index, row ->
                                if (index > 0) SettingsDivider()
                                val summary = listOf(row.str("description"), row.str("date").substringBefore('T'))
                                SettingsRow(row.str("title"), summary.filter { it.isNotBlank() }.joinToString("\n"),
                                    Modifier.fillMaxWidth().clickable(enabled = state.sessionReady, role = Role.Button) { id = row.str("id") })
                            }
                        }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { id = null }) { Text("Back") }
                    Spacer(Modifier.weight(1f))
                    if (memory != null) {
                        TextButton(onClick = { editing = true }, enabled = state.sessionReady) { Text("Edit") }
                        DeleteButton("Delete memory", state.sessionReady) { deleting = true }
                    }
                }
                MemoryLoad(detail, { controller.readMemory(state, scope, selected) }) { item ->
                    val date = item.str("date").substringBefore('T')
                    val source = item.str("sourceSession").takeIf { it.isNotBlank() }?.let { "Session: $it" }
                    Section(item.str("title"), listOfNotNull(date.ifBlank { null }, source).joinToString(" · "))
                    Text(item.str("description"))
                    SelectionContainer { Text(item.str("content")) }
                }
            }
        }
    }
    if (deleting && selected != null && memory != null) {
        fun cancel() { if (!action.busy) { deleting = false; action.error = "" } }
        SettingsDialog("Delete memory?", ::cancel, text = {
            val reach = if (scope == MemoryScope.GLOBAL) "in all workspaces" else "and worktrees in this repository"
            Text("“${memory.str("title")}” will be deleted for all sessions $reach.")
            Muted("This cannot be undone. Conversation history stays intact.")
            Failure(action.error)
            if (action.busy) Progress("Deleting…")
        }, confirmButton = {
            DeleteButton("Confirm deletion", state.sessionReady && !action.busy) {
                coroutines.launch {
                    action.run {
                        controller.deleteMemory(state, selected)
                        id = null
                    }
                }
            }
        }, dismissButton = { TextButton(onClick = ::cancel, enabled = !action.busy) { Text("Cancel") } })
    }
}

@Composable
private fun <T : Any> MemoryLoad(load: LoadState<T>, fetch: suspend () -> T, content: @Composable (T) -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) { if (load.value == null) load.run(fetch) }
    when {
        load.error.isNotBlank() -> {
            Failure(load.error)
            TextButton(onClick = { attempt++ }) { Text("Retry") }
        }
        load.value == null -> Progress("Loading memories…")
        else -> content(checkNotNull(load.value))
    }
}

@Composable
private fun MemoryEditor(memory: Record, action: LoadState<Unit>, ready: Boolean, cancel: () -> Unit, save: (MemoryDraft) -> Unit) {
    val original = remember(memory) { MemoryDraft(memory) }
    var draft by remember(original) { mutableStateOf(original) }
    Field("Title", draft.title, { draft = draft.copy(title = it) }, enabled = !action.busy)
    Field("Summary", draft.description, { draft = draft.copy(description = it) }, lines = 2, enabled = !action.busy)
    Field("Content", draft.content, { draft = draft.copy(content = it) }, lines = 5, enabled = !action.busy)
    Muted("Updates this memory for all sessions.")
    Failure(action.error)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = cancel, enabled = !action.busy) { Text("Cancel") }
        if (action.busy) Progress("Saving…")
        else Button(onClick = { save(draft) }, enabled = ready && draft != original) { Text("Save") }
    }
}
