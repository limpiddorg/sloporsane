@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal val providerNames = mapOf("openai" to "OpenAI", "openrouter" to "OpenRouter")

private fun providerLabel(provider: Record): String {
    val id = provider.str("id")
    return providerNames[id] ?: provider.str("name").ifBlank { id }
}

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
    LaunchedEffect(list, online) {
        if (online) refresh() else {
            editing = null; creating = false; deleting = null; confirm = null; device = null
        }
    }
    ScreenColumn {
        val providers = list.value?.items("providers").orEmpty()
        val interactive = online && !list.busy && !action.busy
        SettingsLabel("Connections") {
            IconButton(onClick = { scope.launch { refresh() } }, enabled = interactive,
                modifier = Modifier.semantics { contentDescription = "Refresh providers" }) {
                ChatIcon.Refresh.Draw(LocalContentColor.current, Modifier.size(20.dp))
            }
        }
        if (!canSelect && online) Muted("Finish implementation before switching providers. Use Model & reasoning to change the model in this conversation.")
        if (list.busy || action.busy && editing == null && !creating) Progress(if (list.busy) "Loading providers…" else "Updating providers…")
        Failure(list.error)
        if (editing == null && !creating) Failure(action.error)
        if (providers.isNotEmpty()) SettingsGroup {
            providers.forEachIndexed { index, provider ->
                if (index > 0) SettingsDivider()
                val id = provider.str("id")
                val active = state.info.str("provider") == id
                val connected = provider.flag("connected")
                val custom = provider.flag("custom")
                val (status, tint) = when {
                    active && connected -> "Selected" to Lagoon
                    connected -> "Connected" to SaneModeColor
                    else -> "Not connected" to MaterialTheme.colorScheme.onSurfaceVariant
                }
                val detail = buildList {
                    if (active && !connected) add("Selected")
                    when {
                        custom -> add(provider.str("base_url"))
                        connected -> add(authenticationLabel(provider.str("auth_method")))
                        id == "openai" -> add("API key or Codex device code")
                        else -> add("API key")
                    }
                    if (active && provider.str("model").isNotBlank()) add(provider.str("model"))
                }.joinToString(" · ")
                ConnectionItem(providerLabel(provider), status, tint, detail) {
                    FlowActions {
                        if (connected) ConnectionAction("Use provider", canSelect && interactive) {
                            selecting(id) { scope.launch { action.run { select(id) } } }
                        }
                        val edit = { action.error = ""; editing = provider }
                        when {
                            custom -> TextButton(onClick = { deleting = provider }, enabled = interactive && !active,
                                colors = ButtonDefaults.textButtonColors(contentColor = Rose)) { Text("Delete") }
                            connected -> TextButton(onClick = edit, enabled = interactive) { Text("Reconnect") }
                            else -> ConnectionAction("Connect", interactive, edit)
                        }
                    }
                }
            }
        }
        SettingsGroup {
            SettingsRow("Add custom provider", "OpenAI-compatible endpoint",
                Modifier.fillMaxWidth().clickable(enabled = interactive, role = Role.Button) { action.error = ""; creating = true })
        }
        Muted("Credentials are saved only on the daemon host.", Modifier.padding(horizontal = 4.dp))
    }
    editing?.let { provider ->
        val id = provider.str("id")
        var keyText by remember(id) { mutableStateOf("") }
        SettingsDialog("Connect ${providerLabel(provider)}", { if (!action.busy) editing = null }, text = {
            if (id == "openai") {
                OutlinedButton(modifier = Modifier.fillMaxWidth(), shape = CompactShape, onClick = {
                    selecting(id) {
                        keyText = ""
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
                }, enabled = online && !action.busy) { Text("Sign in with a device code") }
                Muted("Use a device code for Codex or enter an API key below. Browser sign-in requires a local app on the daemon host.")
            }
            Field("API key", keyText, { keyText = it }, secret = true, enabled = !action.busy)
            if (action.busy) Progress("Connecting…")
            Failure(action.error)
        }, confirmButton = {
            Button(onClick = {
                selecting(id) {
                    val secret = keyText.trim(); keyText = ""
                    authJob = scope.launch { action.run {
                        controller.ask("auth.api", "provider" to id, "key" to secret)
                        select(id)
                    } }
                }
            }, enabled = online && keyText.isNotBlank() && !action.busy) { Text("Save API key") }
        }, dismissButton = { TextButton(onClick = {
            if (action.busy) cancelAuthorization() else editing = null
        }) { Text("Cancel") } })
    }
    device?.let { flow ->
        SettingsDialog("Authorize OpenAI", ::cancelAuthorization, text = {
            Text(flow.str("instructions"))
            FlowActions { OpenLink(flow.str("url")); Copy(flow.str("instructions"), "Copy instructions") }
            Progress("Waiting for authorization…")
        }, confirmButton = { TextButton(onClick = ::cancelAuthorization) { Text("Cancel authorization") } })
    }
    if (creating) {
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        SettingsDialog("Add custom provider", { if (!action.busy) creating = false }, text = {
            Field("Name", name, { name = it }, enabled = !action.busy)
            Field("API base URL (including /v1)", url, { url = it }, enabled = !action.busy)
            Field("API key (optional)", secret, { secret = it }, secret = true, enabled = !action.busy)
            Muted("The daemon contacts this OpenAI-compatible endpoint. Use HTTPS for credentials.")
            if (action.busy) Progress("Checking model catalogue…")
            Failure(action.error)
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

private fun Record.sessionSelection() = ModelSelection(str("provider"), str("model"), long("context_limit"), str("reasoning"))

@Composable
private fun ReasoningPicker(state: MobileState, controller: MobileController, saving: LoadState<Record>) {
    val selection = state.info.sessionSelection()
    if (selection.model.isEmpty() || selection.provider.isEmpty()) return
    val cached = if (state.info["reasoning_levels"] is JsonArray) state.info.words("reasoning_levels") else null
    key(state.endpoint, state.sessionId) {
        ReasoningPicker(controller, selection, state.sessionReady, !state.archive, cached = cached, saving = saving) {
            saving.run { controller.selectReasoning(state, it) }
        }
    }
}

@Composable
private fun ReasoningPicker(controller: MobileController, selection: ModelSelection, online: Boolean, editable: Boolean,
                            forFlow: Boolean = false, cached: List<String>? = null, saving: LoadState<Record>? = null,
                            onChoose: suspend (String) -> Unit) {
    val load = remember(selection.provider, selection.model) { LoadState<List<String>>() }
    LaunchedEffect(load, online, cached) {
        if (online && cached == null) load.run { controller.reasoningLevels(selection, forFlow) }
    }
    val available = cached ?: load.value
    if (available.isNullOrEmpty()) {
        when {
            available == null && load.error.isNotEmpty() -> Failure(load.error)
            available == null -> Progress("Loading reasoning levels…")
            forFlow && selection.reasoning == null -> Muted("No reasoning levels available. Inherit from task.")
            else -> Muted("No reasoning levels available.")
        }
        return
    }

    val levels = if (forFlow) listOf("") + available else available
    fun labelOf(level: String) = reasoningLabel(level).ifEmpty { if (forFlow) "Inherit from task" else "Default" }
    val scope = rememberCoroutineScope()
    val busy = saving?.busy == true
    val enabled = online && editable && !busy && levels.size > 1
    val current = selection.reasoning.orEmpty()
    var preview by remember(load, levels, current) { mutableStateOf<String?>(null) }
    fun choose(level: String) {
        if (!enabled || level == current) { preview = null; return }
        scope.launch {
            onChoose(level)
            // On success, remember resets the preview when the confirmed level reaches Compose.
            if (!saving?.error.isNullOrEmpty()) preview = null
        }
    }
    val selected = preview ?: current
    val label = labelOf(selected)
    val colors = SliderDefaults.colors(inactiveTrackColor = SelectedSurface)
    // Lock input without flashing the disabled palette or resizing the bottom sheet.
    val sliderColors = if (busy) colors.copy(
        disabledThumbColor = colors.thumbColor, disabledActiveTrackColor = colors.activeTrackColor,
        disabledInactiveTrackColor = colors.inactiveTrackColor, disabledActiveTickColor = colors.activeTickColor,
        disabledInactiveTickColor = colors.inactiveTickColor,
    ) else colors
    var showSaving by remember(busy) { mutableStateOf(false) }
    if (busy) LaunchedEffect(Unit) { delay(400); showSaving = true }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (showSaving) Progress("Saving…", modifier = Modifier.size(14.dp))
            else BrainIcon(MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Thinking", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(label, style = MaterialTheme.typography.titleSmall)
        }
        Slider(value = levels.indexOf(selected).coerceAtLeast(0).toFloat(), colors = sliderColors,
            valueRange = 0f..levels.lastIndex.coerceAtLeast(1).toFloat(), steps = (levels.size - 2).coerceAtLeast(0),
            enabled = enabled, modifier = Modifier.semantics { contentDescription = "Thinking"; stateDescription = label },
            onValueChange = { preview = levels[it.roundToInt()] },
            onValueChangeFinished = { preview?.let { choose(it) } })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Muted(labelOf(levels.first()))
            if (levels.size > 1) Muted(labelOf(levels.last()))
        }
    }
}

@Composable
internal fun ModelsScreen(state: MobileState, controller: MobileController, done: () -> Unit) {
    val list = remember(state.endpoint) { LoadState<Record>() }
    val selection = remember { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    var catalogJob by remember { mutableStateOf<Job?>(null) }
    var query by remember { mutableStateOf("") }
    var model by remember(state.endpoint, state.sessionId, state.sessionReady) { mutableStateOf<Record?>(null) }
    val online = state.connected && !state.historyBusy
    val writable = state.sessionReady && !state.archive
    fun load() { catalogJob = scope.launch { list.run { controller.ask("model.list") } } }
    LaunchedEffect(online) { if (online) load() else catalogJob?.cancel() }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Panel {
            Section("Current selection")
            AgentContext(state.info)
            if (state.busy && state.info.str("execution_model").isNotEmpty()) Muted("In use: ${state.info.str("execution_model")} · ${reasoningLabel(state.info.str("execution_reasoning"))}")
            ReasoningPicker(state, controller, selection)
            FlowActions {
                if (list.busy) TextButton(onClick = {
                    catalogJob?.cancel(); controller.task { controller.ask("model.cancel") }
                }) { Text("Cancel load") }
                else TextButton(onClick = ::load, enabled = online && !selection.busy) { Text("Reload catalogue") }
            }
        }
        Field("Search model or provider", query, { query = it }, search = true)
        if (list.busy) Progress("Loading model catalogue…")
        Failure(list.error)
        Failure(selection.error)
        val models = list.value?.items("models").orEmpty().filter { it.matchesModel(query) }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (error in list.value?.items("errors").orEmpty()) item { Failure("${error.str("provider")}: ${error.str("error")}") }
            if (!list.busy && list.value != null && models.isEmpty()) item { Muted("No matching models. Connect a provider if the catalogue is empty.") }
            items(models, key = { "${it.str("provider")}:${it.str("model")}" }) { row ->
                Panel {
                    Section(row.str("model"), row.str("provider_name").ifBlank { row.str("provider") } + " · " + authenticationLabel(row.str("auth_method")))
                    Muted("Context: ${row.long("max_context")?.toString() ?: "unknown"} · Images: ${row.str("image_input").ifEmpty { "unknown" }}")
                    TextButton(onClick = { model = row }, enabled = writable && !selection.busy && !list.busy) { Text("Select model") }
                }
            }
        }
    }
    model?.let { picked ->
        ContextBudgetDialog(state, controller, picked, close = { model = null }, saved = done)
    }
}

@Composable
internal fun ModelSettingsSheet(state: MobileState, controller: MobileController, close: () -> Unit) {
    val saving = remember { LoadState<Record>() }
    var choosing by remember { mutableStateOf(false) }
    if (choosing) {
        ModelPicker(controller, state.info.sessionSelection(), state.sessionReady && !state.archive,
            back = { choosing = false }, close = close) { model, tokens ->
            controller.selectModel(state, model, tokens)
        }
        return
    }
    SettingsPanel("Model & reasoning", close, canClose = { !saving.busy }) {
        val provider = state.info.str("provider")
        SettingsGroup {
            SettingsRow(state.info.str("model").ifBlank { "Choose a model" },
                providerNames[provider] ?: provider.ifBlank { "No provider" },
                Modifier.fillMaxWidth().clickable(enabled = !saving.busy, role = Role.Button, onClickLabel = "Change model") { choosing = true })
        }
        if (state.busy && state.info.str("execution_model").isNotEmpty()) Muted("In use: ${state.info.str("execution_model")} · ${reasoningLabel(state.info.str("execution_reasoning"))}")
        ReasoningPicker(state, controller, saving)
        Failure(saving.error)
    }
}

@Composable
internal fun FlowModelSettings(controller: MobileController, selection: ModelSelection?, canInherit: Boolean,
                               enabled: Boolean, modelOnly: Boolean = false, change: (ModelSelection?) -> Unit) {
    val inheritLabel = "Same as input node"
    var choosing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Muted(if (modelOnly) "Model" else "Model & reasoning", Modifier.weight(1f))
        if (!canInherit) Muted("Model required")
        else if (selection != null) TextButton(onClick = { change(null) }, enabled = enabled) { Text(inheritLabel) }
    }
    SettingsGroup {
        val detail = if (selection == null) {
            if (canInherit) "Choose a model" else "Choose a provider and model"
        } else {
            val provider = providerNames[selection.provider] ?: selection.provider
            if (modelOnly) provider else provider + selection.contextLimit?.let { " · $it tokens" }.orEmpty()
        }
        SettingsRow(selection?.model ?: if (canInherit) inheritLabel else "Select model", detail,
            Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClickLabel = "Change model") { choosing = true })
    }
    if (!modelOnly && selection != null) ReasoningPicker(controller, selection, online = true, editable = enabled, forFlow = true) {
        change(selection.copy(reasoning = it.ifBlank { null }))
    }
    if (choosing) ModelPicker(controller, selection, enabled, back = { choosing = false }, close = { choosing = false }, modelOnly = modelOnly) { model, tokens ->
        val reasoning = selection?.takeIf { it.matches(model) }?.reasoning
        change(ModelSelection(model.str("provider"), model.str("model"), tokens, reasoning))
    }
}

