package org.limpidd.sos.mobile

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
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
            MobileApp(controller)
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

@Composable
internal actual fun rememberAttachments(result: (Result<ImageAsset>) -> Unit): AttachmentActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = rememberUpdatedState(result)
    fun capture(uri: Uri) {
        scope.launch {
            val image = withContext(Dispatchers.IO) { runCatching { captureImage(context, uri) } }
            current.value(image)
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::capture) }
    return AttachmentActions(
        pick = { picker.launch(arrayOf("image/png", "image/jpeg", "image/webp")) },
        paste = {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri?.let(::capture)
                ?: current.value(Result.failure(IllegalArgumentException("No image is available on the clipboard.")))
        },
    )
}

private fun captureImage(context: Context, uri: Uri): ImageAsset {
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }.orEmpty().ifBlank { "Image" }
    val bytes = requireNotNull(resolver.openInputStream(uri)) { "Could not open the image." }.use { input ->
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(16_384)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            require(result.size() + read <= ImageLimit) { "Images must be at most 5 MiB each." }
            result.write(buffer, 0, read)
        }
        result.toByteArray()
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    return imageAsset(name, bytes, bounds.outWidth, bounds.outHeight)
}

@Composable
internal actual fun attachmentPreview(asset: ImageAsset): ImageBitmap? = produceState<ImageBitmap?>(null, asset) {
    value = withContext(Dispatchers.IO) {
        runCatching {
            val data = Base64.decode(asset.base64, Base64.NO_WRAP)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth < 1 || bounds.outHeight < 1) return@runCatching null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > PreviewPixels) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)?.asImageBitmap()
        }.getOrNull()
    }
}.value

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
