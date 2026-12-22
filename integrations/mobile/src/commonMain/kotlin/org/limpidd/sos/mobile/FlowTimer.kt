package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private val durations = mapOf("60" to "1 min", "300" to "5 min", "900" to "15 min", "3600" to "1 hour")

@Composable
internal fun TimerMenu(timer: TriggerTimer, enabled: Boolean, change: (TriggerTimer) -> Unit) {
    var custom by remember(timer.timerId) { mutableStateOf(false) }
    val key = timer.durationSeconds.toString()
    val options = durations + (key to timer.label) + ("custom" to "Custom…")
    TriggerMenu("Timer duration", key, options, enabled, select = {
        if (it == "custom") custom = true else change(timer.copy(durationSeconds = it.toInt()))
    }, inColumn = true)
    if (custom) {
        var text by remember { mutableStateOf(key) }
        val seconds = text.toIntOrNull()?.takeIf { it > 0 }
        AlertDialog(onDismissRequest = { custom = false }, title = { Text("Custom duration") }, text = {
            Column {
                Field("Duration in seconds", text, { text = it }, isError = seconds == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                if (seconds == null) Failure("Enter a whole number from 1 to 2147483647.")
            }
        }, dismissButton = { TextButton({ custom = false }) { Text("Cancel") } }, confirmButton = {
            Button(onClick = {
                seconds?.let { change(timer.copy(durationSeconds = it)) }
                custom = false
            }, enabled = enabled && seconds != null) { Text("Apply") }
        })
    }
}

@Composable
internal fun TimerProgress(timer: TriggerTimer, modifier: Modifier) {
    var remaining by remember(timer) { mutableLongStateOf(timer.remainingMs()) }
    LaunchedEffect(timer) {
        while (remaining > 0) {
            delay((remaining - 1) % 1000 + 1)
            remaining = timer.remainingMs()
        }
    }
    val color = if (timer.satisfied) Mint else SosColors.onSurfaceVariant
    Row(modifier.semantics { stateDescription = if (timer.satisfied) "Satisfied" else "Waiting" }
        .drawBehind {
            val start = Offset(0f, size.height)
            val progress = 1f - remaining / (timer.durationSeconds * 1000f)
            drawLine(SosColors.outline.copy(alpha = .3f), start, start.copy(x = size.width), 2.dp.toPx(), StrokeCap.Round)
            if (progress > 0) drawLine(color, start, start.copy(x = size.width * progress), 2.dp.toPx(), StrokeCap.Round)
        }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(countdownLabel(remaining), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.weight(1f))
        Text(timer.label, style = MaterialTheme.typography.bodySmall, color = color)
        if (timer.satisfied) ChatIcon.Check.Draw(color)
    }
}
