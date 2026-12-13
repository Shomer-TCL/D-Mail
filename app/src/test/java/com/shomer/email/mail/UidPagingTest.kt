package com.shomer.email.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import com.shomer.email.notify.NotificationCatchUp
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

    @Test fun notificationAcceptsSparseExactUidCoverageIncludingNoHits() {
        val cursor = NotificationCatchUp.Cursor(37, 1000)
        val window = NotificationCatchUp.window(cursor, 37, 1823)
        val range = (cursor.through + 1)..window.through
        assertEquals(1001L..1512L, range)
        val expected = longArrayOf(1001, 1402, 1512)
        assertEquals(expected.toList(), UidPaging.verifiedMembers(
            range, 512, { expected },
            { requested ->
                assertTrue(requested.contentEquals(expected))
                requested.toList()
            }, { it }
        ))
        assertEquals(emptyList<Long>(), UidPaging.verifiedMembers<Long>(
            range, 512, { longArrayOf() }, { error("no exact UID fetch when absent") }, { it }
        ))
    }

    @Test fun notificationRejectsIncompleteDuplicateOrWrongJavaMailMapping() {
        val range = 1001L..1512L
        val valid = longArrayOf(1003, 1108, 1450)
        val badMappings = listOf(
            listOf(1003L, 1450L), // JavaMail silently omitted an authoritative UID.
            listOf(1003L, null, 1450L), // Exact lookup could not resolve a message.
            listOf(1003L, 1450L, 1450L),
            listOf(1003L, 1109L, 1450L),
            listOf(1003L, 1108L, -1L),
        )
        for (actual in badMappings) assertThrows(IllegalStateException::class.java) {
            UidPaging.verifiedMembers(range, 512, { valid }, { actual }, { it })
        }
    }

    @Test fun notificationRejectsInvalidAuthoritativeMembershipBeforeLookingUpMessages() {
        val range = 1001L..1512L
        for (bad in listOf(longArrayOf(1001, 1001), longArrayOf(1001, 1513))) {
            assertThrows(IllegalStateException::class.java) {
                UidPaging.verifiedMembers<Long>(
                    range, 512, { bad }, { error("must reject invalid membership first") }, { it }
                )
            }
        }
        assertThrows(IllegalStateException::class.java) {
            UidPaging.verifiedMembers<Long>(
                range, 1, { longArrayOf(1001, 1002) }, { error("must honor cap") }, { it }
            )
        }
    }
}
