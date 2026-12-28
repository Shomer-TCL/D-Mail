package com.shomer.email.ui

import com.shomer.email.mail.HttpFetcher
import com.shomer.email.mail.ImageSource
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class ReaderImageBudgetTest {
    @Test fun normalSourceDimensionsGetBoundedPowerOfTwoSampleInsteadOfRejection() {
        for ((width, height) in listOf(1200 to 800, 1920 to 1080, 4000 to 3000, 800 to 1600)) {
            val sample = checkNotNull(ReaderImages.sampleFor(width, height, 150_000))
            assertTrue(sample > 1 && (sample and (sample - 1)) == 0)
            val w = (width + sample - 1) / sample
            val h = (height + sample - 1) / sample
            assertTrue(w <= 480 && h <= 1024 && w.toLong() * h <= 150_000)
        }
        assertEquals(1, ReaderImages.sampleFor(200, 100, 150_000))
        assertNotNull(ReaderImages.sampleFor(10_000, 1_000, 150_000))
        assertNotNull(ReaderImages.sampleFor(8_000, 6_000, 150_000))
        assertNull(ReaderImages.sampleFor(131_073, 10, 150_000))
        assertNull(ReaderImages.sampleFor(20_000, 20_000, 150_000))
        assertNull(ReaderImages.sampleFor(0, 200, 150_000))
        assertNull(ReaderImages.sampleFor(100, 100, 0))
    }

    @Test fun allEightSourcesCanFitWithoutOneLargeFirstImageExhaustingRetainedBudget() {
        var images = emptyMap<String, ReaderImages.Raster>()
        repeat(ReaderImages.MAX_IMAGES) { i ->
            val outcome = ReaderImages.admit(images, "source-$i", 8, explicitTap = false) { limit ->
                assertEquals(150_000L, limit.pixels)
                assertEquals(256 * 1024, limit.bytes)
                ReaderImages.Decode.Ready(ReaderImages.Raster(ByteArray(limit.bytes), "image/png", limit.pixels))
            }
            assertNull(outcome.failure)
            images = outcome.images
        }
        val budget = ReaderImages.Budget(images.values)
        assertEquals(8, budget.count)
        assertEquals(ReaderImages.MAX_TOTAL_BYTES, budget.bytes)
        assertEquals(ReaderImages.MAX_TOTAL_PIXELS, budget.pixels)
    }

    @Test fun explicitTapEvictsOldestOnlyAfterNewRasterSucceeds() {
        val old = ReaderImages.Raster(ByteArray(ReaderImages.MAX_IMAGE_BYTES), "image/png", 500_000)
        val existing = linkedMapOf("first" to old, "second" to old)
        val bulk = ReaderImages.admit(existing, "third", 3, explicitTap = false) {
            error("A full retained cache must not fetch another bulk image")
        }
        assertEquals(ReaderImages.Failure.BUDGET, bulk.failure)
        assertSame(existing, bulk.images)
        for (reason in listOf(ReaderImages.Failure.RETRYABLE, ReaderImages.Failure.UNSUPPORTED, ReaderImages.Failure.TOO_LARGE)) {
            val failed = ReaderImages.admit(existing, "third", 3, explicitTap = true) {
                ReaderImages.Decode.Refused(reason)
            }
            assertEquals(reason, failed.failure)
            assertSame(existing, failed.images)
        }
        val success = ReaderImages.admit(existing, "third", 3, explicitTap = true) { allowance ->
            ReaderImages.Decode.Ready(ReaderImages.Raster(ByteArray(allowance.bytes), "image/png", allowance.pixels))
        }
        assertNull(success.failure)
        assertEquals(setOf("second", "third"), success.images.keys)
        assertEquals(setOf("first", "second"), existing.keys)
        val budget = ReaderImages.Budget(success.images.values)
        assertTrue(budget.bytes <= ReaderImages.MAX_TOTAL_BYTES && budget.pixels <= ReaderImages.MAX_TOTAL_PIXELS)
    }

    @Test fun sourceStreamUsesSeparateLimitAndStopsAtOneSentinelByte() {
        val bytes = ByteArray(9) { it.toByte() }
        assertArrayEquals(bytes, ImageSource.read(ByteArrayInputStream(bytes), 9))
        val stream = ByteArrayInputStream(bytes)
        assertNull(ImageSource.read(stream, 5))
        assertEquals(3, stream.available())
        var readCalls = 0
        val zeroProgress = object : InputStream() {
            override fun read(b: ByteArray, off: Int, len: Int): Int = if (readCalls++ == 0) 0 else -1
            override fun read(): Int = 42
        }
        assertArrayEquals(byteArrayOf(42), ImageSource.read(zeroProgress, 5))
        // Legacy injected ByteArray limit does not cap disk preview input.
        assertEquals(2 * 1024 * 1024, ImageSource.MAX_BYTES)
        assertTrue(ImageSource.MAX_PREVIEW_FILE_BYTES > ImageSource.MAX_BYTES)
        assertEquals(1024 * 1024, ReaderImages.MAX_IMAGE_BYTES)
    }

    @Test fun transientHttpErrorsDifferFromDisallowedSourceAndType() {
        for (status in listOf(408, 429, 500, 503)) {
            assertEquals(ImageSource.Result.Failure.RETRYABLE, HttpFetcher.httpFailure(status))
        }
        for (status in listOf(301, 302, 403, 404, 415)) {
            assertEquals(ImageSource.Result.Failure.UNSUPPORTED, HttpFetcher.httpFailure(status))
        }
        assertNull(HttpFetcher.target("http://example.com/image.png"))
        assertNull(HttpFetcher.target("https://127.0.0.1/image.png"))
        assertNull(HttpFetcher.target("https://example.com:8443/image.png"))
        assertNull(HttpFetcher.target("https://name:secret@example.com/image.png"))
        assertFalse(ReaderImages.allowedReference("data:image/png;base64,abc"))
    }
}
