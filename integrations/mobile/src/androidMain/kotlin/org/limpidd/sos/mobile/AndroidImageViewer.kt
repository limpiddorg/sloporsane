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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
internal actual fun workspaceImageViewer(controller: MobileController, sessionId: String): ((String) -> Unit)? {
    var selected by remember { mutableStateOf<String?>(null) }
    selected?.let { path ->
        Dialog(onDismissRequest = { selected = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            ImageViewer(path, controller, sessionId) { selected = null }
        }
    }
    return remember { { path: String -> selected = path } }
}

@Composable
private fun ImageViewer(path: String, controller: MobileController, sessionId: String, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val image = remember(path) { LoadState<ByteArray>() }
    val save = remember(path) { LoadState<Unit>() }
    val name = path.substringAfterLast('/')
    val mime = imageTypes.getValue(name.substringAfterLast('.').lowercase())
    LaunchedEffect(path) {
        image.run {
            loadWorkspaceImage { offset ->
                controller.ask("workspace.file", "sessionId" to sessionId, "path" to path, "offset" to offset)
            }
        }
    }
    val download = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        val data = image.value
        if (uri != null && data != null) scope.launch {
            save.run {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri)) { "Could not open destination." }.use { it.write(data) }
                }
            }
        }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { download.launch(name) }, enabled = image.value != null && !save.busy) { Text("Download") }
                TextButton(onClick = close) { Text("Close") }
            }
            if (save.error.isNotEmpty()) Text(save.error)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
                val bounds = constraints
                val transform = rememberTransformableState { zoom, delta, _ ->
                    scale = (scale * zoom).coerceIn(1f, 10f)
                    val x = bounds.maxWidth * (scale - 1) / 2
                    val y = bounds.maxHeight * (scale - 1) / 2
                    pan = Offset((pan.x + delta.x).coerceIn(-x, x), (pan.y + delta.y).coerceIn(-y, y))
                }
                val data = image.value
                when {
                    image.error.isNotEmpty() -> Text(image.error)
                    data == null -> CircularProgressIndicator()
                    else -> {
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
                            modifier = Modifier.fillMaxSize().transformable(transform).graphicsLayer {
                                scaleX = scale; scaleY = scale; translationX = pan.x; translationY = pan.y
                            },
                            loading = { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() } },
                            error = { Text("Cannot display this image on this device.") })
                    }
                }
            }
            TextButton(onClick = { scale = 1f; pan = Offset.Zero }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Fit") }
        }
    }
}
