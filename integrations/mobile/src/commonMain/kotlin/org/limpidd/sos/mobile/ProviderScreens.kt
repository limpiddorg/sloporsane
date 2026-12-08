package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ProvidersScreen(state: MobileState, controller: MobileController, done: () -> Unit) {
    val list = remember(state.endpoint) { LoadState<Record>() }
    val action = remember { LoadState<Unit>() }
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Record?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Record?>(null) }
    var confirm by remember { mutableStateOf<ActionConfirmation?>(null) }
    var device by remember { mutableStateOf<Record?>(null) }
    var authJob by remember { mutableStateOf<Job?>(null) }
    val online = state.connected && !state.historyBusy
    val canSelect = online && !state.constructing && !state.archive
    suspend fun refresh() = list.run { controller.ask("provider.list") }
    suspend fun select(id: String) {
        val current = controller.state.value
        if (!current.constructing && !current.archive) {
            controller.ask("provider.select", "provider" to id)
            done()
        } else {
            editing = null
            refresh()
        }
    }
    fun selecting(id: String, run: () -> Unit) {
        if (canSelect && state.sessionId.isNotBlank()) {
            confirm = ActionConfirmation("Select provider?", "Connecting ${if (id == state.info.str("provider")) "this provider again" else "a different provider"} starts a new conversation. The current session is saved${if (state.busy) " and its execution is stopped" else ""}.", "Continue", run)
        } else run()
    }
    fun cancelAuthorization() {
        val flow = device?.str("authId").orEmpty()
        authJob?.cancel()
        device = null
        if (online) controller.task { controller.ask("auth.cancel", "authId" to flow) }
    }
    LaunchedEffect(online) { if (online) refresh() else { editing = null; device = null } }
    ScreenColumn {
        Section("Model providers", "Credentials are saved only on the daemon host, not in chat or on this device. OpenAI browser sign-in requires a local integration on that host.")
        if (!canSelect && online) Muted("Finish implementation before starting a conversation with a different provider. Use Model & reasoning to change its model without detaching.")
        if (list.busy || action.busy) Progress(if (list.busy) "Loading providers…" else "Connecting…")
        Failure(list.error)
        Failure(action.error)
        for (provider in list.value?.items("providers").orEmpty()) key(provider.str("id")) {
            val id = provider.str("id")
            val active = state.info.str("provider") == id
            Panel {
                Section(provider.str("name").ifBlank { id }, provider.str("base_url"))
                Muted(listOfNotNull("Selected".takeIf { active }, if (provider.flag("connected")) authenticationLabel(provider.str("auth_method")) else "Not connected",
                    provider.str("model").takeIf(String::isNotEmpty)).joinToString(" · "))
                FlowActions {
                    if (provider.flag("connected")) OutlinedButton(onClick = {
                        selecting(id) { scope.launch { action.run { select(id) } } }
                    }, enabled = canSelect && !action.busy) { Text("Use provider") }
                    if (!provider.flag("custom")) Button(onClick = { editing = provider }, enabled = online && !action.busy) {
                        Text(if (provider.flag("connected")) "Reconnect" else "Connect")
                    }
                    else TextButton(onClick = { deleting = provider }, enabled = online && !action.busy && !active) { Text("Delete", color = Rose) }
                }
            }
        }
        FlowActions {
            Button(onClick = { creating = true }, enabled = online && !action.busy) { Text("Add custom provider") }
            TextButton(onClick = { scope.launch { refresh() } }, enabled = online && !list.busy && !action.busy) { Text("Refresh") }
        }
    }
    editing?.let { provider ->
        val id = provider.str("id")
        var keyText by remember(id) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { if (!action.busy) editing = null }, title = { Text("Connect ${provider.str("name")}") }, text = {
            Column(Modifier.heightIn(max = 410.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("API key", keyText, { keyText = it }, secret = true)
                if (id == "openai") Muted("Use an API key or sign in with a device code for Codex.")
                if (action.busy) Progress("Connecting…")
                Failure(action.error)
            }
        }, confirmButton = {
            FlowActions {
                if (id == "openai") OutlinedButton(onClick = {
                    selecting(id) {
                        authJob = scope.launch { action.run {
                            val started = controller.ask("auth.start", "provider" to id, "method" to "device")
                            device = started
                            while (true) {
                                delay(800)
                                val result = controller.ask("auth.poll", "authId" to started.str("authId"))
                                if (result.kind == "auth.saved") break
                                require(result.kind == "auth.pending") { "Unexpected authorization response." }
                            }
                            device = null
                            select(id)
                        }; device = null }
                    }
                }, enabled = online && !action.busy) { Text("Device code") }
                Button(onClick = {
                    selecting(id) {
                        val secret = keyText.trim(); keyText = ""
                        authJob = scope.launch { action.run {
                            controller.ask("auth.api", "provider" to id, "key" to secret)
                            select(id)
                        } }
                    }
                }, enabled = online && keyText.isNotBlank() && !action.busy) { Text("Save API key") }
            }
        }, dismissButton = { TextButton(onClick = {
            if (action.busy) cancelAuthorization() else editing = null
        }) { Text("Cancel") } })
    }
    device?.let { flow ->
        AlertDialog(onDismissRequest = ::cancelAuthorization, title = { Text("Authorize OpenAI") }, text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(flow.str("instructions"))
                OpenLink(flow.str("url")); Copy(flow.str("instructions"), "Copy instructions")
                Progress("Waiting for authorization…")
            }
        }, confirmButton = { TextButton(onClick = ::cancelAuthorization) { Text("Cancel authorization") } })
    }
    if (creating) {
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { if (!action.busy) creating = false }, title = { Text("Add custom provider") }, text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("Name", name, { name = it })
                Field("API base URL (including /v1)", url, { url = it })
                Field("API key (optional)", secret, { secret = it }, secret = true)
                Muted("The daemon contacts this OpenAI-compatible endpoint. Use HTTPS for credentials.")
                if (action.busy) Progress("Checking model catalogue…")
                Failure(action.error)
            }
        }, confirmButton = { Button(onClick = {
            val entered = secret.trim(); secret = ""
            authJob = scope.launch { action.run {
                list.value = controller.ask("provider.create", "name" to name.trim(), "base_url" to url.trim(), "key" to entered)
                creating = false
            } }
        }, enabled = online && !action.busy && name.isNotBlank() && url.isNotBlank()) { Text("Add provider") } }, dismissButton = {
            TextButton(onClick = { if (action.busy) cancelAuthorization() else creating = false }) { Text("Cancel") }
        })
    }
    deleting?.let { provider ->
        val name = provider.str("name")
        Confirm("Delete $name?", "Remove the provider definition and its credentials from the daemon. Saved sessions are not deleted.", "Delete", { deleting = null }) {
            scope.launch { action.run { list.value = controller.ask("provider.delete", "provider" to provider.str("id")) } }
        }
    }
    confirm?.let { next -> Confirm(next.title, next.body, next.accept, { confirm = null }, next.run) }
}

