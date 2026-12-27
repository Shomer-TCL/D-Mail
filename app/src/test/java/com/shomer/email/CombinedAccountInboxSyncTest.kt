package com.shomer.email

import android.content.Intent
import android.net.Uri
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.notify.MailCheckStatus
import com.shomer.email.notify.PendingMailNotice
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.MessageAdapter
import com.shomer.email.ui.MessageListActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Exact production Accounts -> Inbox action path on 240x320, same real MailSyncEngine
 * and SQLite. The synthetic provider exposes a consistent mailbox and separately
 * records every combined/standalone transport call; never opens a real socket.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class CombinedAccountInboxSyncTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val account = MailAccount("combined-inbox", "Combined fixture", "combined@example.test", "unused",
        "127.0.0.1", 993, true, "127.0.0.1", 465, true)
    private val validity = 77L
    private val size = 50

    private data class Mailbox(val latest: Int, val unread: Set<Long>,
                               val malformed: Boolean = false, val offline: Boolean = false) {
        init { require(latest >= 0 && unread.all { it in 1..latest.toLong() }) }
    }

    private inner class Provider(initial: Mailbox, val blockFirst: Boolean = false) {
        val mailbox = AtomicReference(initial)
        val overviews = AtomicInteger()
        val separatePages = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(if (blockFirst) 1 else 0)
        fun fixture(): AccountSyncUiFixture = AccountSyncUiFixture(ctx,
            overviewHandler = { a, cutoff, _, requestedSize ->
                assertEquals(account.id, a.id)
                assertNull(cutoff)
                assertEquals(size, requestedSize)
                val snapshot = mailbox.get()
                if (overviews.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(20, TimeUnit.SECONDS)) { "Synthetic provider gate timed out" }
                }
                if (snapshot.offline) throw IOException("Synthetic disconnected provider")
                ImapService.InboxOverview(ImapService.InboxUnreadTotal(snapshot.unread.size, validity),
                    page(snapshot, requestedSize))
            },
            pageHandler = { a, folder, before, requestedSize, _ ->
                separatePages.incrementAndGet()
                assertEquals(account.id, a.id)
                assertEquals("INBOX", folder)
                assertNull(before)
                assertEquals(size, requestedSize)
                val snapshot = mailbox.get()
                if (snapshot.offline) throw IOException("Synthetic disconnected provider")
                page(snapshot, requestedSize)
            },
            unreadHandler = { _, _, _ -> error("Legacy count-only transport must not run") })

        private fun page(snapshot: Mailbox, count: Int): ImapService.Page {
            val stamp = ImapService.observationBarrier()
            val first = maxOf(1, snapshot.latest - count + 1)
            val ids = if (snapshot.latest == 0) emptyList() else (snapshot.latest downTo first).map(Int::toLong)
            return ImapService.Page(ids.map { uid ->
                envelope(uid, uid !in snapshot.unread, stamp)
            }, snapshot.latest, first.toLong().takeIf { snapshot.latest > count },
                validity, stamp, verifiedRange = if (snapshot.latest == 0) null else first.toLong()..snapshot.latest.toLong(),
                searchIncomplete = snapshot.malformed)
        }

        fun diagnostics() = "combined=${overviews.get()}, separate=${separatePages.get()}"
    }

    private fun envelope(uid: Long, seen: Boolean, stamp: Long) =
        ImapService.Envelope(uid, "Fixture sender", "sender@example.test", "Fixture message $uid", uid,
            seen, false, false, messageId = "<fixture-$uid@example.test>", uidValidity = validity,
            mailboxObservation = stamp)

    private fun prepare(fixture: AccountSyncUiFixture) {
        SoftKeys.setMode(ctx, "off")
        Settings.setUnreadCountDays(ctx, 0)
        Settings.setPageSize(ctx, size)
        Settings.setAutoRefreshMinutes(ctx, -1)
        Settings.setPrefetchBodies(ctx, 0)
        Settings.setThreaded(ctx, false)
        Settings.setLastRefresh(ctx, account.id, "INBOX")
        shadowOf(ctx.getSystemService(android.net.ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        syncFixtureIo {
            AccountStore.save(ctx, account)
            checkNotNull(fixture.engine.prepareEntry(account.id))
            val stamp = ImapService.observationBarrier()
            assertTrue(MailDb.get(ctx).cachePage(account.id, "INBOX",
                ImapService.Page(listOf(envelope(2L, true, stamp), envelope(1L, true, stamp)),
                    2, null, validity, stamp, verifiedRange = 1L..2L)))
        }
    }

    private fun openAccounts(fixture: AccountSyncUiFixture): ActivityController<AccountsActivity> {
        val controller = Robolectric.buildActivity(AccountsActivity::class.java)
        controller.get().syncEngineOverride = fixture.engine
        controller.setup()
        accountList(controller.get()).itemAnimator = null
        awaitSyncUi("Actual account row did not bind", { accountUiState(controller.get()) }) {
            accountRow(controller.get(), account.email) != null
        }
        return controller
    }

    private fun openInbox(fixture: AccountSyncUiFixture, intent: Intent): ActivityController<MessageListActivity> {
        val controller = Robolectric.buildActivity(MessageListActivity::class.java, intent)
        controller.get().syncEngineOverride = fixture.engine
        controller.setup()
        awaitInboxBound(controller.get(), "Actual Inbox did not bind its prepared route")
        controller.get().findViewById<RecyclerView>(R.id.messageList).itemAnimator = null
        return controller
    }

    private fun enterInbox(fixture: AccountSyncUiFixture, accounts: ActivityController<AccountsActivity>):
        ActivityController<MessageListActivity> {
        val screen = accounts.get()
        while (shadowOf(screen).nextStartedActivity != null) Unit
        assertTrue(checkNotNull(accountRow(screen, account.email)).performClick())
        val intent = checkNotNull(shadowOf(screen).nextStartedActivity)
        assertEquals(MessageListActivity::class.java.name, intent.component?.className)
        assertEquals(account.id, intent.getStringExtra(MessageListActivity.EXTRA_ACCOUNT_ID))
        assertTrue(intent.getBooleanExtra(MessageListActivity.EXTRA_OPENED_FROM_ACCOUNTS, false))
        accounts.pause()
        return openInbox(fixture, intent)
    }

    private fun closeAccounts(controller: ActivityController<AccountsActivity>) {
        if (controller.get().lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) controller.pause()
        controller.stop().destroy()
    }

    private fun label(activity: AccountsActivity, count: Int) =
        activity.resources.getQuantityString(R.plurals.unread_count, count, count)

    private fun awaitCount(fixture: AccountSyncUiFixture, activity: AccountsActivity, count: Int, provider: Provider) {
        awaitSyncUi("Expected exact verified count $count", { accountUiState(activity) + "; " + provider.diagnostics() }) {
            val row = fixture.engine.cachedAccounts()?.rows?.singleOrNull()
            accountLabel(activity, account.email) == label(activity, count) &&
                row != null && row.summary.serverCount == count && !row.checking && !row.failed
        }
    }

    private fun adapter(activity: MessageListActivity) =
        activity.findViewById<RecyclerView>(R.id.messageList).adapter as MessageAdapter

    /** Await the actual silent-entry refresh flag only to make in-flight test
     * ordering deterministic. Functional assertions use visible rows and transport calls. */
    private fun inboxLoading(activity: MessageListActivity): Boolean =
        MessageListActivity::class.java.getDeclaredField("loading").apply { isAccessible = true }.getBoolean(activity)

    private fun awaitRows(fixture: AccountSyncUiFixture, activity: MessageListActivity,
                          latest: Int, provider: Provider, awaitRefresh: Boolean = true) {
        awaitSyncUi("Expected exact recent rows through UID $latest",
            { "uids=${adapter(activity).uidList().toList()}, loading=${inboxLoading(activity)}, ${provider.diagnostics()}" }) {
            val a = adapter(activity)
            a.itemCount == latest && a.keyAt(0)?.uid == latest.toLong() &&
                (!awaitRefresh || (!inboxLoading(activity) && fixture.coordinator.busy.value.items.isEmpty()))
        }
    }

    private fun assertVisibleNewMessages(activity: MessageListActivity, first: Long, second: Long) {
        val list = activity.findViewById<RecyclerView>(R.id.messageList)
        awaitSyncUi("Two new rows must actually be visible on the 240x320 Inbox") {
            layoutFlip(activity)
            list.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<TextView>(R.id.subjectText)?.text?.toString() ==
                "Fixture message $first" &&
                list.findViewHolderForAdapterPosition(1)?.itemView?.findViewById<TextView>(R.id.subjectText)?.text?.toString() ==
                    "Fixture message $second"
        }
        assertFalse(checkNotNull(adapter(activity).getItem(0)).seen)
        assertFalse(checkNotNull(adapter(activity).getItem(1)).seen)
    }

    private fun assertCommitted(fixture: AccountSyncUiFixture, count: Int, latest: Long) = syncFixtureIo {
        val entry = checkNotNull(fixture.engine.prepareEntry(account.id))
        val scope = checkNotNull(fixture.engine.cachedAccounts()).rows.single().scope
        val summary = MailDb.get(ctx).readUnreadSummary(scope)
        assertEquals(count, summary.serverCount)
        assertEquals(validity, summary.serverUidValidity)
        assertFalse(summary.dirty)
        val head = checkNotNull(fixture.engine.cachedHead(entry, "INBOX", size))
        assertEquals(validity, head.uidValidity)
        assertEquals(latest.toInt(), head.totalCount)
        assertNotNull(MailDb.get(ctx).message(account.id, "INBOX", latest, validity))
    }

    @Test fun readingOneUnreadUpdatesAccountAndInboxProjectionBeforeServerRefresh() {
        val provider = Provider(Mailbox(3, setOf(3L)))
        provider.fixture().use { fixture ->
            prepare(fixture)
            val accounts = openAccounts(fixture)
            var inbox: ActivityController<MessageListActivity>? = null
            var reader: ActivityController<com.shomer.email.ui.ReadActivity>? = null
            try {
                awaitCount(fixture, accounts.get(), 1, provider)
                val active = enterInbox(fixture, accounts)
                inbox = active
                awaitRows(fixture, active.get(), 3, provider)
                val route = syncFixtureIo {
                    val entry = checkNotNull(fixture.engine.prepareEntry(account.id))
                    MailDb.get(ctx).saveBody(account.id, "INBOX", 3L, "Cached body", null, 0, "[]", validity)
                    entry.mailboxRevision
                }
                // A real cached reader, no synthetic STORE or server refresh available.
                provider.mailbox.set(Mailbox(3, setOf(3L), offline = true))
                active.pause()
                reader = Robolectric.buildActivity(com.shomer.email.ui.ReadActivity::class.java,
                    Intent(ctx, com.shomer.email.ui.ReadActivity::class.java)
                        .putExtra(com.shomer.email.ui.ReadActivity.EXTRA_ACCOUNT_ID, account.id)
                        .putExtra(com.shomer.email.ui.ReadActivity.EXTRA_FOLDER, "INBOX")
                        .putExtra(com.shomer.email.ui.ReadActivity.EXTRA_UID_VALIDITY, validity)
                        .putExtra(com.shomer.email.ui.ReadActivity.EXTRA_MAILBOX_REVISION, route)
                        .putExtra(com.shomer.email.ui.ReadActivity.EXTRA_UIDS, longArrayOf(3L))
                        .putExtra(com.shomer.email.ui.ReadActivity.EXTRA_INDEX, 0)).setup()
                awaitReaderSubject(reader.get(), "Fixture message 3")
                awaitSyncUi("No refresh needed to project count zero") {
                    fixture.engine.cachedAccounts()?.rows?.singleOrNull()?.count == 0 &&
                        MailDb.get(ctx).message(account.id, "INBOX", 3L, validity)?.seen == true
                }
                assertEquals(1, fixture.engine.cachedAccounts()?.rows?.singleOrNull()?.summary?.serverCount)
                reader.pause().stop().destroy()
                reader = null
                active.resume()
                awaitSyncUi("Inbox title and row reflect local read") {
                    active.get().findViewById<android.widget.TextView>(R.id.listTitle).text.toString().contains("0 ~") &&
                        adapter(active.get()).getItem(0)?.seen == true
                }
                active.pause().stop().destroy()
                inbox = null
                accounts.resume()
                awaitSyncUi("Account announces locally adjusted zero") {
                    accountLabel(accounts.get(), account.email)?.contains(label(accounts.get(), 0)) == true
                }
            } finally {
                reader?.pause()?.stop()?.destroy()
                inbox?.pause()?.stop()?.destroy()
                closeAccounts(accounts)
            }
        }
    }

    @Test fun accountRefreshCommitsTwoNewHeadersAndEnteringFreshInboxUsesNoSecondSocketManualAndNewNoticeStillRefresh() {
        val provider = Provider(Mailbox(4, setOf(3L, 4L)))
        provider.fixture().use { fixture ->
            prepare(fixture)
            val accounts = openAccounts(fixture)
            var inbox: ActivityController<MessageListActivity>? = null
            var notified: ActivityController<MessageListActivity>? = null
            try {
                awaitCount(fixture, accounts.get(), 2, provider)
                assertEquals(1, provider.overviews.get())
                assertEquals(0, provider.separatePages.get())
                assertCommitted(fixture, 2, 4L)
                val entered = enterInbox(fixture, accounts)
                inbox = entered
                awaitRows(fixture, entered.get(), 4, provider)
                assertVisibleNewMessages(entered.get(), 4L, 3L)
                assertEquals("A fresh verified account head is the Inbox head", 1, provider.overviews.get())
                assertEquals(0, provider.separatePages.get())

                // Explicit refresh is intentionally new even within the combined freshness TTL.
                provider.mailbox.set(Mailbox(5, setOf(3L, 4L, 5L)))
                assertTrue(entered.get().findViewById<Button>(R.id.refreshButton).performClick())
                awaitRows(fixture, entered.get(), 5, provider)
                assertEquals("Manual refresh performs one fresh combined observation", 2, provider.overviews.get())
                assertEquals(0, provider.separatePages.get())
                assertCommitted(fixture, 3, 5L)
                entered.pause().stop().destroy()
                inbox = null

                // Genuine new-notice fixture: UID 6 is not in the verified current cache.
                provider.mailbox.set(Mailbox(6, setOf(3L, 4L, 5L, 6L)))
                val pending = PendingMailNotice.empty(validity).add(listOf(6L))
                syncFixtureIo {
                    assertTrue(MailCheckStatus.state(ctx).edit()
                        .putString("pendingNotice_${account.id}", pending.encode())
                        .putLong("uidValidity_${account.id}", validity)
                        .putLong("lastUid_${account.id}", 6L).commit())
                    val db = MailDb.get(ctx)
                    // Model the durable dirty fence raised when a genuinely new,
                    // not-yet-cached arrival is known; not merely an old shade URI.
                    db.markUnreadSummaryDirty(account.id)
                    val scope = checkNotNull(fixture.engine.cachedAccounts()).rows.single().scope
                    assertTrue(db.readUnreadSummary(scope).dirty)
                    assertNull(db.message(account.id, "INBOX", 6L, validity))
                }
                val notice = Intent(ctx, MessageListActivity::class.java)
                    .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, account.id)
                    .setData(Uri.Builder().scheme("dmail").authority("notification")
                        .appendPath("open").appendPath(account.id).appendPath(pending.epoch)
                        .appendPath(pending.deliveredThrough.toString()).build())
                val n = openInbox(fixture, notice)
                notified = n
                awaitRows(fixture, n.get(), 6, provider)
                assertEquals("Uncovered genuinely new notice must get a fresh observation", 3, provider.overviews.get())
                assertEquals(0, provider.separatePages.get())
                assertCommitted(fixture, 4, 6L)
            } finally {
                notified?.pause()?.stop()?.destroy()
                inbox?.pause()?.stop()?.destroy()
                closeAccounts(accounts)
                provider.release.countDown()
            }
        }
    }

    @Test fun enteringWhileAccountRefreshIsInFlightJoinsExactWorkAndDisplaysItsNewRows() {
        val provider = Provider(Mailbox(4, setOf(3L, 4L)), blockFirst = true)
        provider.fixture().use { fixture ->
            prepare(fixture)
            val accounts = openAccounts(fixture)
            var inbox: ActivityController<MessageListActivity>? = null
            try {
                awaitSyncUi("Combined provider has not started",
                    { accountUiState(accounts.get()) + "; " + provider.diagnostics() }) {
                    provider.entered.count == 0L
                }
                val entered = enterInbox(fixture, accounts)
                inbox = entered
                awaitRows(fixture, entered.get(), 2, provider, awaitRefresh = false)
                awaitSyncUi("Selected Inbox has not begun its actual in-flight entry refresh") {
                    inboxLoading(entered.get())
                }
                assertEquals(1, provider.overviews.get())
                assertEquals(0, provider.separatePages.get())
                assertEquals("No second queued or active operation for identical account head", 1,
                    fixture.coordinator.busy.value.items.size)
                assertTrue(fixture.coordinator.busy.value.items.single().running)
                provider.release.countDown()
                awaitRows(fixture, entered.get(), 4, provider)
                assertVisibleNewMessages(entered.get(), 4L, 3L)
                assertEquals("Inbox joined the existing combined request", 1, provider.overviews.get())
                assertEquals(0, provider.separatePages.get())
                assertCommitted(fixture, 2, 4L)
            } finally {
                provider.release.countDown()
                inbox?.pause()?.stop()?.destroy()
                closeAccounts(accounts)
            }
        }
    }

    @Test fun incompleteMetadataCannotPublishNewCountOrReplaceVerifiedCachedHeadAndFailureIsHonest() {
        val provider = Provider(Mailbox(2, setOf(2L)))
        provider.fixture().use { fixture ->
            prepare(fixture)
            val accounts = openAccounts(fixture)
            try {
                val a = accounts.get()
                awaitCount(fixture, a, 1, provider)
                assertCommitted(fixture, 1, 2L)
                provider.mailbox.set(Mailbox(4, setOf(3L, 4L), malformed = true))
                assertTrue(checkNotNull(accountRow(a, account.email)).performLongClick())
                val menu = ShadowDialog.getLatestDialog() as AlertDialog
                val items = checkNotNull(menu.listView)
                val refresh = (0 until items.adapter.count).single {
                    items.adapter.getItem(it).toString() == a.getString(R.string.list_refresh)
                }
                assertTrue(items.performItemClick(items.adapter.getView(refresh, null, items), refresh,
                    items.adapter.getItemId(refresh)))
                val failedLabel = a.getString(R.string.unread_count_offline, label(a, 1))
                awaitSyncUi("Incomplete page must report failure and leave prior verified count",
                    { accountUiState(a) + "; " + provider.diagnostics() }) {
                    val row = fixture.engine.cachedAccounts()?.rows?.singleOrNull()
                    provider.overviews.get() == 2 && accountLabel(a, account.email) == failedLabel &&
                        row != null && row.summary.serverCount == 1 && row.failed && !row.checking
                }
                syncFixtureIo {
                    val row = checkNotNull(fixture.engine.cachedAccounts()).rows.single()
                    val db = MailDb.get(ctx)
                    assertEquals(1, db.readUnreadSummary(row.scope).serverCount)
                    assertNotNull(db.message(account.id, "INBOX", 2L, validity))
                    assertTrue("Old unread flag remains from prior valid head", !db.message(account.id, "INBOX", 2L, validity)!!.seen)
                    assertNull("Incomplete metadata must not publish new UID 4", db.message(account.id, "INBOX", 4L, validity))
                }
                assertEquals(0, provider.separatePages.get())
            } finally { accounts.pause().stop().destroy() }
        }
    }
}
