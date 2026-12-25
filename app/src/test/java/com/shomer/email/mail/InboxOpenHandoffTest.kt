package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test
import com.shomer.email.ui.MessageListActivity

class InboxOpenHandoffTest {
    private val account = MailAccount("a", "", "a@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)
    private val head = InboxMetadataHead(7, 102, 4, 9)
    private val cache = InboxMetadataCache(7, 9, 4, listOf(102, 100, 81, 7))
    private val receipt = InboxOpenReceipt.create(account, head, true, cache, 50, listOf(102, 100), 100L)!!

    @Test fun acceptsVerifiedCurrentStatusWithMatchingCacheAndAcceptedMetadataDelta() {
        assertTrue(InboxMetadataWindow.canSkip(7, 102, 7, 103))
        assertNotNull(InboxOpenReceipt.create(account, head, true, cache, 50, emptyList(), 100))
        assertNotNull(InboxOpenReceipt.create(account, head, true, cache, 50, listOf(102, 100), 100))
        assertTrue(receipt.matches(account, "INBOX", 50, 100, cache))
    }

    @Test fun countOnlyMetadataFailureOrRejectedCacheNeverCreatesReceipt() {
        assertNull(InboxOpenReceipt.create(account, null, true, cache, 50, emptyList(), 100))
        assertNull(InboxOpenReceipt.create(account, head, false, cache, 50, listOf(102), 100))
        assertNull(InboxOpenReceipt.create(account, head, true, cache, 50, listOf(101), 100))
    }

    @Test fun missingRowsOldOrWrongHeadAndNewerObservationsReject() {
        assertFalse(head.coveredBy(cache.copy(validity = 8), 50, emptyList()))
        assertFalse(head.coveredBy(cache.copy(observation = 10), 50, emptyList()))
        assertFalse(head.coveredBy(cache.copy(rowCount = 3, newestUids = listOf(102, 100, 81)), 50, emptyList()))
        assertFalse(head.coveredBy(cache.copy(newestUids = listOf(100, 99, 81, 7)), 50, emptyList()))
        assertFalse(head.coveredBy(cache.copy(newestUids = listOf(103, 100, 81, 7)), 50, emptyList()))
        assertFalse(head.copy(total = 3).coveredBy(cache, 50, emptyList()))
        assertFalse(receipt.matches(account, "INBOX", 50, 100, cache.copy(newestUids = listOf(102, 99, 81, 7))))
    }

    @Test fun emptyMailboxRequiresKnownGenerationAndActuallyEmptyCache() {
        val empty = InboxMetadataHead(7, 0, 0, 9)
        val cleared = InboxMetadataCache(7, 9, 0, emptyList())
        assertTrue(empty.coveredBy(cleared, 50, emptyList()))
        assertFalse(empty.coveredBy(cache, 50, emptyList()))
        assertFalse(empty.coveredBy(cleared.copy(validity = 0), 50, emptyList()))
    }

    @Test fun matchesOnlyExactCurrentAccountInboxSizeGenerationAndFreshness() {
        assertFalse(receipt.matches(account.copy(id = "b"), "INBOX", 50, 101, cache))
        assertFalse(receipt.matches(account.copy(imapHost = "other.example.test"), "INBOX", 50, 101, cache))
        assertFalse(receipt.matches(account.copy(imapUsername = "different"), "INBOX", 50, 101, cache))
        assertFalse(receipt.matches(account.copy(password = "changed"), "INBOX", 50, 101, cache))
        assertFalse(receipt.matches(account, "Archive", 50, 101, cache))
        assertFalse(receipt.matches(account, "INBOX", 25, 101, cache))
        assertFalse(receipt.matches(account, "INBOX", 50, 99, cache))
        assertTrue(receipt.matches(account, "INBOX", 50, 100 + InboxOpenReceipt.FRESH_MS, cache))
        assertFalse(receipt.matches(account, "INBOX", 50, 101 + InboxOpenReceipt.FRESH_MS, cache))
        assertFalse(receipt.matches(account, "INBOX", 50, 101, cache.copy(observation = 10)))
    }

    @Test fun actualEntryAutoRefreshPolicySuppressesOnlyJustRefreshedOpen() {
        val now = 1_000_000L
        assertTrue(MessageListActivity.shouldAutoRefresh(5, 0, now))
        assertTrue(MessageListActivity.shouldAutoRefresh(-1, 0, now))
        assertFalse(MessageListActivity.shouldAutoRefresh(5, 0, now, justRefreshed = true))
        assertFalse(MessageListActivity.shouldAutoRefresh(-1, 0, now, justRefreshed = true))
        assertFalse(MessageListActivity.shouldAutoRefresh(0, 0, now))
        assertTrue(MessageListActivity.shouldAutoRefresh(5, 0, now)) // Later opens use default policy.
    }

    @Test fun exactInboxEntryDecisionIsOneShotAndNeverInheritedByNotificationOrRecreation() {
        val handoff = InboxOpenHandoff()
        assertNull(handoff.takeForEntry(null, true, false))
        val token = handoff.offer(receipt)
        assertNull(handoff.takeForEntry("not-the-token", true, false))
        assertSame(receipt, handoff.takeForEntry(token, true, false))
        assertNull(handoff.takeForEntry(token, true, false))
        val notified = handoff.offer(receipt)
        assertNull(handoff.takeForEntry(notified, true, true))
        assertNull(handoff.takeForEntry(notified, true, false))
        val recreated = handoff.offer(receipt)
        assertNull(handoff.takeForEntry(recreated, false, false))
        assertNull(handoff.takeForEntry(recreated, true, false))
        val stale = handoff.offer(receipt)
        assertNull(handoff.offer(null))
        assertNull(handoff.takeForEntry(stale, true, false))
    }
}
