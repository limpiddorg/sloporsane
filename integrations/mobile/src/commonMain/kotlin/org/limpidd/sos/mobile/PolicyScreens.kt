package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.ktor.http.Url
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val decisionApis = listOf(
    Triple("openai_decisions", "OpenAI Decisions", "https://api.openai.com/v1/decisions"),
    Triple("typesafe", "TypeSafe", "https://api.typesafe.ai/v1/systemone"),
)

@Composable
internal fun PoliciesScreen(state: MobileState, controller: MobileController, done: () -> Unit) {
    val settings = remember(state.endpoint) { LoadState<Record>() }
    val action = remember { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var confirmDanger by remember { mutableStateOf(false) }
    var threshold by remember { mutableStateOf(80) }
    var draft by remember { mutableStateOf(emptyRecord) }
    var keyText by remember { mutableStateOf("") }
    val online = state.connected && !state.historyBusy
    LaunchedEffect(online) { if (online) settings.run { controller.ask("permissions.get") } else { editing = false; choosing = false; keyText = "" } }
    val current = settings.value
    val saved = current?.obj("model_config") ?: emptyRecord
    val checkAvailable = state.info.int("permission_check_version") == 1 && current?.int("check_version") == 1
    fun set(mode: String) {
        scope.launch {
            action.run {
                val fields = mutableListOf<Pair<String, Any?>>("mode" to mode)
                if (mode == "auto") {
                    fields += listOf("confidence" to threshold, "check_version" to 1)
                    if (draft.isNotEmpty()) fields += "model_config" to draft
                    if (keyText.isNotEmpty()) fields += "key" to keyText
                }
                controller.ask("permissions.select", *fields.toTypedArray()).also { keyText = ""; done() }
            }
        }
    }
    fun reusable(config: Record) = saved.flag("has_key") && saved.str("protocol") == config.str("protocol") && saved.str("endpoint") == config.str("endpoint")
    ScreenColumn {
        Section("Permission policy", "Independent of Sane or Slop. Implementation and review restrictions always take priority.")
        if (settings.busy || action.busy) Progress(if (settings.busy) "Loading policy…" else "Saving policy…")
        Failure(settings.error)
        Failure(action.error)
        val selected = current?.str("mode").orEmpty()
        for ((mode, title, description) in listOf(
            Triple("ask", "Ask before", "Review actions that require permission."),
            Triple("auto", "AI Check", "Use a separate decision model to estimate whether to allow an action."),
            Triple("danger", "Danger", "Bypass permission prompts for eligible actions."),
        )) Panel {
            Section(title, description)
            if (mode == selected) Text("Current policy", color = Mint)
            Button(onClick = {
                when (mode) {
                    "ask" -> set(mode)
                    "danger" -> confirmDanger = true
                    else -> {
                        draft = if (saved.isEmpty()) emptyRecord else obj("protocol" to saved.str("protocol"), "endpoint" to saved.str("endpoint"), "model" to saved.str("model"))
                        keyText = ""; threshold = current?.int("confidence") ?: 80; editing = true
                    }
                }
            }, enabled = online && current != null && !action.busy && (mode != "auto" || checkAvailable)) { Text(if (mode == "auto") "Configure AI Check" else "Use $title") }
            if (mode == "auto" && current != null && !checkAvailable) Muted("This daemon does not advertise configurable AI Check v1.")
        }
    }
    if (confirmDanger) Confirm("Use Danger?", "Eligible actions will no longer wait for a human or AI Check. Sane and review restrictions still apply.", "Use Danger", { confirmDanger = false }) { set("danger") }
    if (editing && !choosing) {
        val hasConfig = draft.str("endpoint").isNotBlank() && draft.str("model").isNotBlank() && (keyText.isNotBlank() || reusable(draft))
        fun dismiss() { if (!action.busy) { keyText = ""; editing = false } }
        AlertDialog(onDismissRequest = ::dismiss, title = { Text("Configure AI Check") }, text = {
            Column(Modifier.heightIn(max = 410.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasConfig) {
                    Text("API: ${decisionApis.firstOrNull { it.first == draft.str("protocol") }?.second ?: draft.str("protocol")}")
                    Text("Model: ${draft.str("model")}")
                }
                TextButton(onClick = { choosing = true }, enabled = !action.busy) { Text("Change model") }
                Text("Minimum probability of allow: $threshold%")
                Slider(value = threshold.toFloat(), onValueChange = { threshold = it.toInt() }, valueRange = 0f..100f, steps = 99, enabled = !action.busy)
                Muted(if (threshold == 0) "At 0%, no verifier is called. Eligible actions bypass AI Check." else "This is a model estimate, not a safety guarantee. Scores from different models are not calibrated equivalents.")
                Failure(action.error)
            }
        }, confirmButton = {
            Button(onClick = { set("auto") }, enabled = online && checkAvailable && !action.busy && (threshold == 0 || hasConfig)) { Text(if (action.busy) "Saving…" else "Save") }
        }, dismissButton = { TextButton(onClick = ::dismiss, enabled = !action.busy) { Text("Cancel") } })
    }
    if (choosing) DecisionModelEditor(draft, keyText, ::reusable, { choosing = false }) { model, secret ->
        draft = model; keyText = secret; choosing = false
    }
}

@Composable
private fun DecisionModelEditor(initial: Record, initialKey: String, reusable: (Record) -> Boolean, close: () -> Unit,
                                accept: (Record, String) -> Unit) {
    var protocol by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    fun back() { if (protocol.isEmpty()) close() else { protocol = ""; secret = "" } }
    val configuration = obj("protocol" to protocol, "endpoint" to endpoint.trim(), "model" to model.trim())
    AlertDialog(onDismissRequest = ::back, title = { Text("Change decision model") }, text = {
        Column(Modifier.heightIn(max = 390.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (protocol.isEmpty()) for ((id, label, url) in decisionApis) {
                OutlinedButton(onClick = {
                    val same = initial.str("protocol") == id
                    protocol = id; endpoint = if (same) initial.str("endpoint") else url
                    model = if (same) initial.str("model") else ""; secret = if (same) initialKey else ""
                }, modifier = Modifier.fillMaxWidth()) { Text(label) }
            } else {
                Field("Complete API endpoint", endpoint, { endpoint = it })
                Field("Model ID", model, { model = it })
                Field("API key", secret, { secret = it }, secret = true)
                if (reusable(configuration)) Muted("Leave blank to keep the key for the same API and endpoint.")
                Muted("Nothing is sent to the daemon until you save the policy.")
                if (endpoint.isNotBlank() && !validDecisionEndpoint(endpoint.trim())) Muted("Use HTTPS, or HTTP on loopback, without URL credentials or fragments.")
            }
        }
    }, confirmButton = {
        if (protocol.isNotEmpty()) Button(onClick = { accept(configuration, secret.trim()) }, enabled = validDecisionEndpoint(endpoint.trim()) && model.isNotBlank()) { Text("Use model") }
        else TextButton(onClick = close) { Text("Cancel") }
    }, dismissButton = { if (protocol.isNotEmpty()) TextButton(onClick = ::back) { Text("Back") } })
}

private fun validDecisionEndpoint(value: String): Boolean {
    if (value.any { it.isWhitespace() || it.isISOControl() || it in "#@\\" }) return false
    val url = runCatching { Url(value) }.getOrNull() ?: return false
    return url.encodedPath.length > 1 && url.host.isNotEmpty() && (value.startsWith("https://", true) ||
        (value.startsWith("http://", true) && url.host.lowercase().trim('[', ']') in listOf("localhost", "127.0.0.1", "::1")))
}

@Composable
internal fun McpsScreen(state: MobileState, controller: MobileController) {
    val listing = remember(state.endpoint, state.info.str("configuration_workspace")) { LoadState<Record>() }
    val action = remember { LoadState<Unit>() }
    val scope = rememberCoroutineScope()
    var approval by remember { mutableStateOf<Record?>(null) }
    var tokenFor by remember { mutableStateOf<Record?>(null) }
    var notice by remember { mutableStateOf("") }
    val online = state.connected && !state.historyBusy
    suspend fun manage(item: Record, kind: String, vararg fields: Pair<String, Any?>): Record {
        val result = controller.ask("mcp.$kind", "name" to item.str("name"), "identity" to item.str("identity"), *fields)
        require(result.kind == "mcp.listed") { "Unexpected MCP response." }
        listing.value = result
        return result
    }
    suspend fun connect(item: Record) {
        val refreshed = manage(item, "connect").items("servers").firstOrNull { it.str("identity") == item.str("identity") && it.str("name") == item.str("name") }
            ?: error("MCP configuration changed. Review it and connect again.")
        if (refreshed.str("state") == "needs_auth") {
            if (refreshed.obj("config").str("authentication") == "token") tokenFor = refreshed
            else notice = "Complete MCP browser authorization in a local SOS integration on the daemon host, then connect again here."
        }
    }
    LaunchedEffect(listing, online) {
        if (!online) { approval = null; tokenFor = null; return@LaunchedEffect }
        while (true) {
            if (!action.busy && approval == null && tokenFor == null) listing.run { controller.ask("mcp.list") }
            delay(3_000)
        }
    }
    ScreenColumn {
        Section("MCP servers", "Add, edit and remove servers in .sos/mcps.json on the daemon host. Connection and tool availability are independent.")
        listing.value?.str("workspace")?.let { Muted(it) }
        if (action.busy || listing.busy && listing.value == null) Progress(if (action.busy) "Updating server…" else "Loading servers…")
        if (action.busy) TextButton(onClick = { controller.task { controller.ask("mcp.cancel") } }) { Text("Cancel request") }
        Failure(listing.error)
        Failure(action.error)
        if (notice.isNotBlank()) Muted(notice)
        listing.value?.items("issues")?.forEach { Failure("${it.str("scope")} · ${it.str("name")}: ${it.str("message")}") }
        val servers = listing.value?.items("servers").orEmpty()
        if (listing.value != null && servers.isEmpty()) Muted("No effective MCP configurations for this workspace.")
        for (server in servers) key(server.str("name"), server.str("identity")) {
            val config = server.obj("config")
            val connected = server.str("state") == "connected"
            val enabled = config.flag("enabled")
            val busy = action.busy || listing.busy
            Panel {
                Section(server.str("name"), server.str("scope"))
                Text("${server.str("state").replace('_', ' ').replaceFirstChar(Char::uppercaseChar)} · ${if (enabled) "Enabled" else "Disabled"}${if (connected) " · ${server.int("tool_count") ?: 0} tools" else ""}", color = if (connected) Mint else Sand)
                Failure(server.str("error"))
                FlowActions {
                    Button(onClick = {
                        notice = ""
                        if (!connected && !server.flag("trusted")) approval = server
                        else scope.launch { action.run { if (connected) manage(server, "disconnect") else connect(server) } }
                    }, enabled = online && !busy && server.str("state") != "connecting") { Text(if (connected) "Disconnect" else "Connect") }
                    OutlinedButton(onClick = {
                        scope.launch { action.run { manage(server, "enable", "enabled" to !enabled) } }
                    }, enabled = online && !busy) { Text(if (enabled) "Disable" else "Enable") }
                }
            }
        }
    }
    approval?.let { item ->
        AlertDialog(onDismissRequest = { approval = null }, title = { Text("Approve exact MCP configuration?") }, text = {
            Column(Modifier.heightIn(max = 410.dp).verticalScrollCompat()) {
                Text("${item.str("scope")} / ${item.str("name")}")
                Muted("Local programs run with the daemon user's privileges. Review this exact configuration before connecting.")
                CodeBlock(pretty(item.obj("config")), "Configuration")
            }
        }, confirmButton = { Button(onClick = {
            approval = null
            scope.launch { action.run { manage(item, "trust", "accepted" to true); connect(item) } }
        }, enabled = online && !action.busy) { Text("Approve and connect") } }, dismissButton = { TextButton(onClick = { approval = null }) { Text("Cancel") } })
    }
    tokenFor?.let { item ->
        var secret by remember(item) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { tokenFor = null }, title = { Text("MCP bearer token") }, text = {
            Column {
                Text("${item.str("name")} · ${item.obj("config").str("url")}")
                Field("Bearer token", secret, { secret = it }, secret = true)
                Muted("The daemon stores this token separately from its configuration.")
            }
        }, confirmButton = { Button(onClick = {
            val entered = secret.trim(); secret = ""; tokenFor = null
            scope.launch { action.run { manage(item, "token", "token" to entered); connect(item) } }
        }, enabled = online && secret.isNotBlank() && !action.busy) { Text("Save and connect") } }, dismissButton = { TextButton(onClick = { tokenFor = null }) { Text("Cancel") } })
    }
}
