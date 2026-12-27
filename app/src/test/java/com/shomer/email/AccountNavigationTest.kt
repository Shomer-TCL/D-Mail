package com.shomer.email

import android.content.Intent
import android.view.View
import android.widget.TextView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.ui.MessageAdapter
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.MessageListActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowToast
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class AccountNavigationTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    private fun add(id: String) {
        syncFixtureIo {
            AccountStore.save(ctx, MailAccount(id, id, "$id@example.test", "x",
                "imap.example.test", 993, true, "smtp.example.test", 465, true))
        }
    }

    @Test fun removedNotificationTargetFinishesInsteadOfFallingBackToFirstAccount() {
        add("remaining")
        val stale = Intent(ctx, MessageListActivity::class.java)
            .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, "removed")
        val controller = Robolectric.buildActivity(MessageListActivity::class.java, stale).setup()
        try {
            val activity = controller.get()
            awaitSyncUi("Removed explicit notification target did not finish") { activity.isFinishing }
            assertTrue(activity.isFinishing)
            // The new async shell paints a disabled layout first; an actual mailbox
            // must never bind to this obsolete notification's explicit account.
            assertNull(activity.findViewById<RecyclerView>(R.id.messageList)?.adapter)
            assertFalse(activity.findViewById<View>(R.id.composeButton)?.isEnabled == true)
            assertFalse(activity.findViewById<View>(R.id.refreshButton)?.isEnabled == true)
            assertEquals(ctx.getString(R.string.inbox_account_removed), ShadowToast.getTextOfLatestToast())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun defaultProcessEnginePreparesExactOfflineAccountAndBindsActualInbox() {
        val id = "default-engine-offline"
        val validity = 77L
        SoftKeys.setMode(ctx, "off")
        Settings.setAutoRefreshMinutes(ctx, -1)
        Settings.setLastRefresh(ctx, id, "INBOX")
        Settings.setThreaded(ctx, false)
        shadowOf(ctx.getSystemService(android.net.ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        syncFixtureIo {
            AccountStore.save(ctx, MailAccount(id, "Default fixture", "$id@example.test", "unused",
                "127.0.0.1", 993, true, "127.0.0.1", 465, true))
            val stamp = ImapService.observationBarrier()
            val envelope = ImapService.Envelope(5L, "Sender", "sender@example.test", "Cached fixture",
                1L, true, false, false, uidValidity = validity, mailboxObservation = stamp)
            assertTrue(MailDb.get(ctx).cachePage(id, "INBOX",
                ImapService.Page(listOf(envelope), 1, null, validity, stamp)))
        }
        // Use the actual default process engine (not the injected fixture) and
        // assert each early entry phase separately for actionable failures.
        val engine = MailSyncEngine.get(ctx)
        syncFixtureIo {
            withTimeout(8_000L) {
                val roster = try { engine.loadRoster() }
                    catch (e: Exception) { throw AssertionError("Default roster phase: ${e.javaClass.simpleName}") }
                assertNotNull("Default process roster missing exact account", roster.entry(id))
                val entry = try { engine.prepareEntry(id) }
                    catch (e: Exception) { throw AssertionError("Default prepareEntry phase: ${e.javaClass.simpleName}") }
                val prepared = checkNotNull(entry) { "Default prepareEntry returned no account" }
                assertEquals(id, prepared.account.id)
                assertTrue("Default prepared entry was already stale", engine.isCurrent(prepared))
                val actualValidity = try { engine.cachedMailboxValidity(prepared, "INBOX") }
                    catch (e: Exception) { throw AssertionError("Default cache validity phase: ${e.javaClass.simpleName}") }
                assertEquals("Initial route binding must preserve the seeded cached UIDVALIDITY", validity, actualValidity)
            }
        }
        val controller = Robolectric.buildActivity(MessageListActivity::class.java,
            Intent(ctx, MessageListActivity::class.java).putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, id)).setup()
        try {
            val activity = controller.get()
            assertNull("Default-engine regression must not inject a replacement", activity.syncEngineOverride)
            awaitInboxBound(activity, "Default actual Inbox did not bind after exact route preparation")
            assertTrue(activity.findViewById<TextView>(R.id.mailboxSubtitle).text.toString().contains("Default fixture"))
            val adapter = activity.findViewById<RecyclerView>(R.id.messageList).adapter as MessageAdapter
            awaitSyncUi("Default actual Inbox did not render the exact cached UID",
                { "rows=${adapter.itemCount}, first=${adapter.keyAt(0)}" }) {
                adapter.keyAt(0)?.uid == 5L
            }
            assertEquals(1, adapter.itemCount)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun reorderPreservesEachAccountRowIdentity() {
        add("first")
        add("second")
        SoftKeys.setMode(ctx, "off")
        AccountSyncUiFixture(ctx).use { fixture ->
            val controller = Robolectric.buildActivity(AccountsActivity::class.java)
            controller.get().syncEngineOverride = fixture.engine
            controller.setup()
            try {
                val activity = controller.get()
                val list = accountList(activity)
                list.itemAnimator = null
                val adapter = requireNotNull(list.adapter)
                awaitSyncUi("Both actual account rows did not bind", { accountUiState(activity) }) {
                    adapter.itemCount == 2 && accountRow(activity, "first@example.test") != null &&
                        accountRow(activity, "second@example.test") != null
                }
                assertTrue(adapter.hasStableIds())
                val first = adapter.getItemId(0)
                val second = adapter.getItemId(1)
                assertNotEquals(first, second)
                controller.pause()
                syncFixtureIo { AccountStore.move(ctx, "second", -1) }
                controller.resume()
                awaitSyncUi("Reordered account list did not bind exact stable IDs", { accountUiState(activity) }) {
                    adapter.itemCount == 2 && adapter.getItemId(0) == second && adapter.getItemId(1) == first
                }
                assertEquals(second, adapter.getItemId(0))
                assertEquals(first, adapter.getItemId(1))
            } finally { controller.pause().stop().destroy() }
        }
    }
}
