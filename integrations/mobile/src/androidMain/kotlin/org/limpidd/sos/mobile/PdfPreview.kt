package org.limpidd.sos.mobile

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.min
import kotlin.math.sqrt

// PdfRenderer needs a seekable descriptor. Unlink the private copy immediately after opening it.
private fun openPdf(directory: File, bytes: ByteArray): PdfRenderer {
    val file = File.createTempFile("preview", ".pdf", directory)
    try {
        file.writeBytes(bytes)
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return try { PdfRenderer(fd) } catch (e: Exception) { fd.close(); throw e }
    } finally { file.delete() }
}

@Composable
internal actual fun PdfPreview(bytes: ByteArray, pages: PdfPages, navigation: FileNavigation?) {
    Column(Modifier.fillMaxSize().fileSwipes(navigation)) { PdfDocument(bytes, pages) }
}

@Composable
private fun PdfDocument(bytes: ByteArray, pages: PdfPages) {
    val directory = LocalContext.current.cacheDir
    val document = remember(bytes) { LoadState<PdfRenderer>() }
    // Serialize page rendering and disposal of the renderer.
    val worker = remember { Dispatchers.IO.limitedParallelism(1) }
    LaunchedEffect(bytes) {
        var renderer: PdfRenderer? = null
        try {
            document.run { withContext(worker) { openPdf(directory, bytes).also { renderer = it; require(it.pageCount > 0) } } }
            document.value?.let { pages.update(0, it.pageCount) }
            awaitCancellation()
        } finally { withContext(NonCancellable + worker) { renderer?.close() } }
    }
    Failure(document.error)
    val pdf = document.value ?: return
    val page = pages.index
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = constraints.maxWidth
        val display = remember(page, width) { LoadState<Bitmap>() }
        LaunchedEffect(display) {
            display.run { withContext(worker) {
                pdf.openPage(page).use { p ->
                    val scale = min(width.toFloat() / p.width, sqrt(5_000_000f / p.width / p.height))
                    val bitmap = Bitmap.createBitmap((p.width * scale).toInt().coerceIn(1, 8192),
                        (p.height * scale).toInt().coerceIn(1, 8192), Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    p.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                }
            } }
        }
        Failure(display.error)
        display.value?.let { bitmap ->
            key(page) {
                Image(bitmap.asImageBitmap(), "Page ${page + 1}", Modifier.verticalScroll(rememberScrollState())
                    .fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height))
            }
        }
    }
}
