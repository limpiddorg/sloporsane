package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun ConnectionsScreen(state: MobileState, controller: MobileController, home: () -> Unit) {
    var editing by remember { mutableStateOf<Endpoint?>(null) }
    var removing by remember { mutableStateOf<Endpoint?>(null) }
    fun connect(name: String, url: String, token: String) {
        controller.connect(name, url, token) { editing = null; home() }
    }
    ScreenColumn {
        Section("Daemon connections", "The daemon stores your sessions and runs tools on its host. This app does not start a local daemon.")
        if (state.connecting) {
            Progress(state.connectionLabel)
            TextButton(onClick = controller::cancelConnect) { Text("Cancel connection") }
        }
        for (endpoint in state.endpoints.saved.sortedBy { it.name.lowercase() }) key(endpoint.url) {
            val active = state.connected && state.endpoint == endpoint.url
            Panel {
                Section(endpoint.name, endpoint.url)
                if (active) Text("Connected", color = Mint)
                FlowActions {
                    if (active) OutlinedButton(onClick = { controller.disconnect() }) { Text("Disconnect") }
                    else Button(onClick = { connect(endpoint.name, endpoint.url, "") }, enabled = !state.connecting) { Text("Connect") }
                    TextButton(onClick = { editing = endpoint }, enabled = !state.connecting) { Text("Edit") }
                    TextButton(onClick = { removing = endpoint }, enabled = !state.connecting) { Text("Delete", color = Rose) }
                }
            }
        }
        Button(onClick = { editing = Endpoint("", "") }, enabled = !state.connecting) { Text("Add remote daemon") }
    }
    editing?.let { endpoint ->
        var name by remember(endpoint) { mutableStateOf(endpoint.name) }
        var url by remember(endpoint) { mutableStateOf(endpoint.url) }
        var token by remember(endpoint) { mutableStateOf("") }
        val existing = endpoint.url.isNotEmpty()
        AlertDialog(onDismissRequest = { if (!state.connecting) editing = null }, title = { Text(if (existing) "Edit connection" else "Add remote daemon") }, text = {
            Column(Modifier.heightIn(max = 410.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("Connection name", name, { name = it })
                // The URL is the credential identity; a different server is a different profile.
                if (existing) Muted(endpoint.url) else Field("wss://host/sos", url, { url = it })
                Field(if (existing) "New token (optional)" else "Daemon token", token, { token = it }, secret = true)
                Muted("The token is stored separately from the connection profile after a successful handshake.")
                if (state.connecting) Progress("Connecting…")
                Failure(state.failure)
            }
        }, confirmButton = {
            Button(onClick = { val entered = token; token = ""; connect(name, url, entered) }, enabled = !state.connecting && name.isNotBlank() && url.isNotBlank() && (existing || token.isNotBlank())) { Text("Save and connect") }
        }, dismissButton = {
            TextButton(onClick = { if (state.connecting) controller.cancelConnect() else editing = null }) { Text("Cancel") }
        })
    }
    removing?.let { endpoint ->
        Confirm("Delete ${endpoint.name}?", "Remove the saved profile and token from this device. Sessions and active remote work are not deleted.", "Delete", { removing = null }) {
            controller.disconnect(remove = endpoint.url)
        }
    }
}

@Composable
internal fun SessionsScreen(state: MobileState, controller: MobileController, fresh: () -> Unit, home: () -> Unit) {
    val listing = remember(state.endpoint) { LoadState<Record>() }
    val attach = remember { LoadState<Unit>() }
    val scope = rememberCoroutineScope()
    var filter by remember { mutableStateOf("") }
    var selection by remember(state.endpoint) { mutableStateOf<Record?>(null) }
    suspend fun refresh() = listing.run { controller.ask("session.list") }
    LaunchedEffect(state.endpoint, state.connected, state.historyBusy) { if (state.connected && !state.historyBusy) refresh() }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Section("Resume a session", "Preview the last user request without opening the session.")
        FlowActions {
            Button(onClick = fresh, enabled = state.connected && !state.busy && !state.constructing && !state.archive && !state.historyBusy) { Text("New session") }
            TextButton(onClick = { scope.launch { refresh() } }, enabled = state.connected && !state.historyBusy && !listing.busy) { Text("Refresh") }
        }
        Field("Search title or workspace", filter, { filter = it })
        if (listing.busy || state.historyBusy) Progress(if (state.historyBusy) "Opening session…" else "Loading sessions…")
        Failure(listing.error)
        Failure(attach.error)
        val sessions = listing.value?.items("sessions").orEmpty().filter { item ->
            listOf(item.str("title"), item.str("workspace"), item.str("id")).any { it.contains(filter.trim(), ignoreCase = true) }
        }
        if (listing.value != null && sessions.isEmpty()) Muted("No matching sessions.")
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sessions, key = { it.str("id") }) { item ->
                Panel {
                    Section(item.str("title").ifBlank { "Untitled conversation" }, item.str("workspace"))
                    AgentContext(item)
                    FlowActions {
                        if (item.str("id") in listOf(state.sessionId, state.discussionId)) Muted("Current session")
                        TextButton(onClick = { selection = item }, enabled = state.connected && !state.historyBusy) { Text("Preview") }
                    }
                }
            }
        }
    }
    selection?.let { item ->
        val id = item.str("id")
        val preview = remember(id) { LoadState<Record>() }
        LaunchedEffect(id, state.connected) {
            if (state.connected) preview.run {
                controller.ask("session.preview", "sessionId" to id).also { require(it.str("sessionId") == id) { "Unexpected session preview." } }
            }
        }
        AlertDialog(onDismissRequest = { if (!attach.busy) selection = null }, title = { Text(item.str("title").ifBlank { "Session preview" }) }, text = {
            Column(Modifier.heightIn(max = 410.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Muted(item.str("workspace"))
                if (preview.busy) Progress("Loading request…")
                preview.value?.let { Markdown(it.str("text").ifBlank { "No user request yet." }) }
                Failure(preview.error)
                Failure(attach.error)
                if (state.busy && state.discussionId != id) Muted("Switching sessions may stop work in this conversation.")
                if (attach.busy) Progress("Opening session…")
            }
        }, confirmButton = {
            Button(onClick = {
                if (id == state.discussionId || id == state.sessionId) home()
                else controller.task { attach.run { controller.attach(id); home() } }
            }, enabled = state.connected && !state.historyBusy && !attach.busy) { Text("Open session") }
        }, dismissButton = { TextButton(onClick = { selection = null }, enabled = !attach.busy) { Text("Back") } })
    }
}

