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
    @Test fun removalInvalidatesAStagedPrivateCopyAndKeepsOtherAccounts() {
        val root = temp.root
        val b = AttachmentCache.lease(root, "b")
        val other = File(root, "attachments/v3/${b.key}/item/b.txt")
        assertTrue(AttachmentCache.ensureScoped(b, other) { it.writeText("keep"); true })
        val a = AttachmentCache.lease(root, "a")
        val removed = File(root, "attachments/v3/${a.key}/item/a.txt")
        assertFalse(AttachmentCache.ensureScoped(a, removed) {
            it.writeText("pending")
            AttachmentCache.clearAccount(root, "a")
            false
        })
        assertFalse(removed.exists())
        assertEquals("keep", other.readText())
        assertFalse(AttachmentCache.ensureScoped(a, removed) { error("removed account must not write") })
    }

    @Test fun retentionRemovesOldestPrivateCacheEntryToFitQuota() {
        val old = temp.newFile("old").apply { writeText("1234"); setLastModified(1_000) }
        val newest = temp.newFile("new").apply { writeText("12"); setLastModified(2_000) }
        assertTrue(AttachmentCache.prune(temp.root, incoming = 3, limit = 5))
        assertFalse(old.exists())
        assertTrue(newest.exists())
    }
}
