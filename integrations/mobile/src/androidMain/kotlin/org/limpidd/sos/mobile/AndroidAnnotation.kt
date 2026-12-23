package org.limpidd.sos.mobile

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

@Composable
internal actual fun annotationDecoder(): (ByteArray, Int) -> ImageBitmap? {
    if (Build.VERSION.SDK_INT < 28) {
        val decode = thumbnailDecoder()
        return { bytes, limit ->
            decode(bytes, limit)?.asAndroidBitmap()?.copy(Bitmap.Config.ARGB_8888, true)?.asImageBitmap()
        }
    }
    return { bytes, limit ->
        // ImageDecoder also applies the photo's EXIF orientation before we map any strokes.
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val size = info.size
            require(size.width in 1..16_384 && size.height in 1..16_384 && size.width.toLong() * size.height <= 40_000_000)
            val longest = maxOf(size.width, size.height)
            if (longest > limit) decoder.setTargetSize(
                maxOf(1, size.width * limit / longest), maxOf(1, size.height * limit / longest))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
        }.asImageBitmap()
    }
}

internal actual fun ImageBitmap.annotationPng(): ByteArray {
    // Keep at most one byte past the budget so the editor can report oversize without a huge allocation.
    val output = object : ByteArrayOutputStream() {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            super.write(bytes, offset, minOf(length, ImageLimit + 1 - size()))
        }
    }
    check(asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, output))
    return output.toByteArray()
}