@Composable
internal fun WorktreesScreen(state: MobileState, controller: MobileController) {
    val result = remember(state.sessionId) { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    var creating by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<Record?>(null) }
    val available = state.connected && !state.busy && !state.historyBusy && !state.constructing && !state.archive
    val writable = available && state.mode == "slop" && !state.implementationView
    suspend fun list() = result.run { controller.ask("worktree.list") }
    LaunchedEffect(available, state.sessionId) { if (available) list() }
    fun request(type: String, vararg fields: Pair<String, Any?>) {
        controller.task {
            result.run {
                val reply = controller.ask("worktree.$type", *fields)
                if (reply.kind == "worktree.switched") {
                    name = ""; creating = false
                    controller.ask("worktree.list")
                } else reply
            }
        }
    }
    ScreenColumn {
        Section("Git worktrees", "Create from committed HEAD, switch, or remove a clean unused worktree. Files stay on the daemon host.")
        if (!writable) Muted("The picker is read-only outside idle Slop Discussion.")
        if (result.busy) Progress("Updating worktrees…")
        Failure(result.error)
        result.value?.items("worktrees")?.filterNot { it.flag("bare") || it.flag("prunable") }?.forEach { item -> key(item.str("path")) {
            val path = item.str("path")
            Panel {
                Section(item.str("branch").removePrefix("refs/heads/").ifBlank { "Detached HEAD" }, path)
                if (item.flag("current")) Text("Current", color = Rose)
                else if (item.flag("opened")) Text("Opened in another session", color = Rose)
                FlowActions {
                    TextButton(onClick = { request("switch", "path" to path) }, enabled = writable && !result.busy && !item.flag("current")) { Text("Select") }
                    TextButton(onClick = { deleting = item }, enabled = writable && !result.busy && item.flag("deletable")) { Text("Delete", color = Rose) }
                }
            }
        } }
        FlowActions {
            Button(onClick = { creating = true }, enabled = writable && !result.busy) { Text("New worktree") }
            TextButton(onClick = { scope.launch { list() } }, enabled = available && !result.busy) { Text("Refresh") }
        }
    }
    if (creating) AlertDialog(onDismissRequest = { if (!result.busy) creating = false }, title = { Text("Create and switch worktree") }, text = {
        Column { Field("Worktree name", name, { name = it }); Muted("Uncommitted changes will not be copied."); Failure(result.error) }
    }, confirmButton = { Button(onClick = { request("create", "name" to name.trim()) }, enabled = name.isNotBlank() && writable && !result.busy) { Text("Create") } },
        dismissButton = { TextButton(onClick = { creating = false }, enabled = !result.busy) { Text("Cancel") } })
    deleting?.let { item -> Confirm("Delete worktree?", "${item.str("branch").removePrefix("refs/heads/")}\n${item.str("path")}\n\nThe branch is kept.", "Delete", { deleting = null }) {
        if (writable) request("delete", "path" to item.str("path"))
    } }
}

@Composable
internal fun SkillsScreen(state: MobileState, insert: (String) -> Unit) {
    var search by remember { mutableStateOf("") }
    val catalog = state.info.items("skills").filter { "/${it.str("name")}" !in nativeCommands }.sortedBy { it.str("name") }
    ScreenColumn {
        Section("Available skills", "Commands load instructions in the daemon. A skill does not grant tool permissions.")
        Field("Find a skill", search, { search = it })
        state.info.words("skill_errors").forEach { Failure(it) }
        if (catalog.isEmpty()) Muted("No skills advertised for this workspace.")
        catalog.filter { (it.str("name") + " " + it.str("description")).contains(search.trim(), ignoreCase = true) }.forEach { skill -> key(skill.str("name")) {
            val name = "/${skill.str("name")}"
            Panel {
                Folding(listOf(name, skill.str("argument-hint")).filter(String::isNotBlank).joinToString(" "), skill.str("source"), color = Mint) {
                    Markdown(skill.str("description"))
                    val descriptions = skill.obj("argument-descriptions")
                    (skill.words("arguments") + descriptions.keys).distinct().forEachIndexed { index, arg ->
                        Text("${index + 1}. $arg${descriptions.str(arg).takeIf(String::isNotEmpty)?.let { ": $it" }.orEmpty()}")
                    }
                    for (category in listOf("scripts", "references", "assets")) {
                        val entries = skill.words(category)
                        if (entries.isNotEmpty()) Folding(category.replaceFirstChar(Char::uppercaseChar)) { entries.forEach { Muted(it) } }
                        Failure(skill.str("${category}_error"))
                    }
                    for (field in listOf("license", "compatibility")) if (skill.str(field).isNotBlank()) Muted("$field: ${skill.str(field)}")
                    if (skill.obj("metadata").isNotEmpty()) CodeBlock(pretty(skill.obj("metadata")), "Metadata")
                    Button(onClick = { insert(name) }, enabled = state.canCompose) { Text("Insert command") }
                }
            }
        } }
    }
}
