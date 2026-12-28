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
            override fun read(): Int = super.read().also { if (it >= 0) amount++ }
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

    @Test fun remoteAlternativesRemainIndependentAndCacheCombinedBytesStayBounded() {
        val huge = "<div>" + "old quoted history ".repeat(40_000) + "</div>"
        for (htmlFirst in listOf(false, true)) {
            val html = TextPart(huge.toByteArray(), "html")
            val plain = TextPart("Complete current reply".toByteArray())
            val full = BodyExtractor.extractRemote(if (htmlFirst) multipart(html, plain) else multipart(plain, html))
            assertEquals("Complete current reply", full.plain)
            assertFalse(full.plainPartial)
            assertTrue(full.htmlPartial)
            assertEquals(BodyExtractor.MAX_BODY_BYTES + 1, html.amount)
            assertEquals("Complete current reply".toByteArray().size, plain.amount)
            assertTrue(full.plain.orEmpty().toByteArray().size + full.html.orEmpty().toByteArray().size <= BodyExtractor.MAX_BODY_BYTES)
        }
        val partialPlain = TextPart(("latest " + "x".repeat(BodyExtractor.MAX_BODY_BYTES * 2)).toByteArray())
        val completeHtml = TextPart("<p>Complete HTML alternate</p>".toByteArray(), "html")
        val inverse = BodyExtractor.extractRemote(multipart(partialPlain, completeHtml))
        assertTrue(inverse.plainPartial)
        assertFalse(inverse.htmlPartial)
        assertEquals("<p>Complete HTML alternate</p>", inverse.html)
    }

    @Test fun remotePrefixAtUtf8BoundaryRetainsCurrentAndNeverReadsAnAttachment() {
        // Three bytes remain for a four-byte emoji at the cutoff.
        val text = "current " + "x".repeat(BodyExtractor.MAX_BODY_BYTES - 3 - "current ".length) + "🙂older"
        val leaf = TextPart(text.toByteArray())
        val file = object : MimeBodyPart() {
            init { setHeader("Content-Type", "application/octet-stream"); fileName = "one.bin" }
            override fun getInputStream(): InputStream = error("Attachment bytes must not be fetched")
            override fun getContent(): Any = error("Attachment bytes must not be fetched")
            override fun getSize() = 16
        }
        val result = BodyExtractor.extractRemote(multipart(leaf, file))
        assertTrue(result.plainPartial)
        assertTrue(result.plain.orEmpty().startsWith("current "))
        assertFalse(result.plain.orEmpty().contains('�'))
        assertEquals(BodyExtractor.MAX_BODY_BYTES - 3, result.plain.orEmpty().toByteArray().size)
        assertEquals(BodyExtractor.MAX_BODY_BYTES + 1, leaf.amount)
        assertEquals(listOf("one.bin"), result.attachments.map { it.name })
        assertEquals(0, result.attachments.single().index)
        assertFalse(result.attachmentsPartial)
    }

    @Test fun remoteStructuralBoundKeepsPreviouslyReadBodyAndMarksMetadataIncomplete() {
        val first = TextPart("Readable current reply".toByteArray())
        val nested = Array<MimeBodyPart>(140) { TextPart(ByteArray(0)) }
        val extracted = BodyExtractor.extractRemote(multipart(first, *nested))
        assertEquals("Readable current reply", extracted.plain)
        assertFalse(extracted.plainPartial)
        assertTrue(extracted.attachmentsPartial)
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
