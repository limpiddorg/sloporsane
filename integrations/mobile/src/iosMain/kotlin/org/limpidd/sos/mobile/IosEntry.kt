@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.limpidd.sos.mobile

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.window.ComposeUIViewController
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.impl.use
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.decomposedStringWithCanonicalMapping
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.create
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled
import platform.UIKit.UIAccessibilityReduceMotionStatusDidChangeNotification
import platform.UIKit.UIImage
import platform.UIKit.UIViewController
import platform.posix.memcpy
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Composable internal actual fun rememberMicrophone(): Microphone? = null

internal actual fun daemonHttpClient(): HttpClient = HttpClient(Darwin) {
    followRedirects = false
    expectSuccess = false
    engine { configureSession { setHTTPCookieStorage(null); setURLCredentialStorage(null) } }
    install(WebSockets) { maxFrameSize = MaxFrameBytes.toLong() }
}

internal actual fun decomposeForSearch(value: String) = (value as NSString).decomposedStringWithCanonicalMapping

internal actual val supportsWaveMesh = true
internal actual val mobileDeviceName: String get() = platform.UIKit.UIDevice.currentDevice.model

internal actual fun transportFailure(error: Exception): ConnectionFailure {
    val messages = generateSequence<Throwable>(error) { it.cause }.take(8).mapNotNull { it.message }.toList()
    if (messages.any { it.contains("NSURLErrorDomain") && ("-120" in it || "-1022" in it) })
        return ConnectionFailure("Could not verify the daemon’s TLS connection. Check its certificate and hostname.", false)
    return upgradeFailure(messages)
}

@Composable internal actual fun PlatformBack(enabled: Boolean, action: () -> Unit) = Unit

interface IosHost {
    fun readPreferences(): String?
    fun writePreferences(value: String)
    fun readToken(endpoint: String): String?
    fun writeToken(endpoint: String, token: String?): Boolean
    fun pickImage(result: IosAttachmentPickerResult)
    fun pickFile(result: IosAttachmentPickerResult)
    fun pasteImage(): NSData?
    fun thumbnail(data: NSData, limit: Int): NSData?
    fun preview(data: NSData, mime: String, navigation: FileNavigation?): platform.UIKit.UIView
    fun pdfPreview(data: NSData, pages: PdfPages, navigation: FileNavigation?): platform.UIKit.UIView
    fun showPage(view: platform.UIKit.UIView, index: Int)
    fun exportFile(data: NSData, name: String): Boolean
}

class IosAttachmentPickerResult internal constructor(private val complete: (NSData?, String?, String?, String?) -> Unit) {
    val imageLimit get() = ImageLimit
    val documentLimit get() = DocumentLimit

    // A null document MIME selects the image path. An unknown document type uses an empty string.
    fun finish(data: NSData?, name: String?, documentMime: String?, problem: String?) = complete(data, name, documentMime, problem)
}

internal val LocalIosHost = staticCompositionLocalOf<IosHost> { error("No iOS host") }

@Composable
internal actual fun rememberAttachments(result: (Result<DraftAttachment>) -> Unit): AttachmentActions {
    val native = LocalIosHost.current
    val callback = rememberUpdatedState(result)
    val scope = rememberCoroutineScope()
    fun accept(data: NSData, name: String, documentMime: String? = null) {
        scope.launch {
            val attachment = withContext(Dispatchers.Default) {
                runCatching {
                    if (documentMime == null) capture(data, name)
                    else documentAsset(name, documentMime, data.toByteArray())
                }
            }
            callback.value(attachment)
        }
    }
    fun pickerResult() = IosAttachmentPickerResult { data, name, documentMime, problem ->
        if (data != null) accept(data, name ?: "Photo", documentMime)
        else if (problem != null) callback.value(Result.failure(IllegalArgumentException(problem)))
    }
    return AttachmentActions(
        pickImage = { native.pickImage(pickerResult()) },
        pickFile = { native.pickFile(pickerResult()) },
        paste = {
            val image = native.pasteImage()
            if (image != null) accept(image, "Pasted image")
            else callback.value(Result.failure(IllegalArgumentException("No supported image is available on the clipboard.")))
        },
    )
}

private fun capture(data: NSData, name: String): ImageAsset {
    require(data.length > 0uL) { "Could not read the image." }
    require(data.length <= ImageLimit.toULong()) { "Images must be at most 5 MiB each." }
    val image = requireNotNull(UIImage(data = data)) { "Could not read the image." }
    return image.size.useContents { imageAsset(name, data.toByteArray(), (width * image.scale).toInt(), (height * image.scale).toInt()) }
}

private fun NSData.toByteArray() = ByteArray(length.toInt()).also { bytes ->
    if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), this.bytes, length) }
}

@OptIn(ExperimentalEncodingApi::class)
@Composable
internal actual fun attachmentPreview(asset: ImageAsset): ImageBitmap? {
    val host = LocalIosHost.current
    return produceState<ImageBitmap?>(null, asset) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(asset.base64)
                val original = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
                val thumbnail = host.thumbnail(original, PreviewPixels) ?: return@runCatching null
                Image.makeFromEncoded(thumbnail.toByteArray()).use { it.toComposeImageBitmap() }
            }.getOrNull()
        }
    }.value
}

fun mainViewController(host: IosHost): UIViewController = ComposeUIViewController {
    val controller = remember {
        MobileController(object : MobileStorage {
            override fun preferences() = host.readPreferences()
            override fun savePreferences(value: String) = host.writePreferences(value)
            override fun token(endpoint: String) = host.readToken(endpoint)
            override fun saveToken(endpoint: String, token: String?) { check(host.writeToken(endpoint, token)) { "Could not save daemon credentials in Keychain." } }
        })
    }
    DisposableEffect(controller) {
        controller.start()
        val center = NSNotificationCenter.defaultCenter
        val active = center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { controller.foreground(true) }
        val inactive = center.addObserverForName(UIApplicationWillResignActiveNotification, null, NSOperationQueue.mainQueue) { controller.foreground(false) }
        onDispose { center.removeObserver(active); center.removeObserver(inactive); controller.close() }
    }
    var reduceMotion by remember { mutableStateOf(UIAccessibilityIsReduceMotionEnabled()) }
    DisposableEffect(Unit) {
        val center = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName(UIAccessibilityReduceMotionStatusDidChangeNotification, null, NSOperationQueue.mainQueue) {
            reduceMotion = UIAccessibilityIsReduceMotionEnabled()
        }
        onDispose { center.removeObserver(observer) }
    }
    CompositionLocalProvider(LocalIosHost provides host, LocalReducedMotion provides reduceMotion) { MobileApp(controller) }
}
