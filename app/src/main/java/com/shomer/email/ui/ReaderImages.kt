package com.shomer.email.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.shomer.email.mail.HttpFetcher
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/** The reader retains only a few validated, static image bodies per message. */
internal object ReaderImages {
    const val HOST = "dmail-images.invalid"
    const val ORIGIN = "https://$HOST"
    const val MAX_IMAGES = 8
    const val MAX_SOURCE_CHARS = 2048
    const val MAX_IMAGE_BYTES = 1024 * 1024
    const val MAX_TOTAL_BYTES = 2 * 1024 * 1024
    const val MAX_IMAGE_PIXELS = 500_000L
    const val MAX_TOTAL_PIXELS = 1_200_000L
    private const val MAX_SIDE = 2048

    data class Raster(val bytes: ByteArray, val mime: String, val pixels: Long)
    data class Sources(val urls: List<String> = emptyList(), val limited: Boolean = false)

    fun allowedReference(src: String) = src.length in 1..MAX_SOURCE_CHARS &&
        src.none { it.isISOControl() } &&
        ((src.startsWith("cid:", true) && src.length > 4) || HttpFetcher.target(src) != null)

    class Budget(images: Collection<Raster>) {
        var count = images.size
            private set
        var bytes = images.sumOf { it.bytes.size }
            private set
        var pixels = images.sumOf { it.pixels }
            private set
        val bytesLeft get() = minOf(MAX_IMAGE_BYTES, MAX_TOTAL_BYTES - bytes)
        val pixelsLeft get() = minOf(MAX_IMAGE_PIXELS, MAX_TOTAL_PIXELS - pixels)
        val full get() = count >= MAX_IMAGES || bytesLeft <= 0 || pixelsLeft <= 0

        fun accept(image: Raster): Boolean {
            if (full || image.pixels <= 0 || image.pixels > pixelsLeft ||
                image.bytes.isEmpty() || image.bytes.size > bytesLeft) return false
            count++
            bytes += image.bytes.size
            pixels += image.pixels
            return true
        }
    }

    fun sanitize(bytes: ByteArray, maxBytes: Int, maxPixels: Long): Raster? = runCatching {
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES || maxBytes <= 0 || maxPixels <= 0) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val expected = bounds.outWidth.toLong() * bounds.outHeight
        if (bounds.outWidth !in 1..MAX_SIDE || bounds.outHeight !in 1..MAX_SIDE ||
            expected > minOf(maxPixels, MAX_IMAGE_PIXELS)) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        try {
            val pixels = bitmap.width.toLong() * bitmap.height
            if (bitmap.width != bounds.outWidth || bitmap.height != bounds.outHeight || pixels != expected) return null
            // Re-encode exactly one raster; animations, SVG/CSS, and metadata do not reach the viewer.
            val alpha = bitmap.hasAlpha()
            val format = if (alpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val sink = ByteArrayOutputStream()
            val capped = object : OutputStream() {
                override fun write(b: Int) {
                    if (sink.size() >= maxBytes) throw IOException("Image exceeds budget")
                    sink.write(b)
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (len > maxBytes - sink.size()) throw IOException("Image exceeds budget")
                    sink.write(b, off, len)
                }
            }
            if (!bitmap.compress(format, 82, capped)) return null
            val encoded = sink.toByteArray()
            Raster(encoded, if (alpha) "image/png" else "image/jpeg", pixels).takeIf { encoded.isNotEmpty() }
        } finally {
            bitmap.recycle()
        }
    }.getOrNull()
}
