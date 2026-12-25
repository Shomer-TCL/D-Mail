package com.shomer.email

import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.notify.NotificationCatchUp
import com.shomer.email.notify.MailCheckStatus
import com.shomer.email.notify.MailNoticeRetry
import java.net.SocketTimeoutException
import javax.mail.AuthenticationFailedException
import javax.mail.FolderNotFoundException
import javax.mail.MessagingException
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Test

class MailNoticePolicyTest {
    private fun window(prior: NotificationCatchUp.Cursor?, validity: Long, ceiling: Long, uids: List<Long>) =
        NotificationCatchUp.window(prior, validity, ceiling, uids.size) { uids[it - 1] }

    @Test fun firstCheckRecordsAnEmptyInboxAndFirstDeliveryIsEligible() {
        assertEquals(NotificationCatchUp.Window(0, false, false), window(null, 11, 0, emptyList()))
        assertEquals(NotificationCatchUp.Window(1, true, false),
            window(NotificationCatchUp.Cursor(11, 0), 11, 1, listOf(1L)))
    }

    @Test fun skipsAVastSparseUidGapWithoutSplittingTheFewActualArrivals() {
        val prior = NotificationCatchUp.Cursor(11, 10)
        assertEquals(NotificationCatchUp.Window(4_000_000_000L, true, false),
            window(prior, 11, 4_000_000_000L, listOf(5L, 10L, 500_000_000L, 3_800_000_000L)))
        assertEquals(NotificationCatchUp.Window(4_000_000_000L, true, false),
            window(prior, 11, 4_000_000_000L, listOf(5L, 10L)))
    }

    @Test fun denseBatchesBoundActualMembersAndContinueAtTheExactUid() {
        val uids = (1L..700L).toList()
        val prior = NotificationCatchUp.Cursor(11, 500)
        assertEquals(NotificationCatchUp.Window(628, true, true), window(prior, 11, 900, uids))
        assertEquals(NotificationCatchUp.Window(900, true, false),
            window(NotificationCatchUp.Cursor(11, 628), 11, 900, uids))
    }

    @Test fun mailboxReplacementStartsABaselineRatherThanComparingDifferentUidEpochs() {
        assertEquals(NotificationCatchUp.Window(22, false, false),
            window(NotificationCatchUp.Cursor(11, 650), 12, 22, emptyList()))
        assertEquals(NotificationCatchUp.Window(650, false, false),
            window(NotificationCatchUp.Cursor(11, 650), 11, 649, emptyList()))
    }

    @Test fun separatesSignInTlsNetworkFolderAndServerErrorsIncludingWrappedCauses() {
        assertEquals(ConnectionFailure.NETWORK, ConnectionFailure.from(MessagingException("details", SocketTimeoutException())))
        assertEquals(ConnectionFailure.SECURITY, ConnectionFailure.from(MessagingException("details", SSLException("TLS"))))
        assertEquals(ConnectionFailure.SIGN_IN, ConnectionFailure.from(AuthenticationFailedException()))
        assertEquals(ConnectionFailure.INBOX, ConnectionFailure.from(FolderNotFoundException()))
        assertEquals(ConnectionFailure.SERVER, ConnectionFailure.from(IllegalStateException()))
    }

    @Test fun onlyTwoRetriesForEligibleTransientNetworkFailures() {
        val outcome = MailCheckStatus.exception(MessagingException("wrapped", SocketTimeoutException()))
        assertEquals(MailCheckStatus.Outcome.NETWORK, outcome)
        assertTrue(MailNoticeRetry.shouldRetry(outcome, 0, eligible = true))
        assertTrue(MailNoticeRetry.shouldRetry(outcome, 1, eligible = true))
        assertFalse(MailNoticeRetry.shouldRetry(outcome, 2, eligible = true))
        assertFalse(MailNoticeRetry.shouldRetry(outcome, 100, eligible = true))
        assertFalse(MailNoticeRetry.shouldRetry(outcome, -1, eligible = true))
        assertFalse(MailNoticeRetry.shouldRetry(outcome, 0, eligible = false))
    }

    @Test fun noRetryForAnyOtherOutcomeIncludingMixedTlsOrSignInFailures() {
        for (outcome in MailCheckStatus.Outcome.values().filterNot { it == MailCheckStatus.Outcome.NETWORK }) {
            assertFalse(MailNoticeRetry.shouldRetry(outcome, 0, eligible = true))
        }
        val tls = SSLException("TLS").apply { initCause(SocketTimeoutException()) }
        val auth = AuthenticationFailedException("sign in").apply { setNextException(SocketTimeoutException()) }
        assertFalse(MailNoticeRetry.shouldRetry(MailCheckStatus.exception(tls), 0, eligible = true))
        assertFalse(MailNoticeRetry.shouldRetry(MailCheckStatus.exception(auth), 0, eligible = true))
    }
}
