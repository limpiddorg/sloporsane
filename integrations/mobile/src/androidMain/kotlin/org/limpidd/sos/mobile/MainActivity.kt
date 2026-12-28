package org.limpidd.sos.mobile

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLException

class MainActivity : ComponentActivity() {
    private lateinit var controller: MobileController
    private lateinit var push: AndroidPush

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = ViewModelProvider(this)[MobileViewModel::class.java]
        controller = model.controller
        push = model.push
        if (savedInstanceState == null) openNotification(intent)
        setContent {
            CompositionLocalProvider(LocalAndroidRelease provides model.release) { MobileApp(controller) }
            push.FirstLaunch()
        }
    }

    private fun openNotification(intent: Intent) {
        val reference = intent.getStringExtra("replyReference") ?: return
        push.target(reference)?.let { controller.notificationTap.value = it }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); openNotification(intent) }
    override fun onStart() { super.onStart(); controller.foreground(true) }
    override fun onStop() { controller.foreground(false); super.onStop() }
    override fun onResume() {
        super.onResume()
        ReplyMessagingService.active = controller
        push.refresh()
    }
    override fun onPause() { ReplyMessagingService.active = null; super.onPause() }
}

internal class MobileViewModel(application: Application) : AndroidViewModel(application) {
    private val storage = AndroidStorage(application)
    val push = storage.push
    val controller = MobileController(storage).also { controller ->
        push.onFlowRegistration = { controller.flowPushRegistered(it) }
        controller.start()
    }
    var release by mutableStateOf(AndroidRelease(BuildConfig.VERSION_NAME))
        private set

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val available = latestAndroidUpdate(release.installed) ?: return@launch
            release = release.copy(available = available)
        }
    }

    override fun onCleared() = controller.close()
}

internal actual fun daemonHttpClient(): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    expectSuccess = false
    engine { config { followRedirects(false); followSslRedirects(false) } }
    // OkHttp rejects Ktor's frame-size override. Wire checks the limit before decoding.
    install(WebSockets)
}

internal actual fun decomposeForSearch(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)

// Hardware-accelerated Canvas.drawVertices is available from Android 10.
internal actual val supportsWaveMesh = android.os.Build.VERSION.SDK_INT >= 29
internal actual val mobileDeviceName: String get() = android.os.Build.MODEL ?: "Android"

internal actual fun transportFailure(error: Exception): ConnectionFailure {
    val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
    if (causes.any { it is SSLException }) return ConnectionFailure("Could not verify the daemon’s TLS connection. Check its certificate and hostname.", false)
    return upgradeFailure(causes.mapNotNull { it.message })
}

@Composable internal actual fun PlatformBack(enabled: Boolean, action: () -> Unit) = BackHandler(enabled, action)

// AndroidX normally falls back to the document browser on devices without Photo Picker.
private object GalleryPicker : PickVisualMedia() {
    override fun createIntent(context: Context, input: PickVisualMediaRequest): Intent =
        if (PickVisualMedia.isPhotoPickerAvailable(context)) super.createIntent(context, input)
        else Intent(Intent.ACTION_PICK).setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
}

@Composable
internal actual fun rememberAttachments(result: (Result<DraftAttachment>) -> Unit): AttachmentActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = rememberUpdatedState(result)
    fun capture(uri: Uri, imageOnly: Boolean) {
        scope.launch {
            val attachment = withContext(Dispatchers.IO) {
                runCatching { captureAttachment(context, uri, imageOnly) }.recoverCatching { error ->
                    if (error is IllegalArgumentException) throw error
                    throw IllegalStateException("Could not read the selected ${if (imageOnly) "image" else "file"}.", error)
                }
            }
            current.value(attachment)
        }
    }
    val gallery = rememberLauncherForActivityResult(GalleryPicker) { if (it != null) capture(it, imageOnly = true) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) capture(it, imageOnly = false) }
    fun open(label: String, launch: () -> Unit) {
        try { launch() } catch (_: Exception) {
            current.value(Result.failure(IllegalStateException("Could not open the $label.")))
        }
    }
    return AttachmentActions(
        pickImage = { open("photo gallery") { gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) } },
        pickFile = { open("file picker") { files.launch(arrayOf("*/*")) } },
    )
}

private fun captureAttachment(context: Context, uri: Uri, imageOnly: Boolean): DraftAttachment {
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }.orEmpty().ifBlank { uri.lastPathSegment?.substringAfterLast('/').orEmpty() }
        .ifBlank { if (imageOnly) "Image" else "File" }
    val mime = if (imageOnly) "" else resolver.getType(uri)
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase()).orEmpty()
    val image = imageOnly || mime in setOf("image/png", "image/jpeg", "image/webp")
    // Read one byte past the budget so shared validation rejects rather than truncates.
    val limit = (if (image) ImageLimit else DocumentLimit) + 1
    val bytes = requireNotNull(resolver.openInputStream(uri)) { "Could not open $name." }.use { input ->
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(16_384)
        while (result.size() < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - result.size()))
            if (read < 0) break
            result.write(buffer, 0, read)
        }
        result.toByteArray()
    }
    if (!image) return documentAsset(name, mime, bytes)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    return imageAsset(name, bytes, bounds.outWidth, bounds.outHeight)
}

@Composable
internal actual fun thumbnailDecoder(): (ByteArray, Int) -> ImageBitmap? = { data, limit ->
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    if (bounds.outWidth !in 1..16_384 || bounds.outHeight !in 1..16_384 ||
        bounds.outWidth.toLong() * bounds.outHeight > 40_000_000L) null
    else {
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) > limit * sample) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)?.asImageBitmap()
    }
}

internal class AndroidStorage(context: Context) : MobileStorage {
    override val push by lazy { AndroidPush(context.applicationContext, this) }
    private val prefs = context.getSharedPreferences("daemon-connections", Context.MODE_PRIVATE)
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private val alias = "SOSDaemonCredentials"

    private fun key(): SecretKey = (keys.getKey(alias, null) as? SecretKey)
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }

    override fun preferences(): String? = prefs.getString("connections", null)
    override fun savePreferences(value: String) { check(prefs.edit().putString("connections", value).commit()) { "Could not save daemon connections." } }
    override fun token(endpoint: String): String? = runCatching {
        val encrypted = prefs.getString("token:$endpoint", null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
        cipher.updateAAD(endpoint.encodeToByteArray())
        cipher.doFinal(encrypted.copyOfRange(12, encrypted.size)).decodeToString()
    }.getOrNull()

    override fun saveToken(endpoint: String, token: String?) {
        val editor = prefs.edit()
        if (token == null) editor.remove("token:$endpoint") else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(endpoint.encodeToByteArray())
            check(cipher.iv.size == 12) { "Unexpected encryption parameters." }
            editor.putString("token:$endpoint", Base64.encodeToString(cipher.iv + cipher.doFinal(token.encodeToByteArray()), Base64.NO_WRAP))
        }
        check(editor.commit()) { "Could not save daemon credentials." }
    }
}
