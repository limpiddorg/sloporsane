package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

internal data class RetentionDraft(val amount: String, val unit: String, val automatic: Boolean) {
    constructor(saved: FlowRetention) : this(saved.age.amount.toString(), saved.age.unit, saved.automatic)

    val age get() = JobAge(amount.toIntOrNull() ?: 0, unit).takeIf { it.valid && amount.all { c -> c in '0'..'9' } }
    val policy get() = age?.let { FlowRetention(it, automatic) }
}

internal fun purgeResult(deleted: Int) = when (deleted) {
    0 -> "No conversations to delete."
    1 -> "Deleted 1 job conversation."
    else -> "Deleted $deleted job conversations."
}

@Composable
internal fun FlowRetentionAction(state: MobileState, controller: MobileController) {
    val saved = state.flowState.retention
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = saved != null && !state.flowUnavailable) { Text("Retention") }
    if (open && saved != null) RetentionDialog(saved, state, controller) { open = false }
}

@Composable
private fun RetentionDialog(saved: FlowRetention, state: MobileState, controller: MobileController, close: () -> Unit) {
    // Refresh the saved label without overwriting either an explicit edit or the one-time threshold.
    var manual by remember { mutableStateOf(RetentionDraft(saved)) }
    var edit by remember { mutableStateOf<RetentionDraft?>(null) }
    val draft = edit ?: RetentionDraft(saved)
    val policy = draft.policy
    val dirty = policy != saved
    var confirming by remember { mutableStateOf<JobAge?>(null) }
    var deleted by remember { mutableStateOf<Int?>(null) }
    var lastAction by remember { mutableStateOf("") }
    val enabled = !state.updatingFlow
    val ready = !state.flowUnavailable
    val target = confirming
    if (target != null) {
        fun cancel() { confirming = null }
        AlertDialog(onDismissRequest = ::cancel, title = { Text("Delete conversations?") }, text = {
            Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Permanently delete job conversations inactive for more than ${target.label} across all persistent flows? This cannot be undone.")
                Muted("Active conversations and those still needed by other jobs are kept.")
            }
        }, dismissButton = { TextButton(onClick = ::cancel) { Text("Cancel") } }, confirmButton = {
            DeleteButton("Confirm deletion of job conversations", ready) {
                confirming = null
                lastAction = "flow.purge"
                deleted = null
                controller.purgeFlowConversations(target) { deleted = it }
            }
        })
        return
    }
    fun dismiss() { if (enabled) close() }
    fun change(next: RetentionDraft) { edit = next.takeUnless { it.policy == saved } }
    AlertDialog(onDismissRequest = ::dismiss, title = { Text("Job conversations") }, text = {
        Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("All persistent flows. Age is based on the last activity in each conversation.")
            Text("Delete older than", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
            AgeFields("Manual", manual, enabled, { manual = it; deleted = null }) {
                DeleteButton("Delete job conversations", ready && manual.age != null) { confirming = manual.age }
            }
            deleted?.let { Text(purgeResult(it)) }
            if (lastAction == "flow.purge") state.flowError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            HorizontalDivider(Modifier.padding(top = 8.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(draft.automatic, enabled, Role.Switch) {
                change(draft.copy(automatic = it))
            }, verticalAlignment = Alignment.CenterVertically) {
                Text("Delete automatically older than", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium)
                SettingsSwitch(draft.automatic, enabled)
            }
            AgeFields("Automatic", draft, enabled, ::change) {
                TextButton(onClick = {
                    lastAction = "flow.retention"
                    if (policy != null) controller.saveFlowRetention(policy) { edit = null }
                }, modifier = Modifier.width(48.dp), contentPadding = PaddingValues(0.dp), enabled = ready && dirty && policy != null) {
                    Text("Save")
                }
            }
            Column {
                Text("Saved: ${saved.label}")
                Text("Automatic deletion runs at the start of each job.")
            }
            if (lastAction == "flow.retention") state.flowError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val error = state.flowState.retentionError
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(onClick = ::dismiss, enabled = enabled) { Text(if (dirty) "Cancel" else "Close") }
    })
}

@Composable
private fun AgeFields(label: String, value: RetentionDraft, enabled: Boolean, change: (RetentionDraft) -> Unit, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(value.amount, { change(value.copy(amount = it)) },
            Modifier.weight(2f).semantics { contentDescription = "$label amount" },
            singleLine = true, enabled = enabled, shape = CompactShape, isError = value.age == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        BoxWithConstraints(Modifier.weight(3f)) {
            val width = maxWidth
            var expanded by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { expanded = true }, enabled = enabled, shape = CompactShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics { contentDescription = "$label unit" },
                contentPadding = PaddingValues(horizontal = 10.dp)) {
                Text(value.unit.replaceFirstChar { it.uppercase() }, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Chevron(MaterialTheme.colorScheme.onSurfaceVariant, if (expanded) 180f else 0f)
            }
            DropdownMenu(expanded, { expanded = false }, Modifier.width(width), shape = CompactShape, containerColor = WorkspaceBottom) {
                for (unit in listOf("days", "months")) {
                    DropdownMenuItem({ Text(unit.replaceFirstChar { it.uppercase() }) }, {
                        expanded = false
                        change(value.copy(unit = unit))
                    }, Modifier.choiceBackground(unit == value.unit))
                }
            }
        }
        action()
    }
    if (value.age == null) Text("Enter a whole number from 1 to 9999.", color = MaterialTheme.colorScheme.error)
}
