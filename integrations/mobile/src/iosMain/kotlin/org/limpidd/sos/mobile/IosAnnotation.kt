@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.limpidd.sos.mobile

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.impl.use
import platform.Foundation.NSData
import platform.Foundation.create

@Composable
internal actual fun annotationDecoder(): (ByteArray, Int) -> ImageBitmap? {
    val host = LocalIosHost.current
    return { bytes, limit ->
        val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
        // The native thumbnail path checks dimensions and applies EXIF orientation. Decode into a
        // writable bitmap here: toComposeImageBitmap() would mark the result immutable.
        host.thumbnail(data, limit)?.let { thumbnail ->
            Image.makeFromEncoded(thumbnail.toByteArray()).use { image ->
                ImageBitmap(image.width, image.height).also { bitmap ->
                    Canvas(bitmap.asSkiaBitmap()).use { it.drawImage(image, 0f, 0f) }
                }
            }
        }
    }
}

internal actual fun ImageBitmap.annotationPng(): ByteArray {
    val bitmap = asSkiaBitmap()
    bitmap.setImmutable()
    return Image.makeFromBitmap(bitmap).use { image ->
        checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { data ->
            data.getBytes(0, minOf(data.size, ImageLimit + 1))
        }
    }
}
