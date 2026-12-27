package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class AccountListRefreshGateTest {
    private val account = MailAccount("a", "A", "a@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)
    private val other = account.copy(id = "b", email = "b@example.test")
    private val a = AccountListRefreshGate.Scope(account, 0, null, "UTC", 50)
    private val b = a.copy(account = other)
    private val cache = AccountInboxUnreadSnapshot(7, 9, 4)

    private fun gate(vararg scopes: AccountListRefreshGate.Scope) = AccountListRefreshGate().apply {
        configure(scopes.toList(), 100L)
    }
    private fun success(gate: AccountListRefreshGate, scope: AccountListRefreshGate.Scope, started: Long = 100L,
                        finished: Long = 200L, unread: Int = 617) {
        val ticket = checkNotNull(gate.begin(scope, started))
        gate.finish(ticket, AccountListRefreshGate.Result(unread, cache, true), finished)
    }

    @Test fun successfulAccountsThrottleIndependentlyWhileFailedCountRetries() {
        val g = gate(a, b)
        success(g, a)
        val failed = checkNotNull(g.begin(b, 100))
        // Optional metadata can be valid even if server unread count failed.
        g.finish(failed, AccountListRefreshGate.Result(-1, cache, false), 200)
        g.configure(listOf(a, b), 201)
        assertNull("Returning Back makes no socket request for A", g.begin(a, 201))
        val retry = checkNotNull(g.begin(b, 201))
        assertNull("One in-flight request per account", g.begin(b, 202))
        g.finish(retry, null, 203)
        assertNotNull("Failure has no success timestamp", g.begin(b, 204))
        assertNull(g.begin(a, 60_199))
        assertNotNull("At 60 seconds the prior completed success expires", g.begin(a, 60_200))
    }

    @Test fun returningCacheIsTruthfulAfterLocalReadOrMetadataChangeWithoutNewRequest() {
        val g = gate(a)
        success(g, a)
        assertEquals(AccountListRefreshGate.Display(617, true), g.display(a, cache, 201))
        val read = cache.copy(observation = 10, unread = 3)
        assertEquals(AccountListRefreshGate.Display(3, false), g.display(a, read, 202))
        // Never infer 616 from a partial cache. Nor advertise stale 617.
        g.invalidateDisplay(a.account.id)
        assertEquals(AccountListRefreshGate.Display(4, false), g.display(a, cache, 203))
        assertNull("Local changes do not cause duplicate account-list networking", g.begin(a, 203))
    }

    @Test fun anUncachedBackgroundReadStillInvalidatesTheDisplayedRemoteCount() {
        val g = gate(a)
        success(g, a)
        val changed = cache.copy(markReadToken = 22, markReadVerified = 617)
        assertEquals(AccountListRefreshGate.Display(4, false), g.display(a, changed, 201))
        assertNull(g.begin(a, 201))
    }

    @Test fun configAgeCutoffZonePageSizeAndNewAccountInvalidateOnlyAffectedScope() {
        val changes = listOf(a.copy(account = account.copy(imapHost = "other.example.test")),
            a.copy(days = 30, cutoff = 1_000), a.copy(cutoff = 2_000),
            a.copy(zoneId = "America/New_York"), a.copy(pageSize = 100))
        for (changed in changes) {
            val g = gate(a, b)
            success(g, a)
            success(g, b)
            val newScope = a.copy(account = account.copy(id = "new"))
            g.configure(listOf(changed, b, newScope), 201)
            assertNotNull(g.begin(changed, 201))
            assertNull(g.begin(b, 201))
            assertNotNull(g.begin(newScope, 201))
            assertEquals(AccountListRefreshGate.Display(4, false), g.display(changed, cache, 201))
        }
    }

    @Test fun changedScopeWaitsForOldRequestAndNeverAcceptsItsLateResultEvenAfterReverting() {
        val g = gate(a)
        val old = checkNotNull(g.begin(a, 100))
        val changed = a.copy(days = 7, cutoff = 1_000)
        g.configure(listOf(changed), 110)
        assertNull("No overlapping socket for the old account", g.begin(changed, 110))
        g.configure(listOf(a), 120)
        g.finish(old, AccountListRefreshGate.Result(999, cache, true), 130)
        assertEquals(AccountListRefreshGate.Display(4, false), g.display(a, cache, 131))
        val next = checkNotNull(g.begin(a, 131))
        g.finish(old, AccountListRefreshGate.Result(888, cache, true), 132)
        assertNull("Duplicate obsolete completion cannot release the new ticket", g.begin(a, 133))
        g.finish(next, AccountListRefreshGate.Result(55, cache, true), 134)
        assertEquals(AccountListRefreshGate.Display(55, true), g.display(a, cache, 135))
    }

    private fun receipt(at: Long): InboxOpenReceipt {
        val head = InboxMetadataHead(7, 10, 1, 9)
        val state = InboxMetadataCache(7, 9, 1, listOf(10))
        return checkNotNull(InboxOpenReceipt.create(account, head, true, state, 50, listOf(10), at))
    }

    @Test fun metadataReceiptIsIndependentOfCountSuccessConsumedOnceAndNeverRenewed() {
        val g = gate(a)
        val first = checkNotNull(g.begin(a, 100))
        val captured = receipt(150)
        g.finish(first, AccountListRefreshGate.Result(-1, cache, false, captured), 200)
        assertEquals(captured, g.takeReceipt(a, 201))
        assertNull(g.takeReceipt(a, 202))
        val retry = checkNotNull(g.begin(a, 203))
        g.finish(retry, AccountListRefreshGate.Result(617, cache, true, receipt(250)), 260)
        g.configure(listOf(a), 20_251)
        assertNull("60s count lifetime cannot renew 20s receipt lifetime", g.takeReceipt(a, 20_251))
        assertNull(g.begin(a, 20_251))
    }

    @Test fun localMutationDuringSocketRequestKeepsThrottleButDropsStaleCountAndReceipt() {
        val g = gate(a)
        val pending = checkNotNull(g.begin(a, 100))
        g.invalidateDisplay(a.account.id)
        g.finish(pending, AccountListRefreshGate.Result(617, cache, true, receipt(150)), 200)
        assertEquals(AccountListRefreshGate.Display(4, false), g.display(a, cache, 201))
        assertNull(g.takeReceipt(a, 201))
        assertNull(g.begin(a, 201))
    }

    @Test fun removalAndMonotonicRollbackCannotResurrectFreshness() {
        val g = gate(a)
        success(g, a)
        g.configure(emptyList(), 201)
        g.configure(listOf(a), 202)
        success(g, a, started = 202, finished = 300)
        assertEquals(AccountListRefreshGate.Display(617, true), g.display(a, cache, 301))
        g.configure(listOf(a), 100)
        assertEquals(AccountListRefreshGate.Display(4, false), g.display(a, cache, 100))
        assertNotNull(g.begin(a, 100))
    }
}
