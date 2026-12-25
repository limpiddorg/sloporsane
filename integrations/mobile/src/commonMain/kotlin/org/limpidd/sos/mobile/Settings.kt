@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

@Composable
internal fun SettingsSheet(state: MobileState, close: () -> Unit, open: (Screen) -> Unit,
                           manageMemory: () -> Unit, configureSubsessions: suspend (String, Any) -> Record) {
    val voice = LocalMicrophone.current?.voice
    var showVoice by remember { mutableStateOf(false) }
    if (showVoice && voice != null) {
        VoiceSettings(voice) { showVoice = false }
        return
    }
    val available = state.sessionReady
    val threshold = state.info.int("permission_confidence").takeIf { state.info.int("permission_check_version") == 1 }
    val policy = when (state.info.str("permission_mode")) {
        "ask" -> "Ask before"
        "auto" -> when (threshold) {
            null -> "AI Check"
            0 -> "AI Check · No checks (0%)"
            else -> "AI Check · $threshold%"
        }
        "danger" -> "Danger"
        else -> "Action approvals"
    }
    val workspace = state.info.str("configuration_workspace").ifBlank { state.info.str("workspace") }.trimEnd('/').substringAfterLast('/')
    val provider = listOfNotNull(providerNames[state.info.str("provider")], state.info.str("model").takeIf { it.isNotBlank() }).joinToString(" · ")
    SettingsPanel("Settings", close) {
        SettingsGroup {
            fun link(page: Screen) = Modifier.fillMaxWidth().clickable(enabled = available, role = Role.Button) {
                close(); open(page)
            }.alpha(if (available) 1f else .55f)
            SettingsRow(Screen.MCPS.title, if (workspace.isBlank()) "Connections and tools" else "Tools for $workspace", link(Screen.MCPS))
            SettingsDivider()
            SettingsRow(Screen.PERMISSIONS.title, policy, link(Screen.PERMISSIONS))
            SettingsDivider()
            SettingsRow("Memory", "Global and repository memories", Modifier.fillMaxWidth()
                .clickable(enabled = available, role = Role.Button, onClick = manageMemory).alpha(if (available) 1f else .55f),
                leading = { MemoryIcon() })
            SettingsDivider()
            SettingsRow(Screen.PROVIDERS.title, provider.ifBlank { "API keys and sign-in" }, link(Screen.PROVIDERS))
        }
        if (!available) when {
            !state.connected -> Muted("Connect a daemon to access these settings.")
            state.historyBusy -> Progress("Loading conversation…")
            else -> Muted("Open a conversation or start a new chat to access these settings.")
        }
        if ("subsessions_enabled" in state.info) SubsessionSettings(state, configureSubsessions)
        if (voice != null) SettingsGroup {
            val detail = when {
                !voice.enabled -> "Dictation off"
                voice.installed -> voice.name
                else -> "Set up local dictation"
            }
            SettingsRow("Voice", detail,
                Modifier.fillMaxWidth().clickable(role = Role.Button) { showVoice = true })
        }
    }
}

@Composable
private fun SubsessionSettings(state: MobileState, configure: suspend (String, Any) -> Record) {
    val enabled = state.info.flag("subsessions_enabled")
    val saved = state.info.str("max_subsession_depth")
    var depth by remember(state.endpoint, saved) { mutableStateOf(saved) }
    val action = remember(state.endpoint) { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    val available = state.sessionReady && !action.busy
    fun save(field: String, value: Any) {
        scope.launch { action.run { configure(field, value) } }
    }
    SettingsGroup {
        SettingsRow("Subsessions", "Allow up to eight parallel tasks per agent from the next turn.",
            Modifier.fillMaxWidth().toggleable(enabled, enabled = available, role = Role.Switch) { save("enabled", it) }) {
            SettingsSwitch(enabled, available)
        }
        if (enabled) {
            SettingsDivider()
            val number = depth.toLongOrNull()?.takeIf { it > 0 }
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                OutlinedTextField(depth, { depth = it }, singleLine = true, enabled = available, isError = number == null,
                    label = { Text("Maximum subsessions depth") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supportingText = { Text(if (number == null) "Enter a positive integer." else "At 1, only the main agent can delegate.") })
                if (depth != saved) TextButton(onClick = { number?.let { save("max_depth", it) } }, enabled = available && number != null) { Text("Save") }
            }
        }
        Failure(action.error)
    }
}

@Composable
internal fun SettingsPanel(title: String, close: () -> Unit, canClose: () -> Boolean = { true },
                          leading: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || canClose() })
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet, containerColor = MaterialTheme.colorScheme.background, sheetMaxWidth = 540.dp) {
        Column(Modifier.fillMaxWidth().verticalScrollCompat().padding(start = 18.dp, end = 18.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (leading != null) { leading(); Spacer(Modifier.width(10.dp)) }
                Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = close, enabled = canClose(), modifier = Modifier.semantics { contentDescription = "Close $title" }) {
                    ChatIcon.Close.Draw(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(20.dp))
                }
            }
            content()
        }
    }
}

@Composable
internal fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = CompactShape, color = Slate,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = .06f))) {
        Column(content = content)
    }
}

@Composable
internal fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .09f))
}

@Composable
internal fun SettingsRow(title: String, detail: String, modifier: Modifier,
                         leading: (@Composable () -> Unit)? = null,
                         trailing: @Composable () -> Unit = { Chevron(MaterialTheme.colorScheme.onSurfaceVariant, -90f) }) {
    Row(modifier.heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Muted(detail)
        }
        trailing()
    }
}

@Composable
internal fun SettingsSwitch(checked: Boolean, enabled: Boolean = true) {
    Switch(checked = checked, enabled = enabled, onCheckedChange = null, colors = SwitchDefaults.colors(
        checkedTrackColor = MaterialTheme.colorScheme.primary, checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
        uncheckedTrackColor = WorkspaceBottom, uncheckedBorderColor = MaterialTheme.colorScheme.outline,
        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant))
}

@Composable
internal fun SettingsLabel(text: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        trailing()
    }
}

@Composable
internal fun ConnectionItem(name: String, status: String, tint: Color, detail: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            val background = if (tint == SlopModeColor) Ink else tint.copy(alpha = .10f)
            Text(status, Modifier.background(background, CircleShape).padding(horizontal = 9.dp, vertical = 4.dp),
                color = tint, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
        }
        if (detail.isNotBlank()) Muted(detail)
        content()
    }
}

@Composable
internal fun ConnectionAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurface
    Button(onClick = onClick, enabled = enabled, shape = CompactShape,
        colors = ButtonDefaults.buttonColors(containerColor = color.copy(alpha = .09f), contentColor = color),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) { Text(label) }
}

@Composable
internal fun SettingsDialog(title: String, onDismissRequest: () -> Unit, text: @Composable ColumnScope.() -> Unit,
                           confirmButton: @Composable () -> Unit, dismissButton: @Composable () -> Unit = {}) {
    AlertDialog(onDismissRequest = onDismissRequest, containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.widthIn(max = 540.dp).fillMaxWidth(.92f), properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(12.dp), content = text) },
        confirmButton = confirmButton, dismissButton = dismissButton)
}
