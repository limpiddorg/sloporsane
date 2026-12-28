package org.limpidd.sos.mobile

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlin.math.sin

internal interface VoiceModel {
    val name: String
    val sizeMB: Int
    var enabled: Boolean
    val installed: Boolean
    suspend fun remove()
    suspend fun download(progress: (Int) -> Unit)
}

internal class Microphone(val voice: VoiceModel, val dictate: suspend (Recording) -> String)

internal class Recording {
    enum class Phase(val label: String) {
        Opening("Opening microphone…"), Listening("Listening…"), Finishing("Finishing…")
    }

    val stop = CompletableDeferred<Unit>()
    var phase by mutableStateOf(Phase.Opening)
    var level by mutableFloatStateOf(0f)
    var transcript by mutableStateOf(Transcript())
}

@Composable internal expect fun rememberMicrophone(): Microphone?

internal val LocalMicrophone = staticCompositionLocalOf<Microphone?> { null }

internal fun TextFieldValue.insertDictation(text: String): TextFieldValue {
    // Insert after a selection without overwriting any of the user's draft.
    val cursor = selection.max
    val before = this.text.take(cursor)
    val after = this.text.drop(cursor)
    val insert = (if (before.lastOrNull()?.isWhitespace() == false) " " else "") + text +
        (if (after.firstOrNull()?.isWhitespace() == false) " " else "")
    return TextFieldValue(before + insert + after, TextRange(cursor + insert.length))
}

internal class Dictation(val recording: Recording?, val configured: Boolean, val start: () -> Unit, val cancel: () -> Unit)

@Composable
internal fun rememberDictation(state: MobileState, controller: MobileController, draft: Draft, input: TextFieldValue,
                               review: ReviewDraftTarget? = null, insert: (TextFieldValue, Boolean) -> Unit): Dictation? {
    if (!state.sessionReady || state.archive) return null
    val microphone = LocalMicrophone.current ?: return null
    val voice = microphone.voice
    // Keep a sheet opened from the microphone accessible when switching it off.
    var setup by remember(state.endpoint, state.sessionId, state.info["workspace"], review, draft) { mutableStateOf(false) }
    if (setup) VoiceSettings(voice) { setup = false }
    if (!voice.enabled) return null
    val focus = LocalFocusManager.current
    return key(state.endpoint, state.sessionId, state.info["workspace"], review, draft) {
        val scope = rememberCoroutineScope()
        var job by remember { mutableStateOf<Job?>(null) }
        var recording by remember { mutableStateOf<Recording?>(null) }
        var failure by remember { mutableStateOf("") }
        fun start() {
            focus.clearFocus()
            if (!voice.installed) { setup = true; return }
            if (job != null || input.text != draft.text) return
            val live = Recording()
            recording = live
            job = scope.launch {
                try {
                    val text = controller.dictate(state, draft, review) { microphone.dictate(live) }
                    val updated = input.insertDictation(text)
                    insert(updated, draft.commands && !updated.text.trimStart().startsWith('/'))
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failure = e.message ?: "Dictation failed." }
                finally { recording = null; job = null }
            }
        }
        PlatformBack(recording != null) { job?.cancel() }
        if (failure.isNotEmpty()) AlertDialog(onDismissRequest = { failure = "" }, title = { Text("Dictation") },
            text = { Text(failure) }, confirmButton = { TextButton(onClick = { failure = "" }) { Text("Close") } },
            dismissButton = { TextButton(onClick = { failure = ""; setup = true }) { Text("Voice settings") } })
        Dictation(recording, voice.installed, ::start) { job?.cancel() }
    }
}

@Composable
internal fun Dictation.Button() {
    IconButton(onClick = start, modifier = Modifier.semantics {
        contentDescription = if (configured) "Start dictation" else "Set up dictation"
    }) { ChatIcon.Mic.Draw(LocalContentColor.current, Modifier.size(24.dp)) }
}

