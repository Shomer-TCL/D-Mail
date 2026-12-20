package com.shomer.email.attach

import com.shomer.email.FlavorConfig
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.ui.ReaderAttachmentAction
import java.io.InputStream
import javax.mail.Part
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMultipart
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class AttachmentSelectionIdentityTest {
    private val choice = BodyExtractor.AttachmentMeta(4, "report.txt", "text/plain", 81)
    private fun matches(vararg current: BodyExtractor.AttachmentMeta) =
        ReaderAttachmentAction.matchesPart(choice, current.toList()) { it.index }

    @Test fun sameUidListMustStillContainExactlyTheSelectedPart() {
        val other = choice.copy(index = 5)
        assertTrue(matches(other, choice))
        assertFalse(matches(other))
        assertFalse(matches(choice.copy(name = "another.txt")))
        assertFalse(matches(choice.copy(mime = "application/pdf")))
        assertFalse(matches(choice.copy(sizeBytes = 80)))
        assertFalse(matches(choice, choice.copy(name = "duplicate-index")))
    }

    @Test fun anInvalidPartIndexCannotAcquireAnAction() {
        val invalid = choice.copy(index = -1)
        assertFalse(ReaderAttachmentAction.matchesPart(invalid, listOf(invalid)) { it.index })
    }

    @Test fun descriptorChangesCannotReuseAStaleCachedPartWithTheSameIndex() {
        val endpoint = listOf("imap.example.test", "993", "true", "fixture")
        val before = AttachmentCache.descriptorKey(endpoint, "a/b", "text/plain", 81)
        assertNotEquals(before, AttachmentCache.descriptorKey(endpoint, "a_b", "text/plain", 81))
        assertNotEquals(before, AttachmentCache.descriptorKey(endpoint, "a/b", "text/html", 81))
        assertNotEquals(before, AttachmentCache.descriptorKey(endpoint, "a/b", "text/plain", 82))
        assertNotEquals(before, AttachmentCache.descriptorKey(endpoint.toMutableList().apply { this[0] = "other.example.test" },
            "a/b", "text/plain", 81))
        assertEquals(before, AttachmentCache.descriptorKey(endpoint, "a/b", "text/plain", 81))
        assertFalse(before.contains("fixture"))
    }

    @Test fun aChangedMimePartIsRejectedBeforeItsBodyIsOpened() {
        assumeTrue(FlavorConfig.ATTACHMENTS)
        var bodyReads = 0
        val attachment = object : MimeBodyPart() {
            override fun getInputStream(): InputStream {
                bodyReads++
                return super.getInputStream()
            }
        }.apply {
            setText("synthetic attachment")
            setHeader("Content-Type", "text/plain")
            fileName = "original.txt"
            disposition = Part.ATTACHMENT
        }
        val multipart = MimeMultipart().apply { addBodyPart(attachment) }
        val message = MimeBodyPart().apply {
            setContent(multipart)
            setHeader("Content-Type", multipart.contentType)
        }
        val original = BodyExtractor.extract(message).attachments.single()
        assertSame(attachment, BodyExtractor.matchesAttachment(message, original))
        attachment.fileName = "replacement.txt"
        assertNull(BodyExtractor.matchesAttachment(message, original))
        assertEquals(0, bodyReads)
    }
}
