package org.limpidd.sos.mobile

import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import kotlin.math.abs

@Composable
internal actual fun rememberMicrophone(): Microphone? {
    val context = LocalContext.current
    if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)) return null
    var permission by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission?.complete(granted)
        permission = null
    }
    val voice = remember(context) { AndroidVoice(context.applicationContext) }
    return Microphone(voice) { recording ->
        if (context.checkSelfPermission(RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val result = CompletableDeferred<Boolean>()
            permission = result
            launcher.launch(RECORD_AUDIO)
            check(result.await()) { "Allow microphone access in Android settings to dictate." }
        }
        voice.dictate(recording) { pcm, publish ->
            recordPcm(pcm, recording.stop, publish)
        }
    }
}

@android.annotation.SuppressLint("MissingPermission") // Requested by rememberMicrophone before entering the IO dispatcher.
private suspend fun recordPcm(pcm: ShortArray, stop: Deferred<Unit>, progress: (Int, Float) -> Unit): Int {
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(VoiceSampleRate, channel, encoding)
    check(minimum > 0) { "This microphone does not support 16 kHz audio." }
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, VoiceSampleRate, channel, encoding, maxOf(minimum, 8192))
    var size = 0
    try {
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Could not open the microphone." }
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone unavailable." }
        val start = SystemClock.elapsedRealtime()
        progress(0, 0f)
        // Bounded, non-blocking reads let backgrounding or cancellation release even a stalled device.
        while (!stop.isCompleted && size < pcm.size && SystemClock.elapsedRealtime() - start < MaxRecordingMillis) {
            currentCoroutineContext().ensureActive()
            val count = recorder.read(pcm, size, minOf(VoiceSampleRate / 20, pcm.size - size), AudioRecord.READ_NON_BLOCKING)
            check(count >= 0) { "Microphone recording interrupted." }
            if (count == 0) { delay(20); continue }
            var peak = 0
            for (i in size until size + count) peak = maxOf(peak, abs(pcm[i].toInt()))
            size += count
            progress(size, (peak / 10922f).coerceAtMost(1f))
        }
    } finally { recorder.release() }
    currentCoroutineContext().ensureActive()
    check(size > 0) { "No audio recorded." }
    return size
}
