package com.shomer.email

import androidx.appcompat.app.AlertDialog
import com.shomer.email.db.MailDb
import com.shomer.email.db.UnreadSummaryScope
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.MessageListActivity
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Real Accounts Activity + real application-owned engine + real SQLite; only IMAP is synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class AccountRefreshNavigationTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val slow = MailAccount("slow", "Slow account", "slow@example.test", "unused",
        "127.0.0.1", 993, true, "127.0.0.1", 465, true)
    private val healthy = MailAccount("healthy", "Healthy account", "healthy@example.test", "unused",
        "127.0.0.1", 993, true, "127.0.0.1", 465, true)

    private fun prepare(vararg accounts: MailAccount) {
        SoftKeys.setMode(ctx, "off")
        Settings.setUnreadCountDays(ctx, 0)
        Settings.setAutoRefreshMinutes(ctx, -1)
        syncFixtureIo { accounts.forEach { AccountStore.save(ctx, it) } }
    }

    private fun seedServerCount(fixture: AccountSyncUiFixture, account: MailAccount, amount: Int): UnreadSummaryScope =
        syncFixtureIo {
            val snap = fixture.engine.loadAccounts()
            val scope = snap.rows.single { it.account.id == account.id }.scope
            val db = MailDb.get(ctx)
            val stamp = ImapService.observationBarrier()
            val envelopes = (1L..3L).map { uid ->
                ImapService.Envelope(uid, "Fixture", "sender@example.test", "Fixture $uid",
                    fixture.wall.get(), false, false, false, uidValidity = 7,
                    mailboxObservation = stamp)
            }
            assertTrue(db.cachePage(account.id, "INBOX", ImapService.Page(envelopes, 3, null, 7, stamp)))
            val ticket = checkNotNull(db.beginUnreadSummary(scope))
            assertTrue(db.commitUnreadSummary(ticket, amount,
                fixture.wall.get() - MailSyncEngine.COUNT_FRESH_MS - 1, 7L))
            val summary = db.readUnreadSummary(scope)
            assertEquals(amount, summary.serverCount)
            assertEquals("Only three unread messages are actually cached", 3, summary.localCachedCount)
            scope
        }

    private fun liveLabel(a: AccountsActivity, count: Int) =
        a.resources.getQuantityString(R.plurals.unread_count, count, count)
    private fun checking(a: AccountsActivity, count: Int) =
        a.getString(R.string.unread_count_checking, liveLabel(a, count))
    private fun failed(a: AccountsActivity, count: Int) =
        a.getString(R.string.unread_count_offline, liveLabel(a, count))

    private fun waitFor(a: AccountsActivity, why: String, condition: () -> Boolean) =
        awaitSyncUi(why, { accountUiState(a) }, condition)

    private fun open(fixture: AccountSyncUiFixture) =
        Robolectric.buildActivity(AccountsActivity::class.java).also { controller ->
            controller.get().syncEngineOverride = fixture.engine
            controller.setup()
            // This test covers actual labels, focus/click target and lifecycle, not the
            // duration of RecyclerView's change animation on Robolectric's paused looper.
            accountList(controller.get()).itemAnimator = null
        }

    private fun enterAccount(a: AccountsActivity, target: MailAccount) {
        val row = checkNotNull(accountRow(a, target.email))
        while (shadowOf(a).nextStartedActivity != null) Unit
        assertTrue(row.performClick())
        val started = checkNotNull(shadowOf(a).nextStartedActivity)
        assertEquals(MessageListActivity::class.java.name, started.component?.className)
        assertEquals(target.id, started.getStringExtra(MessageListActivity.EXTRA_ACCOUNT_ID))
    }

    private fun manualRefresh(a: AccountsActivity, target: MailAccount) {
        val row = checkNotNull(accountRow(a, target.email))
        assertTrue(row.performLongClick())
        val menu = ShadowDialog.getLatestDialog() as AlertDialog
        val list = checkNotNull(menu.listView)
        val refresh = a.getString(R.string.list_refresh)
        val position = (0 until list.adapter.count).single { list.adapter.getItem(it).toString() == refresh }
        assertTrue(list.performItemClick(list.adapter.getView(position, null, list),
            position, list.adapter.getItemId(position)))
    }

    @Test fun slowAccountDoesNotStallHealthyAndBackVisitsRetainWholeCountsWithoutNewFetches() {
        prepare(slow, healthy)
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val fixture = AccountSyncUiFixture(ctx) { account, _, _ ->
            calls.computeIfAbsent(account.id) { AtomicInteger() }.incrementAndGet()
            if (account.id == slow.id) {
                blocked.countDown()
                check(unblock.await(20, TimeUnit.SECONDS))
                ImapService.InboxUnreadTotal(616, 7L)
            } else {
                assertEquals(healthy.id, account.id)
                ImapService.InboxUnreadTotal(42, 7L)
            }
        }
        var first: org.robolectric.android.controller.ActivityController<AccountsActivity>? = null
        var second: org.robolectric.android.controller.ActivityController<AccountsActivity>? = null
        try {
            seedServerCount(fixture, slow, 617)
            val initial = open(fixture)
            first = initial
            val a = initial.get()
            waitFor(a, "Slow count must show its old whole count while healthy account independently finishes") {
                blocked.count == 0L && accountLabel(a, slow.email) == checking(a, 617) &&
                    accountLabel(a, healthy.email) == liveLabel(a, 42)
            }
            assertEquals("617 ~", accountVisibleCount(a, slow.email))
            assertEquals("42", accountVisibleCount(a, healthy.email))
            assertEquals("Healthy account must have exactly one initial transport call before Back visits; calls=$calls", 1, calls[healthy.id]?.get())
            repeat(3) {
                enterAccount(a, healthy)
                initial.pause().resume() // actual Accounts lifecycle after returning from its destination
                waitFor(a, "Back visit must preserve verified healthy count while slow account is in-flight") {
                    accountLabel(a, healthy.email) == liveLabel(a, 42) &&
                        accountLabel(a, slow.email) == checking(a, 617)
                }
            }
            initial.pause().stop().destroy()
            first = null
            // Fresh Activity instance shares the same application engine/ongoing useful I/O.
            val reopened = open(fixture)
            second = reopened
            val b = reopened.get()
            waitFor(b, "New account-list instance must immediately retain the two independent count states") {
                accountLabel(b, healthy.email) == liveLabel(b, 42) &&
                    accountLabel(b, slow.email) == checking(b, 617)
            }
            unblock.countDown()
            waitFor(b, "Original slow request must finish after navigation, without another healthy fetch") {
                accountLabel(b, slow.email) == liveLabel(b, 616) &&
                    accountLabel(b, healthy.email) == liveLabel(b, 42) &&
                    fixture.engine.cachedAccounts()?.rows?.all { !it.checking } == true
            }
            assertEquals("One useful slow count, even across navigation", 1, calls[slow.id]?.get())
            assertEquals("Fresh healthy account was not fetched again on repeated Back", 1, calls[healthy.id]?.get())
            val snapshot = checkNotNull(fixture.engine.cachedAccounts())
            assertEquals(3, snapshot.rows.single { it.account.id == slow.id }.summary.localCachedCount)
            assertEquals(616, snapshot.rows.single { it.account.id == slow.id }.summary.serverCount)
        } finally {
            unblock.countDown()
            second?.pause()?.stop()?.destroy()
            first?.pause()?.stop()?.destroy()
            fixture.close()
        }
    }

    @Test fun failureKeepsWholeServerCountAndExplicitRefreshBypassesBackoffAndFreshness() {
        prepare(slow)
        val calls = AtomicInteger()
        AccountSyncUiFixture(ctx) { account, _, _ ->
            assertEquals(slow.id, account.id)
            when (calls.incrementAndGet()) {
                1 -> throw IOException("Synthetic offline")
                2 -> ImapService.InboxUnreadTotal(620, 7L)
                3 -> ImapService.InboxUnreadTotal(621, 7L)
                else -> error("Unapproved repeat fetch")
            }
        }.use { fixture ->
            val scope = seedServerCount(fixture, slow, 617)
            val controller = open(fixture)
            try {
                val a = controller.get()
                waitFor(a, "Offline failure must retain last verified 617, not three locally cached messages") {
                    calls.get() == 1 && accountLabel(a, slow.email) == failed(a, 617)
                }
                assertEquals("617 ~", accountVisibleCount(a, slow.email))
                assertEquals(617, syncFixtureIo { MailDb.get(ctx).readUnreadSummary(scope).serverCount })
                controller.pause().resume()
                waitFor(a, "Back during unchanged backoff must still show prior count") {
                    accountLabel(a, slow.email) == failed(a, 617)
                }
                manualRefresh(a, slow)
                waitFor(a, "Explicit Refresh must bypass failure backoff and get 620") {
                    calls.get() == 2 && accountLabel(a, slow.email) == liveLabel(a, 620)
                }
                // Wall and elapsed clocks are still unchanged, so this count is fresh.
                manualRefresh(a, slow)
                waitFor(a, "Explicit Refresh must also bypass the fresh-count TTL") {
                    calls.get() == 3 && accountLabel(a, slow.email) == liveLabel(a, 621)
                }
                val saved = syncFixtureIo { MailDb.get(ctx).readUnreadSummary(scope) }
                assertEquals(621, saved.serverCount)
                assertEquals(3, saved.localCachedCount)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun staleGenerationResponseCannotReplaceVerifiedCountAndNextManualRefreshCommitsNewGeneration() {
        prepare(slow)
        val calls = AtomicInteger()
        val oldStarted = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val fixture = AccountSyncUiFixture(ctx) { _, _, _ ->
            when (calls.incrementAndGet()) {
                1 -> {
                    oldStarted.countDown()
                    check(oldRelease.await(20, TimeUnit.SECONDS))
                    ImapService.InboxUnreadTotal(999, 7L)
                }
                2 -> ImapService.InboxUnreadTotal(618, 8L)
                else -> error("Unapproved repeat fetch")
            }
        }
        var controller: org.robolectric.android.controller.ActivityController<AccountsActivity>? = null
        try {
            val scope = seedServerCount(fixture, slow, 617)
            val visit = open(fixture)
            controller = visit
            val a = visit.get()
            waitFor(a, "Old count must be checking through the actual engine") {
                oldStarted.count == 0L && accountLabel(a, slow.email) == checking(a, 617)
            }
            syncFixtureIo {
                assertTrue(MailDb.get(ctx).observeMailbox(slow.id, "INBOX", 8, ImapService.observationBarrier()))
            }
            oldRelease.countDown()
            waitFor(a, "Old generation 999 must be refused, leaving 617 with failed status") {
                accountLabel(a, slow.email) == failed(a, 617) && fixture.engine.cachedAccounts()?.rows?.single()?.failed == true
            }
            assertEquals(617, syncFixtureIo { MailDb.get(ctx).readUnreadSummary(scope).serverCount })
            assertEquals(1, calls.get())
            manualRefresh(a, slow)
            waitFor(a, "Manual refresh on generation 8 must commit the new 618 count") {
                calls.get() == 2 && accountLabel(a, slow.email) == liveLabel(a, 618)
            }
            val summary = syncFixtureIo { MailDb.get(ctx).readUnreadSummary(scope) }
            assertEquals(618, summary.serverCount)
            assertEquals(8L, summary.serverUidValidity)
        } finally {
            oldRelease.countDown()
            controller?.pause()?.stop()?.destroy()
            fixture.close()
        }
    }

    @Test fun editedAccountRevisionCannotPublishOldCountAndNewWorkWaitsForActualOldSocket() {
        prepare(slow)
        val calls = AtomicInteger()
        val oldStarted = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val fixture = AccountSyncUiFixture(ctx) { account, _, _ ->
            when (calls.incrementAndGet()) {
                1 -> {
                    assertEquals(slow.password, account.password) // wholly synthetic account only
                    oldStarted.countDown()
                    check(oldRelease.await(20, TimeUnit.SECONDS))
                    ImapService.InboxUnreadTotal(999, 7L)
                }
                2 -> {
                    assertEquals("fixture-new-password", account.password)
                    ImapService.InboxUnreadTotal(56, 7L)
                }
                else -> error("Unapproved repeat fetch")
            }
        }
        var controller: org.robolectric.android.controller.ActivityController<AccountsActivity>? = null
        try {
            val oldScope = seedServerCount(fixture, slow, 617)
            val visit = open(fixture)
            controller = visit
            val a = visit.get()
            waitFor(a, "Old configuration count must reach its gated worker") {
                oldStarted.count == 0L && accountLabel(a, slow.email) == checking(a, 617)
            }
            syncFixtureIo { AccountStore.save(ctx, slow.copy(password = "fixture-new-password")) }
            waitFor(a, "Authoritative account edit must retire old revision and queue new exact count without opening another socket") {
                val row = fixture.engine.cachedAccounts()?.rows?.singleOrNull()
                row != null && row.scope.configurationRevision != oldScope.configurationRevision &&
                    row.scope.mailboxRevision == oldScope.mailboxRevision && row.summary.serverCount == null &&
                    row.summary.localCachedCount == 3 && accountLabel(a, slow.email) == checking(a, 3) &&
                    fixture.coordinator.busy.value.items.any { it.identity.revision == oldScope.configurationRevision && it.draining } &&
                    fixture.coordinator.busy.value.items.any { it.identity.revision == row.scope.configurationRevision && !it.running }
            }
            assertEquals("Same account must not start a second socket before the old one actually unwinds", 1, calls.get())
            assertFalse(accountLabel(a, slow.email)?.contains("617") == true)
            oldRelease.countDown()
            waitFor(a, "New revision must get 56, never accept late old configuration's 999") {
                calls.get() == 2 && accountLabel(a, slow.email) == liveLabel(a, 56)
            }
            val newScope = checkNotNull(fixture.engine.cachedAccounts()).rows.single().scope
            assertNull(syncFixtureIo { MailDb.get(ctx).readUnreadSummary(oldScope).serverCount })
            assertEquals(56, syncFixtureIo { MailDb.get(ctx).readUnreadSummary(newScope).serverCount })
        } finally {
            oldRelease.countDown()
            controller?.pause()?.stop()?.destroy()
            fixture.close()
        }
    }


    @Test fun automaticRetryWaitsForCooldownThenNextVisitRefreshesWithoutManualAction() {
        prepare(slow)
        val calls = AtomicInteger()
        AccountSyncUiFixture(ctx) { _, _, _ ->
            when (calls.incrementAndGet()) {
                1 -> throw IOException("Synthetic offline")
                2 -> ImapService.InboxUnreadTotal(42, 7L)
                else -> error("Automatic retry was not bounded")
            }
        }.use { fixture ->
            val controller = open(fixture)
            try {
                val a = controller.get()
                val unknownOffline = a.getString(R.string.unread_count_offline,
                    a.getString(R.string.unread_count_unknown))
                waitFor(a, "Initial count failure without a proved mailbox must display unknown, not a false zero") {
                    calls.get() == 1 && accountLabel(a, slow.email) == unknownOffline
                }
                assertEquals(a.getString(R.string.mailbox_count_unavailable), accountVisibleCount(a, slow.email))
                assertNull(fixture.engine.cachedAccounts()?.rows?.single()?.summary?.serverCount)
                assertNull(fixture.engine.cachedAccounts()?.rows?.single()?.summary?.localCachedCount)
                controller.pause().resume()
                waitFor(a, "Back before the deadline must retain the failed unknown display") {
                    accountLabel(a, slow.email) == unknownOffline
                }
                assertEquals(1, calls.get())
                fixture.elapsed.addAndGet(15_001L)
                controller.pause().resume()
                awaitSyncUi("Automatic retry after elapsed cooldown must update the visible count",
                    { accountUiState(a) + "; transportCalls=" + calls.get() +
                        "; checking=" + fixture.engine.cachedAccounts()?.rows?.singleOrNull()?.checking +
                        "; failed=" + fixture.engine.cachedAccounts()?.rows?.singleOrNull()?.failed }) {
                    calls.get() == 2 && accountLabel(a, slow.email) == liveLabel(a, 42)
                }
                assertEquals(2, calls.get())
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun touchAndKeypadBarsDoNotDuplicateControlsAndFocusStaysOnAccount() {
        prepare(slow, healthy)
        AccountSyncUiFixture(ctx) { account, _, _ -> ImapService.InboxUnreadTotal(
            if (account.id == slow.id) 617 else 42, 7L) }.use { fixture ->
            val controller = open(fixture)
            try {
                val a = controller.get()
                waitFor(a, "Both visible compact account counts") {
                    accountVisibleCount(a, slow.email) == "617" && accountVisibleCount(a, healthy.email) == "42"
                }
                // This fixture begins in Android touch mode. Enter keypad focus
                // explicitly (as the native D-pad does) before asserting ownership.
                controller.windowFocusChanged(true)
                layoutFlip(a)
                val row = checkNotNull(accountRow(a, healthy.email))
                assertTrue("Enter keypad focus on the exact healthy account", row.requestFocusFromTouch())
                assertFalse("Keypad mode established", row.isInTouchMode)
                assertTrue("Healthy account actually owns focus", row.hasFocus())
                assertEquals(android.view.View.VISIBLE, a.findViewById<android.view.View>(R.id.accountTouchBar).visibility)
                SoftKeys.setCustomCodes(ctx, android.view.KeyEvent.KEYCODE_SOFT_LEFT, android.view.KeyEvent.KEYCODE_SOFT_RIGHT)
                SoftKeys.setMode(ctx, "custom")
                controller.pause().resume()
                layoutFlip(a)
                assertEquals(android.view.View.GONE, a.findViewById<android.view.View>(R.id.accountTouchBar).visibility)
                assertEquals(android.view.View.VISIBLE, a.findViewById<android.view.View>(R.id.softkeyBar).visibility)
                assertEquals(a.getString(R.string.list_soft_menu), a.findViewById<android.widget.TextView>(R.id.softLeftLabel).text.toString())
                waitFor(a, "Bar change preserves existing healthy account focus") {
                    accountRow(a, healthy.email)?.hasFocus() == true
                }
                assertTrue(checkNotNull(accountRow(a, healthy.email)).hasFocus())
                SoftKeys.setMode(ctx, "off")
                controller.pause().resume()
                assertEquals(android.view.View.VISIBLE, a.findViewById<android.view.View>(R.id.accountTouchBar).visibility)
            } finally { SoftKeys.setMode(ctx, "off"); controller.pause().stop().destroy() }
        }
    }
}
