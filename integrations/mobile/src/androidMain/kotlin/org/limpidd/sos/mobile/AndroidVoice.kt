package org.limpidd.sos.mobile

import android.content.Context
import androidx.compose.runtime.*
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

internal class AndroidVoice(context: Context) : VoiceModel {
    private val directory = File(context.noBackupFilesDir, "voice")
    private val preferences = context.getSharedPreferences("voice", Context.MODE_PRIVATE)
    private val model = context.assets.open("nemotron.json").bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
    private val file = File(directory, model.str("file"))
    private val bytes = model.long("bytes")!!
    override val name = model.str("name")
    override val sizeMB = ((bytes + 500_000) / 1_000_000).toInt()
    override var installed by mutableStateOf(file.length() == bytes)
        private set
    private var showMicrophone by mutableStateOf(preferences.getBoolean("enabled", true))
    override var enabled: Boolean
        get() = showMicrophone
        set(value) {
            preferences.edit().putBoolean("enabled", value).apply()
            showMicrophone = value
        }

    override suspend fun remove() = withContext(Dispatchers.IO) {
        inference.withLock {
            check(!file.exists() || file.delete()) { "Could not delete the voice model." }
            installed = false
            if (cached != null) {
                expiry?.cancel()
                release(true)
                cached = null
            }
        }
    }

    override suspend fun download(progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        directory.mkdirs()
        check(directory.usableSpace >= bytes) { "Not enough space for this model." }
        val temporary = File.createTempFile("voice", ".part", directory)
        try {
            val connection = URL(model.str("source") + model.str("file")).openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                check(connection.responseCode == 200) { "Could not download the model. Try again." }
                connection.inputStream.use { input ->
                    temporary.outputStream().use { out -> verify(input, progress) { buffer, n -> out.write(buffer, 0, n) } }
                }
            } finally { connection.disconnect() }
            ensureActive()
            check(temporary.renameTo(file)) { "Could not install this voice model." }
            installed = true
        } finally { temporary.delete() }
    }

    private suspend fun verify(input: InputStream, progress: (Int) -> Unit = {},
                               consume: (ByteArray, Int) -> Unit = { _, _ -> }) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var size = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            size += n
            check(size <= bytes) { "Unexpected model size." }
            digest.update(buffer, 0, n)
            consume(buffer, n)
            progress((size * 100 / bytes).toInt())
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        check(size == bytes && hash == model.str("sha256")) { "Model verification failed. Delete the model and download it again." }
    }

    suspend fun dictate(recording: Recording,
                        capture: suspend (ShortArray, (Int, Float) -> Unit) -> Int): String = withContext(Dispatchers.Default) {
        inference.withLock {
            check(enabled && installed) { "Set up dictation in Voice settings." }
            try { loadEngine() } catch (_: UnsatisfiedLinkError) { error("Local dictation is unavailable on this device.") }
            expiry?.cancel()
            try {
                coroutineScope {
                    val pcm = ShortArray(MaxRecordingSamples)
                    val updates = Channel<Int>(Channel.CONFLATED)
                    // Capture must never wait for model loading or a previous preview.
                    val input = async(Dispatchers.IO) {
                        val size = capture(pcm) { written, peak ->
                            recording.phase = Recording.Phase.Listening
                            recording.level = peak
                            updates.trySend(written)
                        }
                        recording.phase = Recording.Phase.Finishing
                        updates.close()
                        size
                    }
                    val key = Triple(file, file.lastModified(), file.length())
                    if (cached != key) {
                        release(true)
                        cached = null
                        file.inputStream().use { verify(it) }
                    }
                    ensureActive()
                    begin(file.absolutePath)
                    cached = key
                    val stream = NemotronStream(pcm, ::decode) { recording.transcript = it }
                    for (size in updates) {
                        if (input.isCompleted) break
                        stream.update(size)
                    }
                    stream.update(input.await(), final = true)
                }
            } finally {
                // Discard audio and decoder state immediately; only verified weights stay warm.
                release(false)
                expiry = cacheScope.launch {
                    delay(90_000)
                    inference.withLock {
                        release(true)
                        cached = null
                    }
                }
            }
        }
    }

    private suspend fun decode(audio: ShortArray, finish: Boolean): String = suspendCancellableCoroutine { result ->
        result.invokeOnCancellation { abortRecognition() }
        if (result.isActive) result.resume(recognize(audio, finish).decodeToString())
    }

    private external fun begin(path: String)
    private external fun recognize(audio: ShortArray, finish: Boolean): ByteArray
    private external fun abortRecognition()
    private external fun release(unload: Boolean)

    private companion object {
        val inference = Mutex()
        val cacheScope = CoroutineScope(Dispatchers.Default)
        var cached: Triple<File, Long, Long>? = null
        var expiry: Job? = null
        val engine by lazy {
            val arm = android.os.Process.is64Bit() && android.os.Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a"
            val features = if (!arm) emptyList() else runCatching {
                File("/proc/cpuinfo").useLines { lines -> lines.filter { it.startsWith("Features") }.toList() }
            }.getOrDefault(emptyList())
            if (features.isNotEmpty() && features.all { it.contains("asimddp") && it.contains("asimdhp") && it.contains("fphp") })
                "sos-voice-fast" else "sos-voice"
        }
        fun loadEngine() {
            try { System.loadLibrary(engine) }
            catch (_: UnsatisfiedLinkError) { System.loadLibrary("sos-voice") }
        }
    }
}
