package com.shomer.email

import com.shomer.email.mail.BodyExtractor
import com.shomer.email.ui.ReaderImages
import java.io.ByteArrayInputStream
import java.io.InputStream
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMultipart
import org.junit.Assert.*
import org.junit.Test

class ReaderLimitsTest {
    private class TextPart(private val bytes: ByteArray, mime: String = "plain") : MimeBodyPart() {
        init { setHeader("Content-Type", "text/$mime; charset=UTF-8") }
        var amount = 0
        override fun getInputStream(): InputStream = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) amount += it }
        }
        override fun getContent(): Any = error("A text leaf must stream, not materialize")
    }

    private fun multipart(vararg parts: MimeBodyPart): MimeBodyPart {
        val body = MimeMultipart().apply { parts.forEach { addBodyPart(it) } }
        return object : MimeBodyPart() {
            init { setHeader("Content-Type", body.contentType) }
            override fun getContent(): Any = body
        }
    }

    @Test fun textStopsAfterOneSentinelEvenWithoutAnAdvertisedLength() {
        val exact = TextPart(ByteArray(BodyExtractor.MAX_BODY_BYTES) { 'a'.code.toByte() })
        assertEquals(BodyExtractor.MAX_BODY_BYTES, BodyExtractor.extract(exact).plain?.length)
        val excessive = TextPart(ByteArray(BodyExtractor.MAX_BODY_BYTES * 3))
        assertThrows(BodyExtractor.LimitExceeded::class.java) { BodyExtractor.extract(excessive) }
        assertEquals(BodyExtractor.MAX_BODY_BYTES + 1, excessive.amount)
    }

    @Test fun textAlternativesShareOneBudgetAndUseDeclaredCharset() {
        val a = TextPart("שלום".toByteArray())
        assertEquals("שלום", BodyExtractor.extract(a).plain)
        val p = TextPart(ByteArray(BodyExtractor.MAX_BODY_BYTES - 1))
        val h = TextPart(ByteArray(10), "html")
        assertThrows(BodyExtractor.LimitExceeded::class.java) { BodyExtractor.extract(multipart(p,h)) }
        assertEquals(2, h.amount)
    }

    @Test fun partCountAndDepthFailClosed() {
        val leaf = TextPart("a".toByteArray())
        val many = Array<MimeBodyPart>(130) { TextPart(ByteArray(0)) }
        assertThrows(BodyExtractor.LimitExceeded::class.java) { BodyExtractor.extract(multipart(*many)) }
        var nest: MimeBodyPart = leaf
        repeat(20) { nest = multipart(nest) }
        assertThrows(BodyExtractor.LimitExceeded::class.java) { BodyExtractor.extract(nest) }
        assertEquals(0, leaf.amount)
    }

    @Test fun imagesShareBytesPixelsAndCountAcrossDisplayModes() {
        val already = ReaderImages.Raster(ByteArray(ReaderImages.MAX_IMAGE_BYTES), "image/png", 500_000)
        val budget = ReaderImages.Budget(listOf(already))
        assertTrue(budget.accept(already))
        assertEquals(0, budget.bytesLeft)
        assertTrue(budget.full)
        assertFalse(budget.accept(ReaderImages.Raster(byteArrayOf(0), "image/png", 1)))
        val pixels = ReaderImages.Budget(listOf(already, already.copy(bytes = byteArrayOf(0))))
        assertFalse(pixels.accept(ReaderImages.Raster(byteArrayOf(0), "image/png", 200_001)))
        val tiny = ReaderImages.Raster(byteArrayOf(0), "image/png", 1)
        val count = ReaderImages.Budget(List(ReaderImages.MAX_IMAGES - 1) { tiny })
        assertTrue(count.accept(tiny))
        assertFalse(count.accept(tiny))
    }

    @Test fun messageProvidedInlineDataAndFileUrisAreNotImageSources() {
        assertTrue(ReaderImages.allowedReference("cid:abc@example.test"))
        assertTrue(ReaderImages.allowedReference("https://example.com/image.png"))
        assertFalse(ReaderImages.allowedReference("https://example.test/image.png"))
        assertFalse(ReaderImages.allowedReference("file:///sdcard/private.png"))
        assertFalse(ReaderImages.allowedReference("data:image/png;base64,abc"))
        assertFalse(ReaderImages.allowedReference("https://example.test/" + "a".repeat(2048)))
    }
}
