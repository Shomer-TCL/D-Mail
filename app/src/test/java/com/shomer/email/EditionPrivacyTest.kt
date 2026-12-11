package com.shomer.email

import com.shomer.email.mail.BodyExtractor
import com.shomer.email.ui.ReadMessageScope
import com.shomer.email.ui.ReadPrivacyPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import javax.mail.Part
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMultipart

/** This same suite runs against four independently compiled flavor source sets. */
class EditionPrivacyTest {
    private data class Edition(val attachments: Boolean, val images: Boolean, val nativeInText: Boolean)

    private val expectedFlavor = System.getenv("DMAIL_EXPECTED_EDITION") ?: FlavorConfig.NAME
    private val edition = mapOf(
        "kosher" to Edition(false, false, false),
        "plus" to Edition(true, false, false),
        "pro" to Edition(true, true, false),
        "gefilte" to Edition(true, true, true),
    ).getValue(expectedFlavor)

    @Test fun variantCompilesTheExpectedPolicy() {
        assertEquals(expectedFlavor, FlavorConfig.NAME)
        assertEquals(edition.attachments, FlavorConfig.ATTACHMENTS)
        assertEquals(edition.images, FlavorConfig.IMAGES)
        assertEquals(edition.nativeInText, FlavorConfig.WEBVIEW_IMAGES)
    }

    @Test fun bodyExtractionOnlyReadsUnattachedText() {
        val mail = sampleMessage()
        val extracted = BodyExtractor.extract(mail.root)

        assertEquals("visible plain body", extracted.plain)
        assertEquals("<p>visible HTML body</p>", extracted.html)
        assertEquals(3, extracted.blockedParts)
        assertEquals(listOf(0, 1, 2), extracted.attachments.map { it.index })
        assertEquals("named.txt", extracted.attachments.first().name)
        assertEquals(1, mail.plain.reads)
        assertEquals(1, mail.html.reads)
        assertTrue(mail.blocked.all { it.reads == 0 })
    }

    @Test fun binaryLookupsNeedEditionCapabilityAndDoNotFetchPayloads() {
        val mail = sampleMessage()
        if (edition.attachments) {
            assertSame(mail.named, BodyExtractor.findBlockedPart(mail.root, 0))
            assertSame(mail.multipartAttachment, BodyExtractor.findBlockedPart(mail.root, 2))
        } else {
            assertThrows(IllegalArgumentException::class.java) { BodyExtractor.findBlockedPart(mail.root, 0) }
        }
        if (edition.images) {
            assertSame(mail.cid, BodyExtractor.findCidPart(mail.root, "<inline-id>"))
            assertNull("CID references may only fetch declared images", BodyExtractor.findCidPart(mail.root, "not-an-image"))
        } else {
            assertThrows(IllegalArgumentException::class.java) { BodyExtractor.findCidPart(mail.root, "inline-id") }
        }
        assertTrue((mail.blocked + listOf(mail.plain, mail.html)).all { it.reads == 0 })
    }

    @Test fun noRemoteContentOrAutomaticImagesWithoutOptIn() {
        for (scheme in listOf("http", "https", "data", "file", "content", "javascript")) {
            assertFalse(ReadPrivacyPolicy.mayAllowResource(scheme, mainFrame = false, localImages = false, network = false))
        }
        assertFalse(ReadPrivacyPolicy.mayRenderImages(false))
        assertFalse(ReadPrivacyPolicy.mayLoadRemoteImagesInHtml(false))
        assertFalse(ReadPrivacyPolicy.mayLoadNativeImagesInText(false))
        assertFalse(ReadPrivacyPolicy.mayAutoLoadImages(globalOptIn = false, senderOptIn = false))
        assertFalse(ReadPrivacyPolicy.contentSecurityPolicy(false).contains("https:"))
    }

    @Test fun explicitActionsCannotBypassEditionOrOpenNavigationAndLocalFiles() {
        assertEquals(edition.images, ReadPrivacyPolicy.mayRenderImages(true))
        assertEquals(edition.images, ReadPrivacyPolicy.mayLoadRemoteImagesInHtml(true))
        assertEquals(edition.nativeInText, ReadPrivacyPolicy.mayLoadNativeImagesInText(true))
        assertEquals(edition.images, ReadPrivacyPolicy.mayAutoLoadImages(globalOptIn = true, senderOptIn = false))
        assertEquals(edition.images, ReadPrivacyPolicy.mayAutoLoadImages(globalOptIn = false, senderOptIn = true))
        for (scheme in listOf("file", "content", "javascript")) {
            assertFalse(ReadPrivacyPolicy.mayAllowResource(scheme, mainFrame = false, localImages = true, network = true))
        }
        assertFalse(ReadPrivacyPolicy.mayAllowResource("https", mainFrame = true, localImages = true, network = true))
        assertEquals(edition.images, ReadPrivacyPolicy.mayAllowResource("https", mainFrame = false, localImages = true, network = true))
        assertEquals(edition.images, ReadPrivacyPolicy.mayAllowResource("data", mainFrame = false, localImages = true, network = false))
        val policy = ReadPrivacyPolicy.contentSecurityPolicy(true)
        assertTrue(policy.contains("default-src 'none'"))
        assertTrue(policy.contains("form-action 'none'"))
        assertTrue(policy.contains("base-uri 'none'"))
        assertEquals(edition.images, policy.contains("img-src data: http: https:"))
    }

    @Test fun priorMessageApprovalCannotAuthorizeTheNextMessageOrAReopenedMessage() {
        val scope = ReadMessageScope()
        val first = scope.next()
        assertTrue(scope.isCurrent(first))
        val second = scope.next()
        assertFalse(scope.isCurrent(first))
        assertTrue(scope.isCurrent(second))
        val firstReopened = scope.next()
        assertFalse(scope.isCurrent(first))
        assertFalse(scope.isCurrent(second))
        assertTrue(scope.isCurrent(firstReopened))
    }

    private class CountingPart(mime: String, private val body: Any) : MimeBodyPart() {
        var reads: Int = 0
            private set

        init { setHeader("Content-Type", mime) }

        override fun getContent(): Any {
            reads++
            return body
        }

        override fun getInputStream(): InputStream {
            reads++
            return ByteArrayInputStream((body as? String)?.toByteArray(Charsets.UTF_8) ?: ByteArray(0))
        }
    }

    private class SampleMessage {
        val plain = CountingPart("text/plain", "visible plain body")
        val html = CountingPart("text/html", "<p>visible HTML body</p>")
        val named = CountingPart("text/plain; name=named.txt", "must not read attached text").apply {
            setHeader("Content-ID", "<not-an-image>")
        }
        val cid = CountingPart("image/png", ByteArray(0)).apply { setHeader("Content-ID", "<inline-id>") }
        val attachedChild = CountingPart("text/plain", "must not read child of attached multipart")
        val multipartAttachment = CountingPart("multipart/mixed", multipart(attachedChild)).apply {
            disposition = Part.ATTACHMENT
        }
        val root = CountingPart("multipart/mixed", multipart(plain, html, named, cid, multipartAttachment))
        val blocked = listOf(named, cid, multipartAttachment, attachedChild)
    }

    private fun sampleMessage() = SampleMessage()

    companion object {
        private fun multipart(vararg parts: CountingPart) = MimeMultipart().apply {
            parts.forEach { addBodyPart(it) }
        }
    }
}
