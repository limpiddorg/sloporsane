package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal fun Record.branchLabel() = str("branch").removePrefix("refs/heads/").ifBlank { "detached" }

internal fun worktreeSize(paths: Collection<String>, sizes: Record): String {
    var bytes = 0L
    for (path in paths) bytes += sizes.long(path) ?: return if (path in sizes) "N/A" else "…"
    val tenths = (bytes + 50_000_000) / 100_000_000
    return if (bytes >= 1_000_000_000) "${tenths / 10}.${tenths % 10} GB" else "${(bytes + 999_999) / 1_000_000} MB"
}

@OptIn(kotlin.time.ExperimentalTime::class)
private fun Record.age(): String {
    if (flag("current")) return "Now"
    val last = long("lastUsed")?.takeIf { it > 0 } ?: return "Never"
    val minutes = (kotlin.time.Clock.System.now().toEpochMilliseconds() - last) / 60_000
    return when {
        minutes < 1 -> "Just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 1440 -> "${minutes / 60} h ago"
        minutes < 2880 -> "Yesterday"
        else -> "${minutes / 1440} days ago"
    }
}

@Composable
private fun DeleteButton(label: String, enabled: Boolean, click: () -> Unit) {
    IconButton(onClick = click, enabled = enabled, modifier = Modifier.size(48.dp).clip(CompactShape)
        .background(SlopModeColor.copy(alpha = .14f)).semantics { contentDescription = label },
        colors = IconButtonDefaults.iconButtonColors(contentColor = SlopModeColor)) { TrashIcon() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorktreesScreen(state: MobileState, controller: MobileController, home: () -> Unit) {
    val listing = remember(state.endpoint) { LoadState<Record>() }
    val sizes = remember(listing) { LoadState<Record>() }
    val operation = remember(listing) { LoadState<Record>() }
    var creating by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var selecting by remember(listing) { mutableStateOf(false) }
    var selected by remember(listing) { mutableStateOf(setOf<String>()) }
    var plan by remember(listing) { mutableStateOf<Record?>(null) }
    var notice by remember { mutableStateOf("") }
    val trees = listing.value?.items("worktrees").orEmpty()
    val repository = trees.firstOrNull { it.flag("primary") }?.str("path")?.substringAfterLast('/')
    val bytes = sizes.value ?: emptyRecord
    val writable = state.sessionReady && !state.archive && state.mode == "slop" && !operation.busy && !listing.busy
    val canSwitch = writable && !state.busy && !state.implementationView && state.info.str("active_implementation_id").isEmpty()
    LaunchedEffect(listing, state.sessionReady) {
        if (state.sessionReady) listing.run { controller.ask("worktree.list") }
    }
    LaunchedEffect(listing.value) {
        if (listing.value != null) sizes.run { controller.ask("worktree.sizes").obj("sizes") }
    }
    fun request(type: String, vararg fields: Pair<String, Any?>) {
        if (!writable) return
        notice = ""
        controller.task {
            operation.run {
                val result = controller.ask("worktree.$type", *fields)
                when (result.kind) {
                    "worktree.switched" -> home()
                    "worktree.previewed" -> plan = result
                    "worktree.deleted" -> {
                        val moved = plan?.items("conversations")?.count { !it.flag("remove") } ?: 0
                        notice = result.str("error").ifBlank {
                            "${result.int("deleted")} deleted · ${worktreeSize(selected, bytes)} freed · $moved moved to Primary"
                        }
                        plan = null; selected = emptySet(); selecting = false
                        listing.value = result
                    }
                }
                result
            }
            if (operation.error.isNotEmpty()) plan = null
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = home, enabled = !operation.busy, modifier = Modifier.semantics { contentDescription = "Back" }) { ChatIcon.Back.Draw(LocalContentColor.current) }
            Text("Worktrees", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { selected = emptySet(); selecting = !selecting; operation.error = ""; notice = "" },
                enabled = writable || (selecting && !operation.busy), shape = CompactShape,
                colors = ButtonDefaults.textButtonColors(containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), contentColor = MaterialTheme.colorScheme.onSurface)) {
                Text(if (selecting) "Cancel" else "Select")
            }
        }
        if (listing.value != null) Text("${repository.orEmpty()} · ${trees.size} worktrees · ${worktreeSize(trees.map { it.str("path") }, bytes)}", style = MaterialTheme.typography.titleSmall)
        Muted("Switching worktrees automatically updates your working directory.")
        if (state.mode != "slop") Muted("Worktree actions require Slop.")
        Failure(listing.error); Failure(operation.error); Failure(sizes.error)
        if (listing.busy || operation.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) { Muted("Last used ↓"); Muted("Size") }
        LazyColumn(Modifier.weight(1f, fill = false).clip(CompactShape).background(Slate)) {
            items(trees, key = { it.str("path") }) { item ->
                val path = item.str("path")
                val checked = path in selected
                val label = listOf("current" to "Current", "primary" to "Primary", "external" to "External", "opened" to "Open in another session", "locked" to "Git locked")
                    .filter { item.flag(it.first) }.joinToString(" · ") { it.second }
                Row(Modifier.fillMaxWidth().then(if (checked) Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f)) else Modifier)
                    .semantics { if (selecting) this.selected = checked }
                    .clickable(enabled = if (selecting) writable && item.flag("selectable") else canSwitch) {
                        if (selecting) selected = if (checked) selected - path else selected + path
                        else request("switch", "path" to path)
                    }.padding(horizontal = 14.dp, vertical = 13.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (selecting) {
                        if (item.flag("selectable")) Checkbox(checked, null, Modifier.size(20.dp), colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.onSurface, checkmarkColor = Slate))
                        else ChatIcon.Lock.Draw(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(20.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(item.branchLabel(), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Muted(item.age() + if (label.isEmpty()) "" else " · ")
                            if (label.isNotEmpty()) Text(label, color = Sand, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Text(worktreeSize(listOf(path), bytes), style = MaterialTheme.typography.labelLarge)
                    if (!selecting) {
                        if (!item.flag("current")) ChatIcon.Right.Draw(MaterialTheme.colorScheme.onSurfaceVariant) else Spacer(Modifier.width(18.dp))
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
            }
        }
        if (notice.isNotBlank()) Muted(notice)
        if (selecting) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${selected.size} selected · ${worktreeSize(selected, bytes)}", Modifier.weight(1f))
            DeleteButton("Delete selected worktrees", writable && selected.isNotEmpty()) { request("preview", "paths" to selected.toList()) }
        } else Button(onClick = { creating = true }, modifier = Modifier.fillMaxWidth(), enabled = canSwitch,
            shape = CompactShape, colors = ButtonDefaults.buttonColors(containerColor = SelectedSurface, contentColor = MaterialTheme.colorScheme.onSurface)) {
            ChatIcon.Plus.Draw(LocalContentColor.current); Text(" New worktree")
        }
        Spacer(Modifier.height(6.dp))
    }
    if (creating) NameSheet("New worktree", "Worktree name", name, { name = it }, operation, { creating = false; name = "" },
        "Create from committed HEAD and switch to it. Uncommitted changes won’t be copied.") { request("create", "name" to name.trim()) }
    plan?.let { preview ->
        DeletionSheet(preview, bytes, operation.busy, { plan = null }) { loss ->
            request("remove", "paths" to selected.toList(), "confirmation" to preview.str("confirmation"), "acceptLoss" to loss)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeletionSheet(plan: Record, sizes: Record, busy: Boolean, cancel: () -> Unit, confirm: (Boolean) -> Unit) {
    var warning by remember(plan) { mutableStateOf(false) }
    val targets = plan.items("targets")
    val conversations = plan.items("conversations")
    val moving = conversations.filterNot { it.flag("remove") }
    val deleting = conversations.filter { it.flag("remove") }
    val primary = plan.obj("primary")
    ModalBottomSheet(onDismissRequest = { if (!busy) cancel() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Slate) {
        Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (warning) "Confirm permanent deletion" else "Delete ${targets.size} worktree${if (targets.size == 1) "" else "s"}?", style = MaterialTheme.typography.titleLarge)
            if (!warning) {
                if (plan.flag("changed")) Text("The selection changed. Review the updated list.", color = Sand)
                Muted("${worktreeSize(targets.map { it.str("path") }, sizes)} on disk. Git branches will be kept.")
                targets.forEach { tree ->
                    HorizontalDivider(); Row { Text(tree.branchLabel(), Modifier.weight(1f)); Muted(worktreeSize(listOf(tree.str("path")), sizes)) }
                    Muted(tree.str("path"))
                }
                if (moving.isNotEmpty()) {
                    HorizontalDivider(); Text("${moving.size} will move to Primary", color = Sand)
                    Muted("${primary.branchLabel()} · ${primary.str("path")}")
                } else Muted("No conversations will move.")
            } else if (targets.any { it.flag("dirty") }) {
                Text("Discard uncommitted changes?", color = Sand)
                Muted("Uncommitted changes in these worktrees will be permanently lost.")
                targets.filter { it.flag("dirty") }.forEach { Text(it.branchLabel()); Muted(it.str("path")) }
            }
            for (item in (if (warning) emptyList() else moving) + deleting) {
                if (item == deleting.firstOrNull()) Text(if (warning) "These conversations and their implementation history will be permanently deleted." else "Delete conversations with active implementations:", color = Sand)
                Row { Text(item.str("title"), Modifier.weight(1f), color = Lagoon); if (item.flag("current")) Text("Current", color = Sand) }
            }
            if (conversations.any { it.flag("running") }) Text("Running tasks in affected conversations will be stopped.", color = Sand)
            Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = cancel, enabled = !busy) { Text("Cancel") }
                DeleteButton(if (warning) "Confirm permanent deletion" else "Confirm deletion", !busy) {
                    if (!warning && plan.flag("requiresLoss")) warning = true else confirm(warning)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NameSheet(title: String, label: String, name: String, edit: (String) -> Unit, result: LoadState<Record>, cancel: () -> Unit, detail: String, create: () -> Unit) {
    ModalBottomSheet(onDismissRequest = { if (!result.busy) cancel() }, containerColor = Slate) {
        Column(Modifier.padding(16.dp).imePadding().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Field(label, name, edit); Muted(detail); Failure(result.error)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = cancel, enabled = !result.busy) { Text("Cancel") }
                Button(onClick = create, enabled = !result.busy && name.isNotBlank()) { Text("Create") }
            }
        }
    }
}

@Composable
internal fun FoldersScreen(state: MobileState, controller: MobileController, home: () -> Unit) {
    val result = remember(state.endpoint) { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    var path by remember { mutableStateOf(state.info.str("workspace").ifEmpty { state.session.str("workspace") }) }
    var creating by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    val folder = result.value?.str("path").orEmpty()
    val enabled = state.sessionReady && !result.busy
    fun browse(target: String, action: String = "browse") {
        scope.launch {
            result.run {
                val reply = controller.ask("workspace.$action", "path" to target, "name" to name)
                if (reply.kind == "worktree.switched") home() else { path = reply.str("path"); creating = false; name = "" }
                reply
            }
        }
    }
    LaunchedEffect(result) { browse(path) }
    Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { browse(result.value?.str("parent").orEmpty()) }, enabled = enabled && folder.isNotEmpty() && folder != "/",
                modifier = Modifier.semantics { contentDescription = "Parent folder" }) { ChatIcon.Up.Draw(LocalContentColor.current) }
            Box(Modifier.weight(1f)) { Field("Folder path", path, { path = it }) }
            TextButton(onClick = { browse(path) }, enabled = enabled && path.isNotBlank()) { Text("Go") }
        }
        val dirs = result.value?.words("folders").orEmpty()
        val files = result.value?.words("files").orEmpty()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Muted("${dirs.size} folders · ${files.size} files")
            TextButton(onClick = { creating = true }, enabled = enabled && path == folder && state.mode == "slop") { Text("New folder") }
        }
        Failure(result.error)
        if (result.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        key(folder) {
            LazyColumn(Modifier.weight(1f).clip(CompactShape)) {
                items(dirs) { dir ->
                    Row(Modifier.fillMaxWidth().background(Slate).clickable(enabled = enabled) { browse(folder.trimEnd('/') + "/" + dir) }.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ChatIcon.Folder.Draw(LocalContentColor.current); Text(dir, Modifier.weight(1f)); ChatIcon.Right.Draw(LocalContentColor.current)
                    }
                }
                items(files) { file ->
                    val gray = MaterialTheme.colorScheme.onSurface.copy(alpha = .48f)
                    Row(Modifier.fillMaxWidth().background(Slate).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ChatIcon.File.Draw(gray); Text(file, color = gray)
                    }
                }
                if (dirs.isEmpty() && files.isEmpty() && folder.isNotEmpty()) item { Muted("This folder is empty.") }
            }
        }
        Button(onClick = { browse(folder, "switch") }, enabled = enabled && folder.isNotEmpty() && path == folder, modifier = Modifier.fillMaxWidth()) { Text("Select folder") }
    }
    if (creating) NameSheet("New folder", "Folder name", name, { name = it }, result, { creating = false; name = "" }, folder) { browse(folder, "mkdir") }
}
