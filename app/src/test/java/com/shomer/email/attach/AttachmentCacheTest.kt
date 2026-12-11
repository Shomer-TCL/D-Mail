package com.shomer.email.attach

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentCacheTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun keysAreScopedToAccountFolderGenerationMessageAndPart() {
        val keys = listOf(
            AttachmentCache.identity("a", "INBOX", 4, 21, 0), AttachmentCache.identity("b", "INBOX", 4, 21, 0),
            AttachmentCache.identity("a", "Sent", 4, 21, 0), AttachmentCache.identity("a", "INBOX", 5, 21, 0),
            AttachmentCache.identity("a", "INBOX", 4, 22, 0), AttachmentCache.identity("a", "INBOX", 4, 21, 1)
        )
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test fun incompleteStreamsAreNeverPublishedAndEmptyFilesCanBe() {
        val f = File(temp.root, "part/copy")
        assertFalse(AttachmentCache.ensure(f) { it.writeText("partial"); false })
        assertThrows(IOException::class.java) {
            AttachmentCache.ensure(f) { it.writeText("partial"); throw IOException() }
        }
        assertFalse(f.exists())
        assertTrue(f.parentFile!!.listFiles()!!.isEmpty())
        assertTrue(AttachmentCache.ensure(f) { true })
        assertEquals(0L, f.length())
        assertTrue(AttachmentCache.ensure(f) { error("should reuse completed snapshot") })
    }

    @Test fun copyUsesActualBytes() {
        val actual = ByteArray(16 * 1024 + 3) { 85 }
        val output = ByteArrayOutputStream()
        AttachmentCache.copyBounded(actual.inputStream(), output, actual.size.toLong())
        assertArrayEquals(actual, output.toByteArray())
        assertThrows(IOException::class.java) {
            AttachmentCache.copyBounded(actual.inputStream(), ByteArrayOutputStream(), 16L * 1024)
        }
    }
}
