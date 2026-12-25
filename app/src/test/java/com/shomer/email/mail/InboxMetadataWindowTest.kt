package com.shomer.email.mail

import javax.mail.FetchProfile
import javax.mail.UIDFolder
import org.junit.Assert.*
import org.junit.Test

class InboxMetadataWindowTest {
    @Test fun skipsFolderOpenOnlyForKnownCurrentGenerationAndCeiling() {
        assertTrue(InboxMetadataWindow.canSkip(72, 50, 72, 51))
        assertFalse(InboxMetadataWindow.canSkip(72, 50, 73, 51))
        assertFalse(InboxMetadataWindow.canSkip(72, 50, 72, 52))
        assertFalse(InboxMetadataWindow.canSkip(72, 50, 72, 49))
        assertFalse(InboxMetadataWindow.canSkip(72, 0, 72, 1))
        assertFalse(InboxMetadataWindow.canSkip(0, 50, 0, 51))
    }

    @Test fun seedAndDeltaAreBoundedByMembersNotUidWidth() {
        var probes = 0
        fun uidAt(position: Int): Long { probes++; return position * 1000L }
        assertEquals(51_000L..100_000L, InboxMetadataWindow.range(0, 0, 72, 100, 50, ::uidAt))
        assertEquals(91_000L..100_000L, InboxMetadataWindow.range(72, 90_000, 72, 100, 25, ::uidAt))
        assertEquals(873_000L..1_000_000L, InboxMetadataWindow.range(72, 100_000, 72, 1000, 25, ::uidAt))
        assertEquals(873_000L..1_000_000L, InboxMetadataWindow.range(71, 999_000, 72, 1000, 200, ::uidAt))
        assertNull(InboxMetadataWindow.range(72, 100_000, 72, 100, 50, ::uidAt))
        assertNull(InboxMetadataWindow.range(0, 0, 72, 0, 50, ::uidAt))
        assertTrue("Only bounded UID-position probes, not a mailbox-wide scan", probes < 40)
    }

    @Test fun metadataResolverRequiresExactKnownUnreadUidSetAndBound() {
        val known = listOf(9L, 5000L, 10001L)
        val result = InboxMetadataWindow.exact(known, resolve = { ids ->
            assertArrayEquals(known.toLongArray(), ids)
            ids.reversed()
        }, uidOf = { it })
        assertEquals(known.toSet(), result.toSet())
        assertThrows(IllegalStateException::class.java) {
            InboxMetadataWindow.exact(known, { listOf(9L, 5000L, 999L) }, { it })
        }
        assertThrows(IllegalStateException::class.java) {
            InboxMetadataWindow.exact(known, { listOf(9L, null, 10001L) }, { it })
        }
        assertThrows(IllegalStateException::class.java) {
            InboxMetadataWindow.exact((1L..129L).toList(), { error("must reject before fetching") }, { it: Long -> it })
        }
        assertThrows(IllegalArgumentException::class.java) {
            InboxMetadataWindow.exact(listOf(0L), { error("must reject before fetching") }, { it: Long -> it })
        }
    }

    @Test fun actualSharedFetchProfileContainsEnvelopeFlagsAndMetadataOnly() {
        val account = MailAccount("fixture", "", "fixture@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        val profile = ImapService(account).envelopeProfile()
        assertEquals(setOf(FetchProfile.Item.ENVELOPE, FetchProfile.Item.FLAGS,
            FetchProfile.Item.CONTENT_INFO, UIDFolder.FetchProfileItem.UID), profile.items.toSet())
        assertEquals(setOf("Message-ID", "References", "In-Reply-To", "Reply-To", "To", "Cc", "List-Unsubscribe"),
            profile.headerNames.toSet())
    }
}
