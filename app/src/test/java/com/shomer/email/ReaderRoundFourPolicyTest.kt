package com.shomer.email

import com.shomer.email.mail.ImapService
import com.shomer.email.ui.ReaderBodyFailure
import com.shomer.email.ui.ReaderSeenQueue
import com.shomer.email.ui.ReaderSeenQueue.Change
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import javax.mail.AuthenticationFailedException
import javax.mail.MessagingException
import javax.net.ssl.SSLException

class ReaderRoundFourPolicyTest {
    @Test fun explicitUnreadIsQueuedWhileAutomaticReadIsInFlight() {
        val queue = ReaderSeenQueue<Long>()
        assertEquals(Change(true, false), queue.offer(8, Change(true, false)))
        assertTrue(queue.displayedSeen(8, cachedSeen = false))
        assertNull(queue.offer(8, Change(false, true)))
        assertFalse(queue.displayedSeen(8, cachedSeen = true))
        assertEquals(Change(false, true), queue.complete(8))
        assertNull(queue.complete(8))
    }

    @Test fun latestExplicitStateWinsAndOtherUidIsIndependent() {
        val queue = ReaderSeenQueue<Long>()
        assertEquals(Change(false, true), queue.offer(8, Change(false, true)))
        assertNull(queue.offer(8, Change(true, true)))
        assertNull(queue.offer(8, Change(false, true)))
        assertNull(queue.offer(8, Change(true, false)))
        assertEquals(Change(true, false), queue.offer(9, Change(true, false)))
        assertEquals(Change(false, true), queue.complete(8))
        assertTrue(queue.displayedSeen(9, cachedSeen = false))
        queue.discard(8)
        assertTrue(queue.displayedSeen(8, cachedSeen = true))
    }

    @Test fun bodyFailuresExplainWhatHappenedRatherThanAllSayingOffline() {
        val credentials = MessagingException("Internal server text", AuthenticationFailedException())
        assertEquals(ReaderBodyFailure.SIGN_IN, ReaderBodyFailure.from(credentials))
        assertEquals(ReaderBodyFailure.NETWORK, ReaderBodyFailure.from(SocketTimeoutException()))
        assertEquals(ReaderBodyFailure.SECURITY, ReaderBodyFailure.from(SSLException("TLS")))
        assertEquals(ReaderBodyFailure.MAILBOX_CHANGED, ReaderBodyFailure.from(ImapService.MailboxChanged()))
        assertEquals(ReaderBodyFailure.SERVER, ReaderBodyFailure.from(IllegalStateException()))
        assertTrue(ReaderBodyFailure.NETWORK.retryable)
        assertFalse(ReaderBodyFailure.MISSING.retryable)
        assertFalse(ReaderBodyFailure.MAILBOX_CHANGED.retryable)
    }
}