@Composable
internal fun ModelsScreen(state: MobileState, controller: MobileController, done: () -> Unit) {
    val list = remember(state.endpoint) { LoadState<Record>() }
    val selection = remember { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    var catalogJob by remember { mutableStateOf<Job?>(null) }
    var query by remember { mutableStateOf("") }
    var model by remember(state.endpoint) { mutableStateOf<Record?>(null) }
    val online = state.connected && !state.historyBusy
    val writable = online && !state.archive
    fun load() { catalogJob = scope.launch { list.run { controller.ask("model.list") } } }
    LaunchedEffect(online) { if (online) load() else catalogJob?.cancel() }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Panel {
            Section("Current selection")
            AgentContext(state.info)
            if (state.busy && state.info.str("execution_model").isNotEmpty()) Muted("In use: ${state.info.str("execution_model")} · ${reasoningLabel(state.info.str("execution_reasoning"))}")
            FlowActions {
                TextButton(onClick = { scope.launch { selection.run { controller.ask("reasoning.next") } } }, enabled = writable && !selection.busy && !list.busy) { Text("Next reasoning level") }
                if (list.busy) TextButton(onClick = {
                    catalogJob?.cancel(); controller.task { controller.ask("model.cancel") }
                }) { Text("Cancel load") }
                else TextButton(onClick = ::load, enabled = online && !selection.busy) { Text("Reload catalogue") }
            }
        }
        Field("Search model or provider", query, { query = it })
        if (list.busy) Progress("Loading model catalogue…")
        Failure(list.error)
        Failure(selection.error)
        val models = list.value?.items("models").orEmpty().filter {
            listOf(it.str("provider"), it.str("provider_name"), it.str("model"), authenticationLabel(it.str("auth_method"))).any { field -> field.contains(query.trim(), ignoreCase = true) }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (error in list.value?.items("errors").orEmpty()) item { Failure("${error.str("provider")}: ${error.str("error")}") }
            if (!list.busy && list.value != null && models.isEmpty()) item { Muted("No matching models. Connect a provider if the catalogue is empty.") }
            items(models, key = { "${it.str("provider")}:${it.str("model")}" }) { row ->
                Panel {
                    Section(row.str("model"), row.str("provider_name").ifBlank { row.str("provider") } + " · " + authenticationLabel(row.str("auth_method")))
                    Muted("Context: ${row.long("max_context")?.toString() ?: "unknown"} · Images: ${row.str("image_input").ifEmpty { "unknown" }}")
                    TextButton(onClick = { model = row }, enabled = writable && !selection.busy && !list.busy) { Text("Set context and use") }
                }
            }
        }
    }
    model?.let { picked ->
        val maximum = picked.long("max_context")
        val current = picked.str("provider") == state.info.str("provider") && picked.str("model") == state.info.str("model")
        var limit by remember(picked) { mutableStateOf(((if (current) state.info.long("context_limit") else null) ?: maximum)?.toString().orEmpty()) }
        val count = limit.toLongOrNull()
        val valid = count != null && count >= 32_768 && (maximum == null || count <= maximum)
        AlertDialog(onDismissRequest = { if (!selection.busy) model = null }, title = { Text("Context budget") }, text = {
            Column {
                Muted("${picked.str("model")} · Minimum 32768 tokens${maximum?.let { ", maximum $it" }.orEmpty()}.")
                Field("Maximum tokens", limit, { limit = it.filter(Char::isDigit) })
                if (selection.busy) Progress("Saving model…")
                Failure(selection.error)
            }
        }, confirmButton = {
            Button(onClick = { scope.launch { selection.run {
                controller.ask("model.select", "provider" to picked.str("provider"), "model" to picked.str("model"), "context_limit" to count)
                    .also { model = null; done() }
            } } }, enabled = valid && writable && !selection.busy) { Text("Use model") }
        }, dismissButton = { TextButton(onClick = { model = null }, enabled = !selection.busy) { Text("Cancel") } })
    }
}

private fun authenticationLabel(method: String) = when (method) {
    "api" -> "API key"
    "browser", "device" -> "Codex"
    else -> "Unknown authorization"
}
