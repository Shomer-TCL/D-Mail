package com.shomer.email.ui

import org.junit.Assert.*
import org.junit.Test

class MailboxSearchStateTest {
    @Test fun returnAnchorNeverRestoresUnknownOrReusedUidGeneration() {
        val anchor = MailboxSearchReturn(31L, 180, 9L, "6")
        assertTrue(anchor.matches(31L))
        assertFalse(anchor.matches(32L))
        assertFalse(anchor.matches(0L))
        assertFalse(anchor.copy(validity = 0L).matches(0L))
    }

    @Test fun newMailboxGenerationNeverTurnsAnOldResultIntoSuccess() {
        val result = MailboxSearchResult(11, partial = true, capped = true)
        assertEquals(MailboxSearchSummary.STALE, result.summary(12, cachedHasMore = true))
        assertEquals(MailboxSearchSummary.STALE, result.copy(validity = 0).summary(0, cachedHasMore = false))
    }

    @Test fun honestPartialAndCappedStatesSurviveCacheRefresh() {
        val result = MailboxSearchResult(11, partial = false, capped = false)
        assertEquals(MailboxSearchSummary.PARTIAL, result.copy(partial = true).summary(11, cachedHasMore = true))
        assertEquals(MailboxSearchSummary.CAPPED, result.copy(capped = true).summary(11, cachedHasMore = false))
        assertEquals(MailboxSearchSummary.CAPPED, result.summary(11, cachedHasMore = true))
        assertEquals(MailboxSearchSummary.COMPLETE, result.summary(11, cachedHasMore = false))
    }
}
