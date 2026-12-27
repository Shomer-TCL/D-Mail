package com.shomer.email.db

import com.shomer.email.mail.ImapService
import com.shomer.email.mail.UidPaging
import org.junit.Assert.*
import org.junit.Test

class MetadataHeadProofTest {
    private fun envelope(uid: Long, generation: Long = 7, stamp: Long = 9) =
        ImapService.Envelope(uid, "Sender", "sender@example.test", "Subject", 1L, false, false, false,
            uidValidity = generation, mailboxObservation = stamp)

    private fun page(total: Int, range: LongRange? = null, next: Long? = null, vararg ids: Long) =
        ImapService.Page(ids.map { envelope(it) }, total, next, 7L, 9L, verifiedRange = range)

    @Test fun validPhysicalEmptyWithOrWithoutHistoricalUidCeiling() {
        for (range in listOf(null, 1L..500L)) {
            val proof = MetadataHeadProof.from(page(0, range), 50)!!
            assertEquals(0L, proof.newestUid)
            assertEquals(7L, proof.validity)
            assertEquals(range, proof.verifiedRange)
            assertNull(proof.nextBeforeUid)
            assertTrue(proof.uids.isEmpty())
            assertEquals(0, proof.totalCount)
        }
    }

    @Test fun boundedHeadKeepsOlderCursorAndDeletedTopUidCoverage() {
        val proof = MetadataHeadProof.from(page(20, 100L..500L, 100L, 100L, 210L, 499L), 3)!!
        assertEquals(499L, proof.newestUid)
        assertEquals(listOf(499L, 210L, 100L), proof.uids)
        assertEquals(100L, proof.nextBeforeUid ?: -1L)
        assertEquals(100L..500L, proof.verifiedRange)
        assertEquals(20, proof.totalCount)
        assertNull(MetadataHeadProof.from(page(20, 100L..500L, null, 100L, 210L, 499L), 3))
    }

    @Test fun completeHeadCanHaveSparseUidsAndNoOlderCursor() {
        val proof = MetadataHeadProof.from(page(3, 1L..500L, null, 100L, 210L, 499L), 5)!!
        assertNull(proof.nextBeforeUid)
        assertEquals(1L..500L, proof.verifiedRange)
        assertEquals(499L, proof.newestUid)
    }

    @Test fun rejectsUnverifiedSearchIncompleteAndMalformedPages() {
        val valid = page(3, 1L..10L, null, 2L, 5L, 10L)
        for (bad in listOf(
            valid.copy(searchIncomplete = true), valid.copy(searchTruncated = true),
            valid.copy(verifiedRange = null), valid.copy(verifiedRange = 5L..4L),
            valid.copy(verifiedRange = 0L..10L), valid.copy(verifiedRange = 1L..(UidPaging.MAX_UID+1)),
            valid.copy(totalCount = -1), valid.copy(totalCount = 4),
            valid.copy(envelopes = listOf(envelope(2), envelope(5), envelope(11))),
            valid.copy(envelopes = listOf(envelope(2), envelope(5), envelope(5))),
            valid.copy(nextBeforeUid = 2L), page(3, 2L..10L, null, 2L, 5L, 10L)
        )) assertNull(MetadataHeadProof.from(bad, 5))
        assertNull(MetadataHeadProof.from(valid, 0))
        assertNull(MetadataHeadProof.from(valid, UidPaging.MAX_PAGE_SIZE+1))
    }

    @Test fun rejectsWrongGenerationOrObservationStamp() {
        val valid = page(1, 1L..10L, null, 5L)
        for (bad in listOf(valid.copy(uidValidity = 0L), valid.copy(uidValidity = UidPaging.MAX_UID+1),
            valid.copy(mailboxObservation = 0L), valid.copy(envelopes = listOf(envelope(5, generation = 8))),
            valid.copy(envelopes = listOf(envelope(5, stamp = 10))))) {
            assertNull(MetadataHeadProof.from(bad, 2))
        }
    }

    @Test fun rejectsPhysicallyNonemptyMailboxWithoutExactHeadMembership() {
        assertNull(MetadataHeadProof.from(page(20, 1L..500L), 3))
        assertNull(MetadataHeadProof.from(page(20), 3))
        assertNull(MetadataHeadProof.from(page(0, 1L..500L, 1L), 3))
        assertNull(MetadataHeadProof.from(page(0, 2L..500L), 3))
        assertNull(MetadataHeadProof.from(page(20, 100L..500L, 100L, 101L, 210L, 499L), 3))
        assertNull(MetadataHeadProof.from(page(20, 100L..500L, 99L, 100L, 210L, 499L), 3))
        assertNull(MetadataHeadProof.from(page(20, 100L..500L, 100L, 100L, 210L), 3))
    }
}
