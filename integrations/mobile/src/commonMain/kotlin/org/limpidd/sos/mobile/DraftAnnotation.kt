package org.limpidd.sos.mobile

// Keep the original and the editable strokes on this device. Only the flattened image is sent.
internal data class AnnotationSource(val name: String, val bytes: ByteArray, val previous: ImageAnnotation? = null) {
    fun flattened(png: ByteArray): ImageAsset {
        require(png.size >= 24 && png.isRasterImage() && png[0] == 0x89.toByte() && png.decodeToString(12, 16) == "IHDR") {
            "Could not save this image as PNG."
        }
        // IHDR stores the exported pixel dimensions as two big-endian integers.
        fun dimension(offset: Int) = (offset until offset + 4).fold(0) { n, i -> n * 256 + (png[i].toInt() and 255) }
        val stem = name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
            .filterNot(Char::isISOControl).trim().ifBlank { "image" }
        return imageAsset("${stem.take(236)}-annotated.png", png, dimension(16), dimension(20)).copy(annotation = this)
    }
}

internal class AnnotationRequest(val source: AnnotationSource, val replacing: IndexedValue<ImageAsset>? = null, val closePreview: () -> Unit)
