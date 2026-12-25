package com.shomer.email.ui

import com.shomer.email.FlavorConfig
import com.shomer.email.attach.AttachmentCache
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImageSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReaderOriginalImageTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun originalSaveRequiresBothExistingCapabilitiesAndExactCurrentMessage() {
        assertEquals(FlavorConfig.IMAGES && FlavorConfig.ATTACHMENTS, ReaderOriginalImage.maySave())
        val original = MailDb.CachedMessage("a", "INBOX", 5L, "Fixture", "fixture@example.test", "Subject",
            0L, false, false, false, "Body", "<img src='cid:fixture'>", 0, true, null, uidValidity = 7L)
        assertTrue(ReaderOriginalImage.sameMessage(original, original.copy(seen = true)))
        for (changed in listOf(original.copy(accountId = "b"), original.copy(folder = "Archive"),
            original.copy(uid = 6L), original.copy(uidValidity = 8L), original.copy(bodyFetched = false),
            original.copy(bodyTooLarge = true), original.copy(bodyHtml = "<img src='cid:other'>"))) {
            assertFalse(ReaderOriginalImage.sameMessage(original, changed))
        }
        assertEquals("image-2.jpg", ReaderOriginalImage.name(2, "image/jpeg"))
        assertEquals("image-2.png", ReaderOriginalImage.name(2, "image/png"))
    }

    @Test fun exactOriginalStreamAndSizeCapAreIndependentOfDisplayBudget() {
        val bytes = ByteArray(33_000) { (it % 7).toByte() }
        val output = ByteArrayOutputStream()
        assertEquals(bytes.size.toLong(), ImageSource.copy(ByteArrayInputStream(bytes), output, AttachmentCache.MAX_BYTES))
        assertArrayEquals(bytes, output.toByteArray())
        val limited = ByteArrayOutputStream()
        assertNull(ImageSource.copy(ByteArrayInputStream(bytes), limited, 10L))
        assertTrue(limited.size() <= 10)
        assertEquals(32L * 1024 * 1024, AttachmentCache.MAX_BYTES)
    }

    @Test fun originalTransferStageIsRemovedOnSuccessFailureAndAccountRemoval() {
        val cache = temporary.newFolder("cache")
        val lease = AttachmentCache.lease(cache, "fixture")
        lateinit var staged: File
        val result = AttachmentCache.withTemporary(lease) {
            staged = it
            it.writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(it.isFile)
            "result"
        }
        assertEquals("result", result)
        assertFalse(staged.exists())
        assertThrows(IllegalStateException::class.java) {
            AttachmentCache.withTemporary(lease) {
                staged = it
                it.writeBytes(byteArrayOf(3))
                throw IllegalStateException("cancelled fixture")
            }
        }
        assertFalse(staged.exists())
        AttachmentCache.clearAccount(cache, "fixture")
        assertNull(AttachmentCache.withTemporary(lease) { error("removed account must not create new stage") })
    }
}