@Composable
internal fun Dictation.LiveDraft(input: TextFieldValue) {
    val live = recording ?: return
    val transcript = live.transcript
    val value = if (transcript.text.isBlank()) input else input.insertDictation(transcript.text)
    val scroll = rememberScrollState()
    LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (value.text.isNotEmpty()) Text(buildAnnotatedString {
            append(value.text)
            if (transcript.tentative.isNotEmpty()) {
                val end = value.selection.end - if (value.text.getOrNull(value.selection.end - 1) == ' ') 1 else 0
                addStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant), end - transcript.tentative.length, end)
            }
        }, Modifier.heightIn(max = 132.dp).verticalScroll(scroll), style = MaterialTheme.typography.bodyLarge)
        val phase = live.phase
        if (phase == Recording.Phase.Finishing) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (phase == Recording.Phase.Listening) MicrophoneWaveform(live, Modifier.weight(1f, fill = false))
                Text(phase.label, style = MaterialTheme.typography.labelLarge)
            }
            TextButton(onClick = cancel) { Text("Cancel") }
            if (phase == Recording.Phase.Listening) Button(onClick = { live.stop.complete(Unit) },
                shape = CompactShape, modifier = Modifier.semantics { contentDescription = "Stop and transcribe" }) { Text("Stop") }
        }
    }
}

@Composable
private fun MicrophoneWaveform(live: Recording, modifier: Modifier) {
    val phase = if (LocalReducedMotion.current) null else rememberInfiniteTransition().animateFloat(
        0f, 6.283f, infiniteRepeatable(tween(850, easing = LinearEasing)))
    Canvas(modifier.size(64.dp, 24.dp).semantics { contentDescription = "Microphone level" }) {
        val amplitude = 2.dp.toPx() + 8.5.dp.toPx() * live.level
        val step = size.width / 13
        repeat(13) { i ->
            val x = step * (i + .5f)
            val half = amplitude * (.65f + .35f * sin(i * 1.5f - (phase?.value ?: 0f)))
            drawLine(Mint, Offset(x, center.y - half), Offset(x, center.y + half), step * .6f, StrokeCap.Round)
        }
    }
}

@Composable
internal fun VoiceSettings(voice: VoiceModel, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var percent by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    fun updateModel(action: suspend () -> Unit) {
        if (job != null) return
        failure = ""
        percent = 0
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e.message ?: "Could not update the voice model." }
            finally { job = null }
        }
    }
    SettingsPanel("Voice", close, canClose = { job == null }) {
        SettingsGroup {
            SettingsRow("Voice dictation", "Show the microphone in the composer",
                Modifier.fillMaxWidth().toggleable(voice.enabled, role = Role.Switch) { voice.enabled = it }) {
                SettingsSwitch(voice.enabled)
            }
            SettingsDivider()
            Row(Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Language", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text("Automatic", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsLabel("On-device model")
            SettingsGroup {
                SettingsRow(voice.name,
                    "${voice.sizeMB} MB · " + if (voice.installed) "Downloaded" else "Live transcription", Modifier.fillMaxWidth()) {
                    if (voice.installed) IconButton(enabled = job == null, onClick = { confirmDelete = true },
                        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                        modifier = Modifier.semantics { contentDescription = "Delete voice model" }) { TrashIcon() }
                }
                if (!voice.installed) {
                    val inset = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                    if (job == null) Button(onClick = { updateModel { voice.download { percent = it } } },
                        modifier = inset, shape = CompactShape) {
                        Text("Download model")
                    } else Column(inset) {
                        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Muted("Downloading · $percent%", Modifier.weight(1f))
                            TextButton(onClick = { job?.cancel() }) { Text("Cancel") }
                        }
                    }
                }
            }
            Failure(failure)
            Muted("Audio stays on this device.", Modifier.padding(horizontal = 4.dp))
        }
    }
    if (confirmDelete) SettingsDialog("Delete ${voice.name}?", { confirmDelete = false }, text = {
        Text("This frees ${voice.sizeMB} MB. To dictate again, you’ll need to download the model.")
    }, confirmButton = {
        TextButton(onClick = { confirmDelete = false; updateModel { voice.remove() } }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
    }, dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } })
}