@Composable
private fun rememberModelCatalogue(controller: MobileController, reload: Int): LoadState<Record> {
    val list = remember(reload) { LoadState<Record>() }
    LaunchedEffect(list) {
        try {
            list.run {
                controller.ask("model.list").also { check(it.kind == "model.listed") { "Could not load the model catalogue." } }
            }
        } catch (e: CancellationException) {
            if (controller.state.value.connected) controller.task { controller.ask("model.cancel") }
            throw e
        }
    }
    return list
}

@Composable
internal fun ContextBudgetDialog(state: MobileState, controller: MobileController, picked: Record? = null,
                                 close: () -> Unit, saved: () -> Unit = close) {
    ContextBudgetDialog(controller, state.info.sessionSelection(), picked, state.sessionReady && !state.archive, close) { model, tokens ->
        controller.selectModel(state, model, tokens)
        saved()
    }
}

@Composable
private fun ContextBudgetDialog(controller: MobileController, current: ModelSelection?, picked: Record?, enabled: Boolean,
                                close: () -> Unit, save: suspend (Record, Long?) -> Unit) {
    val saving = remember { LoadState<Unit>() }
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    // The daemon validates overrides against a catalogue listed on this connection.
    val list = if (picked == null) rememberModelCatalogue(controller, reload) else null
    val model = picked ?: list?.value?.items("models")?.firstOrNull { current?.matches(it) == true }
    val maximum = model?.long("max_context")
    var limit by remember(model) {
        val previous = current?.takeIf { model != null && it.matches(model) }?.contextLimit
        mutableStateOf((previous ?: maximum?.takeIf { it >= MinimumContextTokens })?.toString().orEmpty())
    }
    val tokens = limit.toLongOrNull()
    val valid = limit.isEmpty() || (tokens != null && tokens >= MinimumContextTokens && (maximum == null || tokens <= maximum))
    val editable = enabled && !saving.busy
    SettingsDialog("Context budget", onDismissRequest = { if (!saving.busy) close() }, text = {
        when {
            model != null -> {
                Text(model.str("model"), style = MaterialTheme.typography.titleMedium)
                if (maximum != null && maximum > MinimumContextTokens) {
                    Slider(value = (tokens ?: maximum).coerceIn(MinimumContextTokens, maximum).toFloat(),
                        colors = SliderDefaults.colors(inactiveTrackColor = SelectedSurface),
                        onValueChange = { limit = it.roundToLong().coerceIn(MinimumContextTokens, maximum).toString() },
                        valueRange = MinimumContextTokens.toFloat()..maximum.toFloat(), enabled = editable,
                        modifier = Modifier.semantics { contentDescription = "Context budget" })
                }
                if (maximum == null || maximum >= MinimumContextTokens || limit.isNotEmpty()) {
                    Field("Maximum tokens", limit, { limit = it.filter { char -> char in '0'..'9' } }, enabled = editable, isError = !valid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                Muted(when {
                    maximum == null -> "Minimum $MinimumContextTokens tokens. No maximum advertised. Leave blank for the model default."
                    maximum < MinimumContextTokens -> "This model's maximum is $maximum tokens, below the minimum custom budget."
                    else -> "$MinimumContextTokens to $maximum tokens. Leave blank for the model default."
                })
            }
            list?.busy == true || (list?.value == null && list?.error.isNullOrEmpty()) -> Progress("Loading model catalogue…")
            else -> {
                val failure = list?.value?.items("errors")?.firstOrNull { it.str("provider") == current?.provider }
                Failure(list?.error?.takeIf { it.isNotBlank() } ?: failure?.str("error") ?: "The current model is not in the catalogue.")
                TextButton(onClick = { reload++ }) { Text("Reload catalogue") }
            }
        }
        if (saving.busy) Progress("Saving…")
        Failure(saving.error)
    }, confirmButton = {
        if (model != null) Button(onClick = { scope.launch { saving.run { save(model, tokens) } } },
            enabled = editable && valid) { Text("Save") }
    }, dismissButton = { TextButton(onClick = close, enabled = !saving.busy) { Text("Cancel") } })
}

@Composable
private fun ModelPicker(controller: MobileController, current: ModelSelection?, enabled: Boolean, back: () -> Unit,
                        close: () -> Unit, modelOnly: Boolean = false, select: suspend (Record, Long?) -> Unit) {
    var reload by remember { mutableIntStateOf(0) }
    val list = rememberModelCatalogue(controller, reload)
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<Record?>(null) }
    val matches = list.value?.items("models").orEmpty().filter { it.matchesModel(query) }
    val errors = list.value?.items("errors").orEmpty()
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background, sheetMaxWidth = 540.dp) {
        val focus = LocalFocusManager.current
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Choose a model", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = back) { Text("Back") }
            }
            Field("Search model or provider", query, { query = it }, search = true)
            if (list.busy) Progress("Loading model catalogue…")
            Failure(list.error)
            if (list.error.isNotEmpty() || errors.isNotEmpty()) TextButton(onClick = { reload++ }) { Text("Reload catalogue") }
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().selectableGroup(),
                contentPadding = PaddingValues(bottom = 16.dp)) {
                for (error in errors) item { Failure("${error.str("provider")}: ${error.str("error")}") }
                if (list.value != null && matches.isEmpty()) item { Muted("No matching models. Connect a provider if the catalogue is empty.") }
                items(matches, key = { "${it.str("provider")}:${it.str("model")}" }) { row ->
                    val selected = current?.matches(row) == true
                    ListItem(
                        headlineContent = { Text(row.str("model")) },
                        supportingContent = { Muted(row.str("provider_name").ifBlank { row.str("provider") } + " · " + authenticationLabel(row.str("auth_method"))) },
                        trailingContent = { RadioButton(selected = selected, onClick = null) },
                        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = { focus.clearFocus(); picked = row }),
                    )
                }
            }
        }
    }
    picked?.let { model ->
        if (modelOnly) LaunchedEffect(model) {
            if (enabled) select(model, current?.takeIf { it.matches(model) }?.contextLimit)
            close()
        } else ContextBudgetDialog(controller, current, model, enabled, close = { picked = null }) { row, tokens ->
            select(row, tokens)
            close()
        }
    }
}

private const val MinimumContextTokens = 32_768L

private fun Record.matchesModel(query: String) =
    listOf(str("provider"), str("provider_name"), str("model"), authenticationLabel(str("auth_method")))
        .any { it.contains(query.trim(), ignoreCase = true) }

private fun authenticationLabel(method: String) = when (method) {
    "api" -> "API key"
    "browser", "device" -> "Codex"
    else -> "Unknown authorization"
}
