package com.shomer.email.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UidPagingTest {
    @Test fun exclusiveUidBoundarySurvivesEarlierExpungesAndNewDelivery() {
        val first = listOf(2L, 5L, 7L, 12L, 17L, 29L)
        val newest = first.takeLast(2)
        val before = newest.first()
        val now = listOf(2L, 7L, 12L, 29L, 34L) // Expunge two positions, including the cursor UID.
        val olderEnd = UidPaging.lastBefore(now.size, before) { now[it - 1] }
        assertEquals(3, olderEnd)
        assertEquals(listOf(7L, 12L), now.take(olderEnd).takeLast(2))
        assertEquals(0, UidPaging.lastBefore(now.size, 2L) { now[it - 1] })
    }

    @Test fun sparseLargeUidsNeedOnlyLogarithmicPositionProbes() {
        var calls = 0
        val last = UidPaging.lastBefore(1_000_000, 4_000_000_000L) {
            calls++
            it * 4000L
        }
        assertEquals(999_999, last)
        assertTrue(calls <= 21)
        assertEquals(0, UidPaging.lastBefore(0, 100) { error("empty mailbox should not issue a fetch") })
    }
}
