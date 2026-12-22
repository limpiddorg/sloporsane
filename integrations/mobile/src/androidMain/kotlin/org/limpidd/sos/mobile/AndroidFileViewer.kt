package org.limpidd.sos.mobile

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.SubcomposeAsyncImage
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.decode.SvgDecoder
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal actual fun rememberDownload(name: String, mime: String, bytes: ByteArray, save: LoadState<Unit>): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val download = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) scope.launch {
            save.run {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri)) { "Could not open destination." }.use { it.write(bytes) }
                }
            }
        }
    }
    return { download.launch(name) }
}

@Composable
internal actual fun NativePreview(name: String, mime: String, bytes: ByteArray, navigation: FileNavigation?) {
    when (mime) {
        // HTML owns its gestures. The toolbar remains swipeable above the WebView.
        "text/html" -> HtmlPreview(bytes)
        else -> ImageViewer(name, bytes, navigation)
    }
}

@Suppress("SetJavaScriptEnabled")
@Composable
private fun HtmlPreview(bytes: ByteArray) {
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
        WebView(context).apply {
            settings.apply {
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptEnabled = true
                domStorageEnabled = false
                setSupportMultipleWindows(true)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            }
            val html = isolatedHtml(bytes.decodeToString())
            loadData(android.util.Base64.encodeToString(html.toByteArray(), android.util.Base64.NO_WRAP), "text/html", "base64")
        }
    }, onRelease = { it.stopLoading(); it.destroy() })
}

@Composable
private fun ImageViewer(name: String, data: ByteArray, navigation: FileNavigation?) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    Column {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
            val bounds = constraints
            val transform = rememberTransformableState { zoom, delta, _ ->
                scale = (scale * zoom).coerceIn(1f, 10f)
                val x = bounds.maxWidth * (scale - 1) / 2
                val y = bounds.maxHeight * (scale - 1) / 2
                pan = Offset((pan.x + delta.x).coerceIn(-x, x), (pan.y + delta.y).coerceIn(-y, y))
            }
            val loader = remember {
                ImageLoader.Builder(context).components {
                    add(SvgDecoder.Factory())
                    if (Build.VERSION.SDK_INT >= 28) add(ImageDecoderDecoder.Factory()) else add(GifDecoder.Factory())
                }.build()
            }
            DisposableEffect(loader) { onDispose { loader.shutdown() } }
            val request = remember(data) {
                ImageRequest.Builder(context).data(data).memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED).networkCachePolicy(CachePolicy.DISABLED).build()
            }
            SubcomposeAsyncImage(request, name, imageLoader = loader,
                modifier = Modifier.fillMaxSize().fileSwipes(navigation)
                    .transformable(transform, canPan = { navigation == null || scale > 1f }).graphicsLayer {
                    scaleX = scale; scaleY = scale; translationX = pan.x; translationY = pan.y
                },
                loading = { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Progress("Loading image…") } },
                error = { Failure("Cannot display this image on this device.") })
        }
        TextButton(onClick = { scale = 1f; pan = Offset.Zero }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Fit") }
    }
}
