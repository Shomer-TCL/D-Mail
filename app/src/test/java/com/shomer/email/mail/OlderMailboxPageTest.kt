package com.shomer.email.mail

import org.junit.Assert.assertEquals
import org.junit.Test
import com.shomer.email.mail.OlderMailboxPage.Feedback
import com.shomer.email.mail.OlderMailboxPage.Presentation
import com.shomer.email.mail.OlderMailboxPage.Verdict

class OlderMailboxPageTest {
    @Test fun validPageAdvancesOnlyWithinItsMailboxAndCanExhaust() {
        val request = OlderMailboxPage.Request(generation = 81, beforeUid = 73)
        assertEquals(Verdict.ACCEPT, request.verify(81, 81, 72))
        assertEquals(Verdict.ACCEPT, request.verify(81, 81, 1))
        assertEquals(Verdict.ACCEPT, request.verify(81, 81, null))
    }

    @Test fun responseAndCurrentMailboxMustBothStillMatch() {
        val request = OlderMailboxPage.Request(81, 73)
        assertEquals(Verdict.MAILBOX_CHANGED, request.verify(82, 81, 72))
        assertEquals(Verdict.MAILBOX_CHANGED, request.verify(81, 82, null))
        assertEquals(Verdict.MAILBOX_CHANGED, request.verify(81, 0, 72))
        assertEquals(Verdict.MAILBOX_CHANGED, request.copy(generation = 0).verify(0, 0, 72))
    }

    @Test fun equalNewerAndInvalidUidCannotBecomeTheNextCursor() {
        val request = OlderMailboxPage.Request(81, 73)
        for (candidate in listOf(0L, -1L, 73L, 74L, Long.MAX_VALUE)) {
            assertEquals(Verdict.INVALID_BOUNDARY, request.verify(81, 81, candidate))
        }
        assertEquals(Verdict.INVALID_BOUNDARY, request.copy(beforeUid = Long.MAX_VALUE).verify(81, 81, null))
        assertEquals(73L, request.beforeUid)
    }

    @Test fun loadErrorReplacesSpinnerAndExplicitlyDistinguishesSavedMail() {
        assertEquals(Presentation.Loading, OlderMailboxPage.present(Feedback.Loading, true, true))
        val failure = Feedback.Failed(reason = 123)
        assertEquals(Presentation.Failed(123, true), OlderMailboxPage.present(failure, true, true))
        assertEquals(Presentation.Failed(123, false), OlderMailboxPage.present(failure, true, false))
        assertEquals(Presentation.Hidden, OlderMailboxPage.present(Feedback.Idle, true, false))
    }

    @Test fun neitherLoadingNorErrorTakesOverAnotherScreen() {
        assertEquals(Presentation.Hidden, OlderMailboxPage.present(Feedback.Loading, false, true))
        assertEquals(Presentation.Hidden, OlderMailboxPage.present(Feedback.Failed(123), false, true))
    }
}
