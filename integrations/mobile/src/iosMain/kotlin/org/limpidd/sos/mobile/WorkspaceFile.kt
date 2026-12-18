@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create

private fun ByteArray.nativeData() = if (isEmpty()) NSData() else usePinned {
    NSData.create(bytes = it.addressOf(0), length = size.toULong())
}

@Composable
internal actual fun rememberDownload(name: String, mime: String, bytes: ByteArray, save: LoadState<Unit>): () -> Unit {
    val host = LocalIosHost.current
    return {
        save.error = if (host.exportFile(bytes.nativeData(), name)) "" else "Could not export this file."
    }
}

@Composable
internal actual fun PdfPreview(bytes: ByteArray, pages: PdfPages) {
    val host = LocalIosHost.current
    UIKitView(factory = { host.pdfPreview(bytes.nativeData(), pages) }, modifier = Modifier.fillMaxSize(),
        update = { host.showPage(it, pages.index) })
}

@Composable
internal actual fun NativePreview(name: String, mime: String, bytes: ByteArray) {
    val host = LocalIosHost.current
    UIKitView(factory = {
        val data = if (mime == "text/html") isolatedHtml(bytes.decodeToString()).encodeToByteArray() else bytes
        host.preview(data.nativeData(), mime)
    }, modifier = Modifier.fillMaxSize())
}
