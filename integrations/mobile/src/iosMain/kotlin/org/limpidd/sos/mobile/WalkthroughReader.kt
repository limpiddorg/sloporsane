package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.ExperimentalForeignApi
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.CoreGraphics.CGRectZero
import kotlinx.cinterop.readValue

@OptIn(ExperimentalForeignApi::class)
@Composable internal actual fun WalkthroughReader(html: String) {
    UIKitView(modifier = Modifier.fillMaxSize(), factory = {
        val config = WKWebViewConfiguration().apply { websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore() }
        WKWebView(CGRectZero.readValue(), config).apply { loadHTMLString(html, null) }
    })
}
