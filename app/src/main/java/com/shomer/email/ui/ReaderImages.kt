package com.shomer.email.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.shomer.email.mail.HttpFetcher
import com.shomer.email.mail.ImageSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/** The reader retains only a few validated, static image bodies per message. */
internal object ReaderImages {
    const val HOST = "dmail-images.invalid"
    const val ORIGIN = "https://$HOST"
    const val MAX_IMAGES = 8
    const val MAX_REFERENCES = 128
    const val MAX_SOURCE_CHARS = 2048
    const val MAX_IMAGE_BYTES = 1024 * 1024
    const val MAX_TOTAL_BYTES = 2 * 1024 * 1024
    const val MAX_IMAGE_PIXELS = 500_000L
    const val MAX_TOTAL_PIXELS = 1_200_000L
    private const val MAX_SOURCE_SIDE = 131_072
    private const val MAX_SOURCE_PIXELS = 128_000_000L
    private const val MAX_RENDER_WIDTH = 480
    private const val MAX_RENDER_HEIGHT = 1024
    private const val MIN_ENCODED_BUDGET = 1024

    data class Raster(val bytes: ByteArray, val mime: String, val pixels: Long)
    data class Sources(val urls: List<String> = emptyList(), val limited: Boolean = false)
    enum class Failure { TOO_LARGE, UNSUPPORTED, RETRYABLE, BUDGET, NO_SPACE, BUSY }
    sealed interface Decode {
        data class Ready(val raster: Raster) : Decode
        data class Refused(val reason: Failure) : Decode
    }
    data class Limits(val bytes: Int, val pixels: Long)

    fun allowedReference(src: String) = src.length in 1..MAX_SOURCE_CHARS &&
        src.none { it.isISOControl() } &&
        ((src.startsWith("cid:", true) && src.length > 4) || HttpFetcher.target(src) != null)

    fun embedded(src: String): Boolean = src.startsWith("cid:", true)

    /** Automatic loading has no retry loop/eviction. Only sources actually emitted
     * for this message's expanded document are eligible. External requests are
     * automatic exclusively in the explicitly selected fourth mode. */
    fun automaticSources(mode: SafeWebView.RenderMode, imagesAllowed: Boolean,
                         sources: List<String>, attempted: Set<String>, loaded: Set<String>,
                         failed: Set<String>): List<String> {
        if (!imagesAllowed || !mode.images) return emptyList()
        return sources.asSequence().distinct()
            .filter { allowedReference(it) && it !in attempted && it !in loaded && it !in failed }
            .filter { if (embedded(it)) mode.autoEmbedded else mode.autoRemote }
            .take((MAX_IMAGES - attempted.size).coerceAtLeast(0)).toList()
    }

    /** Divide the retained budget across the message's known allowed sources.
     * A large first banner should not consume all memory intended for later images. */
    fun fairShare(sources: Int): Limits {
        val count = sources.coerceIn(1, MAX_IMAGES)
        return Limits(minOf(MAX_IMAGE_BYTES, MAX_TOTAL_BYTES / count),
            minOf(MAX_IMAGE_PIXELS, MAX_TOTAL_PIXELS / count))
    }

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

        fun allowance(sources: Int): Limits {
            val share = fairShare(sources)
            return Limits(minOf(bytesLeft, share.bytes), minOf(pixelsLeft, share.pixels))
        }

