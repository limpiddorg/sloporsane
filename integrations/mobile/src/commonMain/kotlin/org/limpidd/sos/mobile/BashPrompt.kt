package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun BashPrompt(prompt: Record, enabled: Boolean, respond: (Record?) -> Unit) {
    val fields = prompt.obj("fields")
    // Never put prompt values in saved UI state or in the conversation draft.
    val values = remember { mutableMapOf<String, JsonPrimitive>() }
    var index by remember { mutableIntStateOf(0) }
    var value by remember { mutableStateOf("") }
    val name = fields.keys.elementAt(index)
    val hidden = fields.flag(name)
    val last = index == fields.size - 1
    val valid = '\u0000' !in value && value.encodeToByteArray().size <= 4096
    val focus = remember { FocusRequester() }

    fun answer(accept: Boolean) {
        if (!enabled || (accept && !valid)) return
        if (accept) values[name] = JsonPrimitive(value)
        value = ""
        if (accept && !last) {
            index++
            return
        }
        val reply = if (accept) JsonObject(values.toMap()) else null
        values.clear()
        index = 0
        respond(reply)
    }

    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Panel(Modifier.padding(horizontal = 12.dp, vertical = 7.dp).heightIn(max = 360.dp)
        .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f), CompactShape)
        .clip(CompactShape).verticalScrollCompat()
        .onPreviewKeyEvent {
            if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) false
            else { answer(false); true }
        }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChatIcon.Terminal.Draw(Coral, Modifier.size(16.dp))
            Text("Bash prompt", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (fields.size > 1) Muted("Input ${index + 1} of ${fields.size}")
        }
        val code = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        val height = with(LocalDensity.current) { code.lineHeight.toDp() * 5 }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(visibleControls(prompt.str("command")), style = code, modifier = Modifier.fillMaxWidth()
                .background(Ink, CompactShape).padding(horizontal = 12.dp, vertical = 8.dp)
                .heightIn(max = height).verticalScrollCompat())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChatIcon.Folder.Draw(muted, Modifier.size(14.dp))
                Text(visibleControls(prompt.str("workdir")), color = muted,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace))
            }
        }
        key(name) {
            TextField(value, { value = it }, Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(buildAnnotatedString {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(name) }
                    if (hidden) withStyle(SpanStyle(color = SlopModeColor)) { append(" (secret)") }
                }) },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                singleLine = true, enabled = enabled, isError = !valid, colors = fieldColors(), shape = CompactShape,
                visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
                    keyboardType = if (hidden) KeyboardType.Password else KeyboardType.Text,
                    imeAction = if (last) ImeAction.Done else ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { answer(true) }, onDone = { answer(true) }))
            LaunchedEffect(enabled) { if (enabled) focus.requestFocus() }
        }
        if (hidden) Muted("The model can see this value if the command prints it.")
        if (!valid) Failure("Each value must be at most 4 KiB and contain no null bytes.")
        Box(Modifier.align(Alignment.End)) {
            FlowActions {
                TextButton(onClick = { answer(false) }, enabled = enabled) { Text("Cancel") }
                Button(onClick = { answer(true) }, enabled = enabled && valid, shape = CompactShape) {
                    Text(if (last) "Run command" else "Continue")
                }
            }
        }
    }
}
