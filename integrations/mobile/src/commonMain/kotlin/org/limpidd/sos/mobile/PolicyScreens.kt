package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.ktor.http.Url
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val decisionApis = listOf(
    Triple("openai_decisions", "OpenAI Decisions", "https://api.openai.com/v1/decisions"),
    Triple("typesafe", "TypeSafe", "https://api.typesafe.ai/v1/systemone"),
)

@Composable
internal fun PoliciesScreen(state: MobileState, controller: MobileController, done: () -> Unit) {
    val settings = remember(state.endpoint) { LoadState<Record>() }
    val action = remember(settings) { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    val online = state.connected && !state.historyBusy
    var editing by remember(settings, online) { mutableStateOf(false) }
    var confirmDanger by remember(settings, online) { mutableStateOf(false) }
    LaunchedEffect(settings, online) { if (online) settings.run { controller.ask("permissions.get") } }
    val current = settings.value
    val checkAvailable = state.info.int("permission_check_version") == 1 && current?.int("check_version") == 1
    fun set(mode: String, vararg fields: Pair<String, Any?>) {
        scope.launch {
            action.run {
                controller.ask("permissions.select", "mode" to mode, *fields).also {
                    check(it.kind == "permissions.selected" && it.str("mode") == mode) { "The daemon did not confirm the permission policy." }
                    done()
                }
            }
        }
    }
    ScreenColumn {
        SettingsLabel("Action approvals")
        if (settings.busy || action.busy && !editing) Progress(if (settings.busy) "Loading policy…" else "Saving policy…")
        Failure(settings.error)
        if (!editing) Failure(action.error)
        val enabled = online && current != null && !settings.busy && !action.busy
        val selected = current?.str("mode").orEmpty()
        val threshold = current?.int("confidence")
        val checkDetail = when {
            current != null && !checkAvailable -> "Update the daemon to configure AI Check."
            selected != "auto" || threshold == null -> "Let a decision model review requests."
            threshold == 0 -> "No checks at 0%. Tap to edit."
            else -> "Allow at $threshold% or higher. Tap to edit."
        }
        SettingsGroup(Modifier.selectableGroup()) {
            PolicyOption(ChatIcon.Shield, Sand, "Ask before", "Review each request yourself.",
                selected == "ask", enabled) { set("ask") }
            SettingsDivider(inset = true)
            PolicyOption(ChatIcon.Sparkles, Mint, "AI Check", checkDetail, selected == "auto", enabled && checkAvailable) {
                action.error = ""; editing = true
            }
            SettingsDivider(inset = true)
            PolicyOption(ChatIcon.Warning, Rose, "Danger", "Skip approval prompts for eligible actions.",
                selected == "danger", enabled) { confirmDanger = true }
        }
        Muted("This policy applies in both Sane and Slop. Implementation and review restrictions always take priority.", Modifier.padding(horizontal = 4.dp))
    }
    if (confirmDanger) SettingsDialog("Use Danger?", { confirmDanger = false }, text = {
        Text("Eligible actions, including file deletion, will no longer wait for you or AI Check. Sane and review restrictions still apply.")
    }, confirmButton = {
        Button(onClick = { confirmDanger = false; set("danger") }, colors = ButtonDefaults.buttonColors(containerColor = Rose)) { Text("Use Danger") }
    }, dismissButton = { TextButton(onClick = { confirmDanger = false }) { Text("Cancel") } })
    if (editing && current != null && checkAvailable) {
        AiCheckPanel(current, action, close = { action.error = ""; editing = false }) { threshold, draft, key ->
            val fields = mutableListOf<Pair<String, Any?>>("confidence" to threshold, "check_version" to 1)
            if (draft.isNotEmpty()) fields += "model_config" to draft
            if (key.isNotEmpty()) fields += "key" to key
            set("auto", *fields.toTypedArray())
        }
    }
}

@Composable
private fun PolicyOption(icon: ChatIcon, tint: Color, title: String, detail: String, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    val modifier = Modifier.fillMaxWidth().background(if (selected) tint.copy(alpha = .07f) else Color.Transparent)
        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = choose).alpha(if (enabled) 1f else .6f)
    SettingsRow(icon, tint, title, detail, modifier) {
        if (selected) Box(Modifier.size(21.dp).background(tint, CircleShape), contentAlignment = Alignment.Center) {
            ChatIcon.Check.Draw(Ink, Modifier.size(15.dp))
        } else Spacer(Modifier.size(21.dp).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
    }
}

@Composable
private fun AiCheckPanel(current: Record, action: LoadState<Record>, close: () -> Unit, save: (Int, Record, String) -> Unit) {
    val saved = current.obj("model_config")
    var threshold by remember { mutableIntStateOf(current.int("confidence") ?: 80) }
    var draft by remember { mutableStateOf(if (saved.isEmpty()) emptyRecord else obj(
        "protocol" to saved.str("protocol"), "endpoint" to saved.str("endpoint"), "model" to saved.str("model"))) }
    var keyText by remember { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    fun reusable(config: Record) = saved.flag("has_key") && saved.str("protocol") == config.str("protocol") && saved.str("endpoint") == config.str("endpoint")
    val hasConfig = draft.str("endpoint").isNotBlank() && draft.str("model").isNotBlank() && (keyText.isNotBlank() || reusable(draft))
    val api = decisionApis.firstOrNull { it.first == draft.str("protocol") }?.second ?: draft.str("protocol")
    SettingsPanel("AI Check", { if (!action.busy) { keyText = ""; close() } }, canClose = { !action.busy }) {
        SettingsGroup {
            Column(Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Minimum allow probability", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text("$threshold%", color = if (threshold == 0) Sand else Mint, style = MaterialTheme.typography.titleLarge)
                }
                Slider(value = threshold.toFloat(), onValueChange = { threshold = it.roundToInt() }, valueRange = 0f..100f, steps = 99,
                    enabled = !action.busy, colors = SliderDefaults.colors(thumbColor = Mint, activeTrackColor = Mint,
                        inactiveTrackColor = SelectedSurface, activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
                    modifier = Modifier.semantics { contentDescription = "Minimum allow probability"; stateDescription = "$threshold%" })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Muted("0% · No checks"); Muted("100%")
                }
            }
            SettingsDivider()
            SettingsRow(ChatIcon.Sparkles, Mint, "Change model",
                if (hasConfig) "API: $api\nModel: ${draft.str("model")}" else "Choose a decision model and enter its API key.",
                Modifier.fillMaxWidth().clickable(enabled = !action.busy, role = Role.Button) { choosing = true })
        }
        if (threshold == 0) Text("At 0%, eligible actions bypass AI Check. No verifier is called.", color = Sand, style = MaterialTheme.typography.bodyMedium)
        else Muted("Actions are allowed at or above the threshold. Scores aren't directly comparable across models and don't guarantee safety.")
        Failure(action.error)
        Button(onClick = { save(threshold, draft, keyText) }, modifier = Modifier.fillMaxWidth(), shape = CompactShape,
            enabled = !action.busy && (threshold == 0 || hasConfig)) { Text(if (action.busy) "Saving…" else "Save") }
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
    val valid = validDecisionEndpoint(endpoint.trim())
    SettingsDialog("Change decision model", ::back, text = {
        if (protocol.isEmpty()) SettingsGroup {
            decisionApis.forEachIndexed { index, (id, label, url) ->
                if (index > 0) SettingsDivider()
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) {
                    val same = initial.str("protocol") == id
                    protocol = id; endpoint = if (same) initial.str("endpoint") else url
                    model = if (same) initial.str("model") else ""; secret = if (same) initialKey else ""
                }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Chevron(MaterialTheme.colorScheme.onSurfaceVariant, -90f)
                }
            }
        } else {
            SettingsLabel(decisionApis.first { it.first == protocol }.second)
            Field("Complete API endpoint", endpoint, {
                if (it.trim() != endpoint.trim()) secret = ""
                endpoint = it
            }, lines = 2, isError = endpoint.isNotBlank() && !valid)
            if (endpoint.isNotBlank() && !valid) Muted("Use HTTPS, or HTTP on loopback, without URL credentials or fragments.")
            Field("Model ID", model, { model = it })
            Field("API key", secret, { secret = it }, secret = true)
            if (reusable(configuration)) Muted("Leave blank to keep the key for the same API and endpoint.")
            Muted("Nothing is sent to the daemon until you save the policy.")
        }
    }, confirmButton = {
        if (protocol.isNotEmpty()) Button(onClick = { accept(configuration, secret.trim()) }, enabled = valid && model.isNotBlank()) { Text("Use model") }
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
    val action = remember(listing) { LoadState<Unit>() }
    val scope = rememberCoroutineScope()
    var approval by remember(listing) { mutableStateOf<Record?>(null) }
    var tokenFor by remember(listing) { mutableStateOf<Record?>(null) }
    var notice by remember(listing) { mutableStateOf("") }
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
        val servers = listing.value?.items("servers").orEmpty()
        val workspace = listing.value?.str("workspace").orEmpty()
        if (workspace.isNotBlank()) Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChatIcon.Folder.Draw(MaterialTheme.colorScheme.onSurfaceVariant)
            Muted(workspace)
        }
        if (listing.busy && listing.value == null) Progress("Loading servers…")
        if (action.busy) FlowActions {
            Progress("Updating server…")
            TextButton(onClick = { controller.task { controller.ask("mcp.cancel") } }) { Text("Cancel request") }
        }
        Failure(listing.error)
        Failure(action.error)
        if (notice.isNotBlank()) Muted(notice)
        listing.value?.items("issues")?.forEach { Failure("${it.str("scope")} · ${it.str("name")}: ${it.str("message")}") }
        if (listing.value != null && servers.isEmpty()) SettingsGroup {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChatIcon.Plug.Draw(Lagoon, Modifier.size(28.dp))
                Text("No servers in this workspace", style = MaterialTheme.typography.titleMedium)
            }
        }
        if (servers.isNotEmpty()) {
            SettingsGroup {
                servers.forEachIndexed { index, server ->
                    if (index > 0) SettingsDivider()
                    key(server.str("name"), server.str("identity")) {
                        McpServer(server, interactive = online && !action.busy && !listing.busy, onConnection = {
                            notice = ""
                            val connected = server.str("state") == "connected"
                            if (!connected && !server.flag("trusted")) approval = server
                            else scope.launch { action.run { if (connected) manage(server, "disconnect") else connect(server) } }
                        }, onEnable = { enabled ->
                            scope.launch { action.run { manage(server, "enable", "enabled" to enabled) } }
                        })
                    }
                }
            }
            Muted("Turning off tools keeps the connection open. This choice applies across workspaces by server name.", Modifier.padding(horizontal = 4.dp))
        }
        Muted("Add, edit or remove servers in .sos/mcps.json on the daemon host.", Modifier.padding(horizontal = 4.dp))
    }
    approval?.let { item ->
        SettingsDialog("Approve MCP configuration?", { approval = null }, text = {
            val config = item.obj("config")
            Text("${item.str("name")} · ${item.str("scope")}", style = MaterialTheme.typography.titleMedium)
            if (config.str("type") == "http") Text(config.str("url"))
            else Muted("Local programs run with the daemon user's privileges.")
            Muted("Review this exact configuration before connecting.")
            CodeBlock(pretty(config), "Configuration")
        }, confirmButton = { Button(onClick = {
            approval = null
            scope.launch { action.run { manage(item, "trust", "accepted" to true); connect(item) } }
        }, enabled = online && !action.busy) { Text("Approve and connect") } }, dismissButton = { TextButton(onClick = { approval = null }) { Text("Cancel") } })
    }
    tokenFor?.let { item ->
        var secret by remember(item) { mutableStateOf("") }
        SettingsDialog("MCP bearer token", { tokenFor = null }, text = {
            Text(item.str("name"), style = MaterialTheme.typography.titleMedium)
            Text(item.obj("config").str("url"))
            Field("Bearer token", secret, { secret = it }, secret = true)
            Muted("The daemon stores this token separately from its configuration.")
        }, confirmButton = { Button(onClick = {
            val entered = secret.trim(); secret = ""; tokenFor = null
            scope.launch { action.run { manage(item, "token", "token" to entered); connect(item) } }
        }, enabled = online && secret.isNotBlank() && !action.busy) { Text("Save and connect") } }, dismissButton = { TextButton(onClick = { tokenFor = null }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun McpServer(server: Record, interactive: Boolean, onConnection: () -> Unit, onEnable: (Boolean) -> Unit) {
    val name = server.str("name")
    val config = server.obj("config")
    val state = server.str("state")
    val connected = state == "connected"
    val enabled = config.flag("enabled")
    val (status, tint) = when (state) {
        "connected" -> "Connected" to Mint
        "connecting" -> "Connecting…" to Lagoon
        "needs_trust" -> "Approval needed" to Sand
        "needs_auth" -> "Sign-in needed" to Sand
        "failed" -> "Connection failed" to Sand
        else -> "Disconnected" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    val detail = buildList {
        add(server.str("scope").replaceFirstChar(Char::uppercaseChar))
        when (config.str("type")) {
            "http" -> add("HTTP")
            "stdio" -> add("stdio")
        }
        if (connected) server.int("tool_count")?.let { add(if (it == 1) "1 tool" else "$it tools") }
    }.joinToString(" · ")
    ConnectionItem(name, status, tint, detail) {
        Failure(server.str("error"))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ConnectionAction(if (connected) "Disconnect" else "Connect", interactive && state != "connecting", onConnection)
            Row(Modifier.heightIn(min = 48.dp).toggleable(enabled, enabled = interactive, role = Role.Switch, onValueChange = onEnable)
                .semantics { contentDescription = "Tools for $name" },
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Tools", style = MaterialTheme.typography.labelLarge)
                Switch(checked = enabled, enabled = interactive, onCheckedChange = null, colors = SwitchDefaults.colors(
                    checkedTrackColor = Lagoon, checkedThumbColor = Ink, uncheckedTrackColor = WorkspaceBottom,
                    uncheckedBorderColor = MaterialTheme.colorScheme.outline, uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant))
            }
        }
    }
}
