@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun SettingsSheet(state: MobileState, close: () -> Unit, open: (Screen) -> Unit) {
    val available = state.sessionReady && !state.busy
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
            SettingsRow(ChatIcon.Plug, Lagoon, Screen.MCPS.title, if (workspace.isBlank()) "Connections and tools" else "Tools for $workspace", link(Screen.MCPS))
            SettingsDivider(inset = true)
            SettingsRow(ChatIcon.Shield, Sand, Screen.PERMISSIONS.title, policy, link(Screen.PERMISSIONS))
            SettingsDivider(inset = true)
            SettingsRow(ChatIcon.Layers, Coral, Screen.PROVIDERS.title, provider.ifBlank { "API keys and sign-in" }, link(Screen.PROVIDERS))
        }
        if (!available) Muted(when {
            !state.connected -> "Connect a daemon to access settings."
            state.busy -> "Settings are available when the current turn finishes."
            else -> "Open a conversation or start a new chat to access settings."
        })
    }
}

@Composable
internal fun SettingsPanel(title: String, close: () -> Unit, canClose: () -> Boolean = { true }, content: @Composable ColumnScope.() -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || canClose() })
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet, containerColor = MaterialTheme.colorScheme.background, sheetMaxWidth = 540.dp) {
        Column(Modifier.fillMaxWidth().verticalScrollCompat().padding(start = 18.dp, end = 18.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = close, enabled = canClose(), modifier = Modifier.semantics { contentDescription = "Close $title" }) {
                    Box(Modifier.size(32.dp).background(WorkspaceBottom, CircleShape), contentAlignment = Alignment.Center) {
                        ChatIcon.Close.Draw(MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            content()
        }
    }
}

@Composable
internal fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = WorkspaceBottom,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = .06f))) {
        Column(content = content)
    }
}

@Composable
internal fun SettingsDivider(inset: Boolean = false) {
    HorizontalDivider(Modifier.padding(start = if (inset) 64.dp else 16.dp, end = 16.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .09f))
}

@Composable
internal fun SettingsRow(icon: ChatIcon, tint: Color, title: String, detail: String, modifier: Modifier,
                         trailing: @Composable () -> Unit = { Chevron(MaterialTheme.colorScheme.onSurfaceVariant, -90f) }) {
    Row(modifier.padding(horizontal = 16.dp, vertical = 15.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(tint.copy(alpha = .11f), CompactShape), contentAlignment = Alignment.Center) {
            icon.Draw(tint, Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Muted(detail)
        }
        trailing()
    }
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
            Text(status, Modifier.background(tint.copy(alpha = .10f), CircleShape).padding(horizontal = 9.dp, vertical = 4.dp),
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
