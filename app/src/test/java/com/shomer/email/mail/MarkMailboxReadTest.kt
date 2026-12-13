package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class MarkMailboxReadTest {
    @Test fun marksAndVerifiesOnlySelectedExactUids() {
        val writes = arrayListOf<Set<Long>>()
        val done = MarkMailboxRead.run(120,
            window = { if (it == 120L) 101L..120L else 1L..100L },
            unread = { if (it.last == 120L) setOf(104L, 120L) else setOf(3L) },
            mark = { writes.add(it) }, verify = { it }, shouldContinue = { true })
        assertTrue(done.complete)
        assertEquals(listOf(setOf(104L, 120L), setOf(3L)), writes)
        assertEquals(setOf(3L, 104L, 120L), done.confirmed)
    }

    @Test fun partialReceiptCommitsOnlySeenIdsAndDoesNotContinue() {
        var writes = 0
        val done = MarkMailboxRead.run(120, window = { 101L..120L },
            unread = { setOf(102L, 108L) }, mark = { writes++ },
            verify = { setOf(108L) }, shouldContinue = { true })
        assertFalse(done.complete)
        assertEquals(1, writes)
        assertEquals(setOf(108L), done.confirmed)
    }

    @Test fun partialStoreErrorMayHaveConfirmedResults() {
        val done = MarkMailboxRead.run(120, window = { 1L..120L },
            unread = { setOf(8L, 12L) }, mark = { throw java.io.IOException("partial") },
            verify = { setOf(8L) }, shouldContinue = { true })
        assertFalse(done.complete)
        assertEquals(setOf(8L), done.confirmed)
    }

    @Test fun unverifiedChunkNeverChangesLocalStateAndPreservesPriorChunk() {
        val done = MarkMailboxRead.run(120,
            window = { if (it == 120L) 101L..120L else 1L..100L },
            unread = { if (it.last == 120L) setOf(115L) else setOf(71L) },
            mark = {}, verify = { if (115L in it) it else throw java.io.IOException("lost") },
            shouldContinue = { true })
        assertFalse(done.complete)
        assertEquals(setOf(115L), done.confirmed)
        assertNotNull(done.failure)
    }

    @Test fun cancellationBeforeWriteAvoidsMutation() {
        var calls = 0
        val done = MarkMailboxRead.run(2, window = { 1L..2L },
            unread = { setOf(2L) }, mark = { fail("Canceled") }, verify = { emptySet() },
            shouldContinue = { ++calls == 1 })
        assertFalse(done.complete)
        assertTrue(done.confirmed.isEmpty())
    }

    @Test fun liveUidMembershipOutsideRequestedWindowRefusesWrites() {
        val done = MarkMailboxRead.run(2, window = { 1L..2L },
            unread = { setOf(3L) }, mark = { fail("Out of snapshot") }, verify = { emptySet() },
            shouldContinue = { true })
        assertFalse(done.complete)
        assertTrue(done.confirmed.isEmpty())
    }

    @Test fun boundedOperationStopsWithExplicitPartialResult() {
        val done = MarkMailboxRead.run(100, window = { it..it }, unread = { setOf(it.first) },
            mark = {}, verify = { it }, shouldContinue = { true })
        assertFalse(done.complete)
        assertEquals((69L..100L).toSet(), done.confirmed)
    }

    @Test fun oversizedAddressCannotBecomeReplyFallbackOrTruncatedRecipients() {
        val tooLarge = MailboxLimits.addressHeader(arrayOf("friend@example.test,".repeat(200)))
        assertEquals(MailboxLimits.HEADER_TOO_LARGE, tooLarge)
        assertNull(ReplyRouting.pick("mine@example.test", "sender@example.test", tooLarge, "", "", false))
        assertNull(ReplyRouting.pick("mine@example.test", "sender@example.test", "", tooLarge, "", true))
        assertNotNull(ReplyRouting.pick("mine@example.test", "sender@example.test", "", tooLarge, "", false))
        assertEquals("A", MailboxLimits.text("A\uD83D\uDE03B", 2))
        assertTrue(MailboxLimits.thread("<" + "x".repeat(1000) + ">").isEmpty())
    }
}
