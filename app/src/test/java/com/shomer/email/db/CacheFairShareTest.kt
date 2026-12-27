package com.shomer.email.db

import org.junit.Assert.*
import org.junit.Test

class CacheFairShareTest {
    @Test fun smallAccountsKeepEverythingAndSpareQuotaIsRedistributed() {
        assertEquals(mapOf("a" to 12, "b" to 1194, "c" to 1194),
            CacheFairShare.retain(mapOf("c" to 2400, "a" to 12, "b" to 2400), 2400))
        assertEquals(mapOf("a" to 1, "b" to 1, "c" to 94),
            CacheFairShare.retain(mapOf("a" to 1, "b" to 1, "c" to 500), 96))
        assertEquals(mapOf("a" to 1, "b" to 0), CacheFairShare.retain(mapOf("b" to 0, "a" to 1), 96))
    }

    @Test fun deterministicRemainderAndPreferredAccount() {
        val counts = linkedMapOf("z" to 100, "a" to 100, "m" to 100)
        assertEquals(mapOf("a" to 33, "m" to 32, "z" to 32), CacheFairShare.retain(counts, 97))
        assertEquals(mapOf("a" to 32, "m" to 32, "z" to 33), CacheFairShare.retain(counts, 97, "z"))
        assertEquals(CacheFairShare.retain(counts, 97), CacheFairShare.retain(counts.toList().reversed().toMap(), 97))
        assertEquals(mapOf("a" to 1, "b" to 5, "c" to 4),
            CacheFairShare.retain(mapOf("a" to 1, "b" to 100, "c" to 100), 10, "a"))
    }

    @Test fun moreAccountsThanBodyCapProtectsPreferredAndNeverExceedsCap() {
        val counts = (0 until 256).associate { "account-%03d".format(java.util.Locale.ROOT, it) to 20 }
        val quotas = CacheFairShare.retain(counts, 96, "account-255")
        assertEquals(96, quotas.values.sum())
        assertEquals(1, quotas.getValue("account-255"))
        assertEquals(1, quotas.getValue("account-094"))
        assertEquals(0, quotas.getValue("account-095"))
        assertTrue(quotas.values.all { it in 0..1 })
        assertEquals(1, CacheFairShare.retain(counts, 1, "account-255").getValue("account-255"))
    }

    @Test fun extremeCountsDoNotOverflowAndQuotasRemainBounded() {
        val counts = mapOf("a" to Int.MAX_VALUE, "b" to Int.MAX_VALUE, "c" to 1)
        val quota = CacheFairShare.retain(counts, Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE.toLong(), quota.values.sumOf { it.toLong() })
        assertEquals(1, quota.getValue("c"))
        assertEquals(1073741823, quota.getValue("a"))
        assertEquals(1073741823, quota.getValue("b"))
        assertEquals(mapOf("a" to 0, "b" to 0, "c" to 0), CacheFairShare.retain(counts, 0))
        assertEquals(emptyMap<String, Int>(), CacheFairShare.retain(emptyMap(), 96))
    }

    @Test fun invalidCountsAndBudgetsRejected() {
        assertThrows(IllegalArgumentException::class.java) { CacheFairShare.retain(mapOf("a" to -1), 96) }
        assertThrows(IllegalArgumentException::class.java) { CacheFairShare.retain(emptyMap(), -1) }
    }
}
