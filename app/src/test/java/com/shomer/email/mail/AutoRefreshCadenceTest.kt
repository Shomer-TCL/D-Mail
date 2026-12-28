package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class AutoRefreshCadenceTest {
    @Test fun deadlinesDependOnSuccessfulObservationNotScreenVisits() {
        assertNull(AutoRefreshCadence.interval(0))
        assertNull(AutoRefreshCadence.interval(-1))
        assertNull(AutoRefreshCadence.interval(2))
        val minute = AutoRefreshCadence.interval(1)!!
        assertTrue(AutoRefreshCadence.due(null, 100_000L, minute))
        assertFalse(AutoRefreshCadence.due(100_000L, 159_999L, minute))
        assertTrue(AutoRefreshCadence.due(100_000L, 160_000L, minute))
        assertTrue(AutoRefreshCadence.due(100_000L, 99_999L, minute))
        assertEquals(15L, AutoRefreshCadence.backgroundMinutes(1))
        assertEquals(15L, AutoRefreshCadence.backgroundMinutes(5))
        assertEquals(60L, AutoRefreshCadence.backgroundMinutes(60))
        assertNull(AutoRefreshCadence.backgroundMinutes(-1))
    }
}
