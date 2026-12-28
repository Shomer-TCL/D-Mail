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

    @Test fun processOwnedStreamingPassContinuesBeyondFormerWindowCapWithoutRetainingAllIds() {
        val confirmed = mutableListOf<Long>()
        val done = MarkMailboxRead.run(9000, window = { it..it },
            unread = { if (it.first in listOf(9000L, 5000L, 1L)) setOf(it.first) else emptySet() },
            mark = {}, verify = { it }, shouldContinue = { true },
            onVerified = { confirmed.addAll(it) })
        assertTrue(done.complete)
        assertEquals(listOf(9000L, 5000L, 1L), confirmed)
        assertTrue(done.confirmed.isEmpty())
    }

    @Test fun streamingPartialReceiptReconcilesKnownSubsetAndStops() {
        val confirmed = mutableListOf<Long>()
        val done = MarkMailboxRead.run(4000, window = { (it - 1)..it },
            unread = { it.toSet() }, mark = {},
            verify = { setOf(it.max()) }, shouldContinue = { true },
            onVerified = { confirmed.addAll(it) })
        assertFalse(done.complete)
        assertEquals(listOf(4000L), confirmed)
    }

    @Test fun streamedCommitFailureStopsBeforeAnotherWindow() {
        var writes = 0
        val done = MarkMailboxRead.run(3, window = { it..it }, unread = { it.toSet() },
            mark = { writes++ }, verify = { it }, shouldContinue = { true },
            onVerified = { throw IllegalStateException("stale generation") })
        assertFalse(done.complete)
        assertEquals(1, writes)
        assertNotNull(done.failure)
    }

    @Test fun longThreadReferencesKeepCompleteMostRecentIdentifiersAndNormalGroupsFit() {
        val ids = (1..60).map { "<message-$it@example.test>" }
        val bounded = MailboxLimits.threadChain(ids.joinToString(" "))
        assertTrue(bounded.length <= MailboxLimits.THREAD_HEADER)
        assertTrue(bounded.endsWith(ids.last()))
        assertTrue(bounded.split(" ").all { it in ids })
        val addresses = (1..120).joinToString(", ") { "person-$it@example.test" }
        val stored = MailboxLimits.addressHeader(arrayOf(addresses))
        assertEquals(addresses, stored)
        val reply = checkNotNull(ReplyRouting.pick("mine@example.test", "sender@example.test", "", stored, "", true))
        assertTrue(reply.cc.contains("person-120@example.test"))
    }

    @Test fun oversizedAddressCannotBecomeReplyFallbackOrTruncatedRecipients() {
        val tooLarge = MailboxLimits.addressHeader(arrayOf("friend@example.test,".repeat(MailboxLimits.ADDRESS_HEADER / 20 + 10)))
        assertEquals(MailboxLimits.HEADER_TOO_LARGE, tooLarge)
        assertNull(ReplyRouting.pick("mine@example.test", "sender@example.test", tooLarge, "", "", false))
        assertNull(ReplyRouting.pick("mine@example.test", "sender@example.test", "", tooLarge, "", true))
        assertNotNull(ReplyRouting.pick("mine@example.test", "sender@example.test", "", tooLarge, "", false))
        assertEquals("A", MailboxLimits.text("A\uD83D\uDE03B", 2))
        assertTrue(MailboxLimits.thread("<" + "x".repeat(1000) + ">").isEmpty())
    }
}
