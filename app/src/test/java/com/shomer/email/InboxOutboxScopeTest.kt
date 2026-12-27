package com.shomer.email

import android.Manifest
import android.content.Intent
import android.widget.Button
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.SmtpRoute
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.MessageListActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class InboxOutboxScopeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val db get() = MailDb.get(ctx)
    private val fixtures = mutableListOf<AccountSyncUiFixture>()
    @After fun closeFixtures() { fixtures.forEach { it.close() } }

    @Test fun moreMenuAndSendAllOnlyApplyToTheOpenAccount() {
        val first = "outbox-scope-first"
        val second = "outbox-scope-second"
        val firstUid = add(first, "Visible first")
        add(first, "Uncertain first", OutboxState.UNCERTAIN)
        val secondUid = add(second, "Must remain queued elsewhere")
        val controller = inbox(first, second)
        val menu = more(controller.get())
        click(menu, ctx.getString(R.string.mailbox_outbox))
        controller.windowFocusChanged(true)
        awaitSyncUi("Actual Outbox list opened") {
            latestItems() !== menu && latestItems().adapter.count == 3
        }
        val outbox = latestItems()
        assertEquals(3, outbox.adapter.count)
        assertTrue((0..1).map { outbox.adapter.getItem(it).toString() }.all {
            it.contains("$first@example.test") && !it.contains("$second@example.test")
        })
        click(outbox, ctx.getString(R.string.outbox_send_all_fmt, 1))
        assertEquals(0, db.pending(PendingMail.OUTBOX, firstUid)?.attempts)
        assertEquals(ctx.getString(R.string.outbox_queued_offline), ShadowToast.getTextOfLatestToast())
        assertEquals(OutboxState.LIMIT, db.pending(PendingMail.OUTBOX, secondUid)?.attempts)
        controller.pause().stop().destroy()
    }

    @Test fun uncertainOutboxHasReadableCopyAndOneExplicitRetryWithCancel() {
        val first = "outbox-retry-first"
        val second = "outbox-retry-second"
        val row = add(first, "Recover this email", OutboxState.UNCERTAIN)
        val other = add(second, "Other account", OutboxState.UNCERTAIN)
        val controller = inbox(first, second)
        fun openItem() {
            val menu = more(controller.get())
            click(menu, ctx.getString(R.string.mailbox_outbox))
            controller.windowFocusChanged(true)
            awaitSyncUi("Outbox contains original") {
                runCatching { latestItems() !== menu && latestItems().adapter.count == 1 }.getOrDefault(false)
            }
            val list = latestItems()
            val caption = list.adapter.getItem(0).toString()
            org.junit.Assert.assertTrue(caption.contains("Recover this email"))
            click(list, caption)
        }
        openItem()
        click(latestItems(), ctx.getString(R.string.outbox_view))
        val viewer = ShadowDialog.getLatestDialog() as AlertDialog
        fun containsMessage(view: android.view.View): Boolean =
            (view is android.widget.TextView && view.text.toString().contains("Test message")) ||
                (view is android.view.ViewGroup && (0 until view.childCount).any { containsMessage(view.getChildAt(it)) })
        assertTrue(containsMessage(checkNotNull(viewer.window).decorView))
        assertTrue(viewer.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick())
        val clipboard = controller.get().getSystemService(android.content.ClipboardManager::class.java)
        // AlertDialog's positive button posts its listener to the main looper;
        // observe the completed actual action instead of reading before it fires.
        controller.windowFocusChanged(true)
        awaitSyncUi("Copy button completed and exact body reached the clipboard",
            diagnostics = { ShadowToast.getTextOfLatestToast().orEmpty() }) {
            !viewer.isShowing && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Test message"
        }
        assertEquals("Test message", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, row)?.attempts)
        controller.windowFocusChanged(true)
        openItem()
        click(latestItems(), ctx.getString(R.string.outbox_retry_anyway))
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, row)?.attempts)
        assertTrue(confirm.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick())
        controller.windowFocusChanged(true)
        awaitSyncUi("Explicit consent persisted") {
            db.pending(PendingMail.OUTBOX, row)?.attempts == OutboxState.MANUAL_RETRY
        }
        assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, other)?.attempts)
        openItem()
        click(latestItems(), ctx.getString(R.string.outbox_cancel_manual_retry))
        assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, row)?.attempts)
        assertEquals("Test message", db.pending(PendingMail.OUTBOX, row)?.body)
        controller.pause().stop().destroy()
    }

    @Test fun otherAccountsDoNotPreventAnEmptyOutbox() {
        val first = "outbox-empty-first"
        val second = "outbox-empty-second"
        val secondUid = add(second, "Only the other account")
        val controller = inbox(first, second)
        click(more(controller.get()), ctx.getString(R.string.mailbox_outbox))
        controller.windowFocusChanged(true)
        awaitSyncUi("Empty only for this exact account") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.outbox_none_fmt, "$first@example.test")
        }
        assertEquals(ctx.getString(R.string.outbox_none_fmt, "$first@example.test"),
            ShadowToast.getTextOfLatestToast())
        assertEquals(OutboxState.LIMIT, db.pending(PendingMail.OUTBOX, secondUid)?.attempts)
        controller.pause().stop().destroy()
    }

    private fun add(account: String, subject: String, state: Int = OutboxState.LIMIT): Long =
        db.savePending(PendingMail.OUTBOX, MailDb.Pending(
            accountId = account, to = "recipient@example.test", cc = "", subject = subject,
            body = "Test message", attempts = state, smtpRoute = SmtpRoute.from(testAccount(account))
        )).also { assertTrue(it > 0) }

    private fun more(activity: MessageListActivity): ListView {
        assertTrue(activity.findViewById<Button>(R.id.moreButton).performClick())
        return latestItems()
    }

    private fun latestItems(): ListView = checkNotNull((ShadowDialog.getLatestDialog() as AlertDialog).listView)

    private fun click(list: ListView, caption: String) {
        val adapter = list.adapter
        val row = (0 until adapter.count).first { adapter.getItem(it).toString() == caption }
        assertTrue(list.performItemClick(adapter.getView(row, null, list), row, adapter.getItemId(row)))
    }

    private fun testAccount(id: String) = MailAccount(id, id, "$id@example.test", "x",
        "127.0.0.1", 993, true, "127.0.0.1", 465, true)

    private fun inbox(first: String, second: String): org.robolectric.android.controller.ActivityController<MessageListActivity> {
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_CONTACTS)
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        // Model an offline device through the shadow’s supported network state.
        shadowOf(cm).setDefaultNetworkActive(false)
        Settings.setAutoRefreshMinutes(ctx, -1)
        SoftKeys.setMode(ctx, "off")
        syncFixtureIo {
            for (id in listOf(first, second)) AccountStore.save(ctx, testAccount(id))
        }
        for (id in listOf(first, second)) Settings.setLastRefresh(ctx, id, "INBOX")
        val fixture = AccountSyncUiFixture(ctx).also { fixtures.add(it) }
        return Robolectric.buildActivity(MessageListActivity::class.java,
            Intent(ctx, MessageListActivity::class.java).putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, first)).also { c ->
            c.get().syncEngineOverride = fixture.engine
            c.setup()
            awaitInboxBound(c.get(), "Inbox account route and toolbar did not bind")
        }
    }
}
