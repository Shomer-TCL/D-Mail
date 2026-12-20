package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class AttachmentMetadataTest {
    @Test fun limitsNamesInUtf8WithoutCuttingASurrogatePair() {
        val safe = AttachmentMetadata.name("🙂".repeat(45))
        assertEquals("🙂".repeat(30), safe)
        assertEquals(120, safe.toByteArray().size)
        assertEquals("attachment", AttachmentMetadata.name(" .. "))
        assertEquals("a_b_c_d", AttachmentMetadata.name("a/b\u202Ec\nd"))
    }

    @Test fun acceptsOnlyOneCanonicalMediaType() {
        assertEquals("image/png", AttachmentMetadata.type("IMAGE/PNG"))
        listOf(null, " text/plain", "a/b; x=y", "text/plain\n", "a/b c/d")
            .forEach { assertEquals("application/octet-stream", AttachmentMetadata.type(it)) }
    }
}
