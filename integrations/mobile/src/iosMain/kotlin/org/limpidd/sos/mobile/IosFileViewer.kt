@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.WebKit.WKWebView

internal fun ByteArray.nativeData() = if (isEmpty()) NSData() else usePinned {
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
internal actual fun PdfPreview(bytes: ByteArray, pages: PdfPages, navigation: FileNavigation?) {
    val host = LocalIosHost.current
    UIKitView(factory = { host.pdfPreview(bytes.nativeData(), pages, navigation) }, modifier = Modifier.fillMaxSize(),
        update = { host.showPage(it, pages.index) })
}

@Composable
internal actual fun NativePreview(name: String, mime: String, bytes: ByteArray, navigation: FileNavigation?) {
    val host = LocalIosHost.current
    val view = remember {
        val data = if (mime == "text/html") isolatedHtml(bytes.decodeToString()).encodeToByteArray() else bytes
        host.preview(data.nativeData(), mime, navigation)
    }
    if (navigation == null || mime == "text/html" || view !is WKWebView) {
        UIKitView(factory = { view }, modifier = Modifier.fillMaxSize())
    } else {
        Column {
            UIKitView(factory = { view }, modifier = Modifier.weight(1f).fillMaxWidth())
            TextButton(onClick = { view.scrollView.zoomScale = 1.0 }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Fit") }
        }
    }
}