        fun accept(image: Raster): Boolean {
            if (full || image.pixels <= 0 || image.pixels > pixelsLeft ||
                image.bytes.isEmpty() || image.bytes.size > bytesLeft) return false
            count++
            bytes += image.bytes.size
            pixels += image.pixels
            return true
        }
    }

    /** Proposed replacement only. The caller commits this map only after
     * successfully decoding and admitting the requested new raster. */
    fun roomForTap(images: Map<String, Raster>, sources: Int): LinkedHashMap<String, Raster> {
        val proposed = LinkedHashMap(images)
        val share = fairShare(sources)
        while (proposed.isNotEmpty()) {
            val budget = Budget(proposed.values)
            if (!budget.full && budget.bytesLeft >= share.bytes && budget.pixelsLeft >= share.pixels) break
            proposed.remove(proposed.keys.first())
        }
        return proposed
    }

    data class Admission(val images: Map<String, Raster>, val failure: Failure? = null)

    /** Preserve the old map on any failed request, including a failed replacement. */
    fun admit(images: Map<String, Raster>, src: String, sources: Int, explicitTap: Boolean,
              load: (Limits) -> Decode): Admission {
        val proposed = if (explicitTap) roomForTap(images, sources) else LinkedHashMap(images)
        val budget = Budget(proposed.values)
        val allowance = budget.allowance(sources)
        if (budget.full || allowance.bytes < MIN_ENCODED_BUDGET || allowance.pixels <= 0)
            return Admission(images, Failure.BUDGET)
        return when (val result = load(allowance)) {
            is Decode.Refused -> Admission(images, result.reason)
            is Decode.Ready -> {
                val image = result.raster
                if (image.bytes.size > allowance.bytes || image.pixels > allowance.pixels || !budget.accept(image))
                    Admission(images, Failure.BUDGET)
                else {
                    proposed[src] = image
                    Admission(proposed)
                }
            }
        }
    }

    private fun ceilDiv(n: Int, d: Int) = ((n.toLong() + d - 1) / d).toInt()

    /** Compute a power-of-two pre-decode sample using worst-case rounded bounds. */
    fun sampleFor(width: Int, height: Int, maxPixels: Long): Int? {
        if (width !in 1..MAX_SOURCE_SIDE || height !in 1..MAX_SOURCE_SIDE ||
            width.toLong() * height > MAX_SOURCE_PIXELS || maxPixels <= 0) return null
        val limit = minOf(maxPixels, MAX_IMAGE_PIXELS)
        var sample = 1
        while (true) {
            val w = ceilDiv(width, sample)
            val h = ceilDiv(height, sample)
            if (w <= MAX_RENDER_WIDTH && h <= MAX_RENDER_HEIGHT && w.toLong() * h <= limit)
                return sample
            if (sample >= MAX_SOURCE_SIDE) return null
            sample *= 2
        }
    }

    private class CappedSink(private val limit: Int) : OutputStream() {
        private val sink = ByteArrayOutputStream(minOf(limit, 8192))
        var exceeded = false
            private set
        private fun check(n: Int) {
            if (n > limit - sink.size()) {
                exceeded = true
                throw IOException("Image exceeds retained budget")
            }
        }
        override fun write(b: Int) { check(1); sink.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { check(len); sink.write(b, off, len) }
        fun result(): ByteArray = sink.toByteArray()
    }

    /** Legacy injected in-memory fixture; production uses the disk decoder. */
    fun decode(bytes: ByteArray, maxBytes: Int, maxPixels: Long, checkActive: () -> Unit = {}): Decode {
        if (bytes.isEmpty()) return Decode.Refused(Failure.UNSUPPORTED)
        if (bytes.size > ImageSource.MAX_BYTES) return Decode.Refused(Failure.TOO_LARGE)
        return decodeSampled(maxBytes, maxPixels, checkActive) { opts ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }
    }

    fun decode(file: java.io.File, maxBytes: Int, maxPixels: Long, checkActive: () -> Unit = {}): Decode {
        if (!file.isFile || file.length() <= 0L) return Decode.Refused(Failure.UNSUPPORTED)
        if (file.length() > ImageSource.MAX_PREVIEW_FILE_BYTES) return Decode.Refused(Failure.TOO_LARGE)
        return decodeSampled(maxBytes, maxPixels, checkActive) { opts ->
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }
    }

    private fun decodeSampled(maxBytes: Int, maxPixels: Long, checkActive: () -> Unit,
                              decode: (BitmapFactory.Options) -> Bitmap?): Decode {
        val byteLimit = minOf(MAX_IMAGE_BYTES, maxBytes)
        if (byteLimit < MIN_ENCODED_BUDGET || maxPixels <= 0) return Decode.Refused(Failure.BUDGET)
        try {
            checkActive()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
            decode(bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return Decode.Refused(Failure.UNSUPPORTED)
            var sample = sampleFor(width, height, maxPixels) ?: return Decode.Refused(Failure.TOO_LARGE)
            // Only the common Android raster decoders with subsampling support
            // get the expanded source bounds; other formats retain their old
            // 2048px / 500k source guard even if their small static raster worked.
            if ((width > 2048 || height > 2048 || width.toLong() * height > MAX_IMAGE_PIXELS) &&
                bounds.outMimeType !in setOf("image/jpeg", "image/png", "image/webp"))
                return Decode.Refused(Failure.TOO_LARGE)

            while (sample <= MAX_SOURCE_SIDE) {
                checkActive()
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                val bitmap = decode(options)
                    ?: return Decode.Refused(Failure.UNSUPPORTED)
                try {
                    checkActive()
                    val pixels = bitmap.width.toLong() * bitmap.height
                    if (bitmap.width !in 1..ceilDiv(width, sample) || bitmap.height !in 1..ceilDiv(height, sample) ||
                        bitmap.width > MAX_RENDER_WIDTH || bitmap.height > MAX_RENDER_HEIGHT ||
                        pixels > minOf(maxPixels, MAX_IMAGE_PIXELS)) return Decode.Refused(Failure.UNSUPPORTED)
                    // Re-encode one static raster; source metadata and animations
                    // never reach the viewer. Retry at a smaller sample only
                    // when the retained encoded stream actually hit its cap.
                    val alpha = bitmap.hasAlpha()
                    val format = if (alpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                    val sink = CappedSink(byteLimit)
                    val ok = try { bitmap.compress(format, 82, sink) } catch (e: Exception) {
                        if (!sink.exceeded) throw e
                        false
                    }
                    checkActive()
                    if (ok && !sink.exceeded) {
                        val encoded = sink.result()
                        if (encoded.isEmpty()) return Decode.Refused(Failure.UNSUPPORTED)
                        return Decode.Ready(Raster(encoded, if (alpha) "image/png" else "image/jpeg", pixels))
                    }
                    if (!sink.exceeded) return Decode.Refused(Failure.UNSUPPORTED)
                    if (bitmap.width == 1 && bitmap.height == 1) return Decode.Refused(Failure.BUDGET)
                } finally {
                    bitmap.recycle()
                }
                sample *= 2
            }
            return Decode.Refused(Failure.BUDGET)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: OutOfMemoryError) {
            return Decode.Refused(Failure.BUDGET)
        } catch (_: Exception) {
            return Decode.Refused(Failure.UNSUPPORTED)
        }
    }
}
