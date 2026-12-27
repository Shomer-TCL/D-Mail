package com.shomer.email.mail

import com.sun.mail.iap.ProtocolException
import com.sun.mail.iap.Response
import com.sun.mail.imap.protocol.IMAPResponse
import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class UnreadCountPeriodTest {
    private val zone = TimeZone.getTimeZone("America/New_York")
    @Test fun periodIncludesTodayAndHandlesDaylightSavingWithoutFixedHourSubtraction() {
        val now = Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.MARCH, 10, 17, 30) }
        assertNull(UnreadCountPeriod.cutoff(0, now.timeInMillis, zone))
        val cutoff = checkNotNull(UnreadCountPeriod.cutoff(7, now.timeInMillis, zone))
        assertEquals("04-Mar-2026", UnreadCountPeriod.dateAtom(cutoff, zone))
        val day = Calendar.getInstance(zone).apply { timeInMillis = cutoff }
        assertEquals(0, day.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, day.get(Calendar.MINUTE))
        assertThrows(IllegalArgumentException::class.java) { UnreadCountPeriod.cutoff(1, now.timeInMillis, zone) }
    }

    @Test fun selectedInboxCountUsesUnseenForAllTimeAndSinceOnlyForDatedScope() {
        assertEquals(listOf("UNSEEN"), UnreadCountPeriod.criteria(null))
        assertEquals(listOf("UNSEEN", "SINCE", "04-Mar-2026"), UnreadCountPeriod.criteria("04-Mar-2026"))
    }

    @Test fun nativeCountSupportsZeroAndLargeUncachedMailboxes() {
        assertEquals(617, UnreadCountPeriod.collect(responses(
            "* ESEARCH (TAG \"A1\") UID COUNT 617", "A1 OK search"), null, true))
        assertEquals(0, UnreadCountPeriod.collect(responses(
            "* ESEARCH UID COUNT 0", "A1 OK search"), null, true))
        assertEquals(3, UnreadCountPeriod.collect(responses(
            "* SEARCH 10 12 15", "A1 OK search"), 10L..15L, false))
    }

    @Test fun missingDuplicateOutOfScopeAndIncompleteRepliesFailClosed() {
        for (r in arrayOf(
            responses("A1 NO denied"),
            responses("* ESEARCH UID COUNT 2", "A1 BAD denied"),
            responses("* ESEARCH UID COUNT -1", "A1 OK"),
            responses("* ESEARCH UID COUNT 1", "* ESEARCH UID COUNT 2", "A1 OK")
        )) assertThrows(ProtocolException::class.java) { UnreadCountPeriod.collect(r, null, true) }
        for (r in arrayOf(
            responses("A1 OK"), responses("* SEARCH 7", "A1 OK"),
            responses("* SEARCH 10 10", "A1 OK"), responses("* SEARCH 10", "A1 NO")
        )) assertThrows(ProtocolException::class.java) { UnreadCountPeriod.collect(r, 10L..15L, false) }
    }

    private fun responses(vararg values: String): Array<Response?> = Array(values.size) { IMAPResponse(values[it]) }
}
