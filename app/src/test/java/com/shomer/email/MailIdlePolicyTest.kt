package com.shomer.email

import com.shomer.email.notify.MailIdleHints
import com.shomer.email.notify.MailIdleLeases
import com.shomer.email.notify.MailIdlePolicy
import org.junit.Assert.*
import org.junit.Test

class MailIdlePolicyTest {
    @Test fun pushIsOptInAndBothNotificationSurfacesMustBeAllowed() {
        for (mode in listOf("polling", "unknown", "")) {
            assertFalse(MailIdlePolicy.pushPermitted(mode, true, true))
        }
        assertFalse(MailIdlePolicy.pushPermitted("push", false, true))
        assertFalse(MailIdlePolicy.pushPermitted("push", true, false))
        assertTrue(MailIdlePolicy.pushPermitted("push", true, true))
    }

    @Test fun slotsBoundOnlyEligibleAccountsAndLeaveTheRestForPolling() {
        assertEquals(listOf(2, 4, 6, 8), MailIdlePolicy.eligibleAccounts((1..20).toList()) { it % 2 == 0 })
        assertTrue(MailIdlePolicy.eligibleAccounts(listOf(1, 3)) { it % 2 == 0 }.isEmpty())
        assertTrue(MailIdlePolicy.RENEW_MS < 29 * 60_000L)
        assertTrue(MailIdlePolicy.UNSUPPORTED_MS > MailIdlePolicy.RENEW_MS)
    }

    @Test fun reconnectBackoffIsBoundedAndFreshChecksAreNotRepeated() {
        assertEquals(30_000L, MailIdlePolicy.retryDelay(0))
        assertEquals(60_000L, MailIdlePolicy.retryDelay(1))
        assertEquals(120_000L, MailIdlePolicy.retryDelay(2))
        assertEquals(900_000L, MailIdlePolicy.retryDelay(99))
        assertTrue(MailIdlePolicy.stale(0, 1000, 600))
        assertFalse(MailIdlePolicy.stale(1000, 1599, 600))
        assertTrue(MailIdlePolicy.stale(1000, 1600, 600))
        assertTrue(MailIdlePolicy.stale(1600, 1000, 600)) // wall clock moved backwards
    }

    @Test fun oldWorkerCannotConsumeNewOrAnotherAccountsSignalAndExpiredHintsFallBackToPolling() {
        val hints = MailIdleHints()
        val first = hints.signal("one", 100)
        val second = hints.signal("two", 101)
        val newer = hints.signal("one", 102)
        hints.complete("one", first)
        assertEquals(newer, hints.pending("one", 103))
        assertEquals(second, hints.pending("two", 103))
        hints.complete("one", newer)
        assertNull(hints.pending("one", 104))
        assertNull(hints.pending("two", 101 + MailIdlePolicy.SIGNAL_TTL_MS))
        val beforeStop = hints.signal("one", 200)
        hints.clear("one")
        val restarted = hints.signal("one", 201)
        hints.complete("one", beforeStop)
        assertEquals(restarted, hints.pending("one", 202))
    }
    @Test fun rapidServiceRestartCannotOverlapOldAccountOrReleaseNewLease() {
        val leases = MailIdleLeases()
        val old = Any()
        val fresh = Any()
        assertTrue(leases.claim("one", old))
        assertFalse(leases.claim("one", fresh))
        for (id in listOf("two", "three", "four")) assertTrue(leases.claim(id, Any()))
        assertFalse(leases.claim("five", fresh))
        leases.release("one", fresh)
        assertFalse(leases.claim("one", fresh))
        leases.release("one", old)
        assertTrue(leases.claim("one", fresh))
        leases.release("one", old)
        assertFalse(leases.claim("one", Any()))
    }
}
