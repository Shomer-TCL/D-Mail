package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class InboxOverviewTest {
    private fun envelope(uid: Long) = ImapService.Envelope(uid, "Fixture", "fixture@example.test",
        "Fixture $uid", 0L, true, false, false, uidValidity = 9L, mailboxObservation = 3L)
    private val page = ImapService.Page(listOf(envelope(103), envelope(100)), 101, 100L,
        9L, 3L, 100L..103L)

    @Test fun countCoversWholeScopeNotJustHeadAndSharesSelectedGeneration() {
        val result = ImapService.InboxOverview.verified(73, page, 2, 9L, 101, 104L, 9L, 101, 104L)
        assertEquals(73, result.count.unread)
        assertEquals(9L, result.count.uidValidity)
        assertEquals(page, result.page)
        assertEquals(100L, result.page.nextBeforeUid)
    }

    @Test fun refusesIncompleteHeadChangedSelectionOrImpossibleCount() {
        fun verify(candidate: ImapService.Page = page, count: Int = 73, finalValidity: Long = 9L,
                   finalTotal: Int = 101, finalNext: Long = 104L) =
            ImapService.InboxOverview.verified(count, candidate, 2, 9L, 101, 104L,
                finalValidity, finalTotal, finalNext)
        assertThrows(ImapService.MailboxChanged::class.java) { verify(page.copy(envelopes = listOf(envelope(103)))) }
        assertThrows(ImapService.MailboxChanged::class.java) { verify(page.copy(uidValidity = 8L)) }
        assertThrows(ImapService.MailboxChanged::class.java) { verify(count = -1) }
        assertThrows(ImapService.MailboxChanged::class.java) { verify(count = 102) }
        assertThrows(ImapService.MailboxChanged::class.java) { verify(finalValidity = 10L) }
        assertThrows(ImapService.MailboxChanged::class.java) { verify(finalTotal = 100) }
        assertThrows(ImapService.MailboxChanged::class.java) { verify(finalNext = 105L) }
    }

    @Test fun allowsVerifiedEmptyHeadAndWholeScopeZero() {
        val empty = ImapService.Page(emptyList(), 0, null, 9L, 3L, 1L..103L)
        val result = ImapService.InboxOverview.verified(0, empty, 2, 9L, 0, 104L, 9L, 0, 104L)
        assertEquals(0, result.count.unread)
        assertTrue(result.page.envelopes.isEmpty())
    }
}
