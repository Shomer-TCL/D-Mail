package com.shomer.email.ui

import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class StructuredSearchDatesTest {
    @Test fun customDatesAreStrictAndEndDateIsInclusive() {
        assertNull(StructuredSearchDates.parse("2026-02-30"))
        assertNull(StructuredSearchDates.parse("2026-2-03"))
        val start = StructuredSearchDates.parse("2026-02-03")!!
        val end = StructuredSearchDates.dayAfter(start)
        assertEquals("2026-02-04", StructuredSearchDates.format(end))
        assertTrue(start < end)
    }

    @Test fun recentRangeUsesCalendarDaysAcrossDst() {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val start = StructuredSearchDates.parse("2026-03-08")!!
            val end = StructuredSearchDates.dayAfter(start)
            assertEquals(23 * 60 * 60 * 1000L, end - start)
            val recent = StructuredSearchDates.recent(7, start + 12 * 60 * 60 * 1000)
            assertEquals("2026-03-02", StructuredSearchDates.format(recent.first))
            assertEquals("2026-03-09", StructuredSearchDates.format(recent.second))
        } finally { TimeZone.setDefault(old) }
    }
}
