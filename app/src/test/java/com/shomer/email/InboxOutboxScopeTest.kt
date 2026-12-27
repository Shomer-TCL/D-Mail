package com.shomer.email

import android.Manifest
import android.content.Intent
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.view.View
import com.shomer.email.ui.OutboxActivity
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
        val inbox = inbox(first, second)
        val controller = outbox(inbox)
        val activity = controller.get()
        val list = activity.findViewById<ListView>(R.id.outboxList)
        awaitSyncUi("Native Outbox shows exact-account rows") { list.adapter.count == 2 }
        assertTrue(activity.findViewById<TextView>(R.id.outboxTitle).text.contains("$first@example.test"))
        assertTrue((0 until list.adapter.count).map { label(list, it) }.none { it.contains("Must remain") })
        assertTrue(activity.findViewById<Button>(R.id.outboxMenu).performClick())
        click(latestItems(), ctx.getString(R.string.outbox_send_all_fmt, 1))
        awaitSyncUi("Explicit page send queued the first row") {
            db.pending(PendingMail.OUTBOX, firstUid)?.attempts == 0
        }
        assertEquals(OutboxState.LIMIT, db.pending(PendingMail.OUTBOX, secondUid)?.attempts)
        controller.pause().stop().destroy()
        inbox.pause().stop().destroy()
    }

    @Test fun uncertainOutboxHasReadableCopyAndOneExplicitRetryWithCancel() {
        val first = "outbox-retry-first"
        val second = "outbox-retry-second"
        val row = add(first, "Recover this email", OutboxState.UNCERTAIN)
        val other = add(second, "Other account", OutboxState.UNCERTAIN)
        val inbox = inbox(first, second)
        val controller = outbox(inbox)
        val activity = controller.get()
        val list = activity.findViewById<ListView>(R.id.outboxList)
        awaitSyncUi("Outbox contains original") { list.adapter.count == 1 }
        assertTrue(label(list, 0).contains("Recover this email"))
        assertTrue(list.performItemClick(list.adapter.getView(0, null, list), 0, list.adapter.getItemId(0)))
        val body = activity.findViewById<TextView>(R.id.outboxDetail)
        awaitSyncUi("Original message in full-screen reader") {
            body.text.contains("Test message") && activity.findViewById<View>(R.id.outboxDetailScroll).visibility == View.VISIBLE
        }
        fun actions() { assertTrue(activity.findViewById<Button>(R.id.outboxMenu).performClick()) }
        actions()
        click(latestItems(), ctx.getString(R.string.outbox_copy_body))
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        controller.windowFocusChanged(true)
        awaitSyncUi("Exact original body reached the clipboard", diagnostics = { ShadowToast.getTextOfLatestToast().orEmpty() }) {
            clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Test message"
        }
        assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, row)?.attempts)
        awaitSyncUi("Reader action available after copy") { activity.findViewById<Button>(R.id.outboxMenu).isEnabled }
        actions()
        click(latestItems(), ctx.getString(R.string.outbox_retry_anyway))
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, row)?.attempts)
        assertTrue(confirm.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick())
        controller.windowFocusChanged(true)
        awaitSyncUi("Explicit consent persisted and reader refreshed") {
            db.pending(PendingMail.OUTBOX, row)?.attempts == OutboxState.MANUAL_RETRY &&
                activity.findViewById<TextView>(R.id.outboxStatus).text.contains(ctx.getString(R.string.outbox_manual_retry_waiting)) &&
                activity.findViewById<Button>(R.id.outboxMenu).isEnabled
        }
        assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, other)?.attempts)
        actions()
        click(latestItems(), ctx.getString(R.string.outbox_cancel_manual_retry))
        controller.windowFocusChanged(true)
        awaitSyncUi("Canceled only the queued retry") { db.pending(PendingMail.OUTBOX, row)?.attempts == OutboxState.UNCERTAIN }
        assertEquals("Test message", db.pending(PendingMail.OUTBOX, row)?.body)
        controller.pause().stop().destroy()
        inbox.pause().stop().destroy()
    }

    @Test fun otherAccountsDoNotPreventAnEmptyOutbox() {
        val first = "outbox-empty-first"
        val second = "outbox-empty-second"
        val secondUid = add(second, "Only the other account")
        val inbox = inbox(first, second)
        val controller = outbox(inbox)
        val activity = controller.get()
        awaitSyncUi("Empty only for this exact account") {
            activity.findViewById<TextView>(R.id.outboxStatus).text.toString() ==
                ctx.getString(R.string.outbox_none_fmt, "$first@example.test")
        }
        assertEquals(0, activity.findViewById<ListView>(R.id.outboxList).adapter.count)
        assertEquals(OutboxState.LIMIT, db.pending(PendingMail.OUTBOX, secondUid)?.attempts)
        controller.pause().stop().destroy()
        inbox.pause().stop().destroy()
    }

    @Test fun nativeOutboxPagesEveryRowAndBackReturnsToItsAccount() {
        val first = "outbox-page-first"
        val second = "outbox-page-other"
        repeat(OutboxActivity.PAGE + 3) { add(first, "Page subject $it") }
        add(second, "Wrong account")
        val inbox = inbox(first, second)
        val controller = outbox(inbox)
        val activity = controller.get()
        val list = activity.findViewById<ListView>(R.id.outboxList)
        val next = activity.findViewById<Button>(R.id.outboxNext)
        awaitSyncUi("First page and next enabled") { list.adapter.count == OutboxActivity.PAGE && next.isEnabled }
        val firstPage = (0 until list.adapter.count).map { list.adapter.getItemId(it) }.toSet()
        assertTrue(next.performClick())
        awaitSyncUi("Last page shows remaining messages") { list.adapter.count == 3 && !next.isEnabled }
        val lastPage = (0 until list.adapter.count).map { list.adapter.getItemId(it) }.toSet()
        assertTrue(firstPage.intersect(lastPage).isEmpty())
        assertEquals(OutboxActivity.PAGE + 3, (firstPage + lastPage).size)
        assertTrue(list.performItemClick(list.adapter.getView(0, null, list), 0, list.adapter.getItemId(0)))
        awaitSyncUi("Native message reader") { activity.findViewById<View>(R.id.outboxDetailScroll).visibility == View.VISIBLE }
        assertTrue(activity.findViewById<Button>(R.id.outboxBack).performClick())
        awaitSyncUi("Back to same page") { list.visibility == View.VISIBLE && list.adapter.count == 3 }
        assertTrue(activity.findViewById<Button>(R.id.outboxPrevious).performClick())
        awaitSyncUi("Previous returns exact first page") { list.adapter.count == OutboxActivity.PAGE }
        assertEquals(firstPage, (0 until list.adapter.count).map { list.adapter.getItemId(it) }.toSet())
        controller.pause().stop().destroy()
        inbox.pause().stop().destroy()
    }

    private fun label(list: ListView, position: Int): String =
        (list.adapter.getView(position, null, list) as TextView).text.toString()

    private fun outbox(controller: org.robolectric.android.controller.ActivityController<MessageListActivity>): org.robolectric.android.controller.ActivityController<OutboxActivity> {
        val inbox = controller.get()
        click(more(inbox), ctx.getString(R.string.mailbox_outbox))
        controller.windowFocusChanged(true)
        var intent: Intent? = null
        awaitSyncUi("More opened the actual Outbox activity") {
            intent = shadowOf(inbox).nextStartedActivity ?: intent
            intent?.component?.className == OutboxActivity::class.java.name
        }
        return Robolectric.buildActivity(OutboxActivity::class.java, checkNotNull(intent)).setup().also {
            it.windowFocusChanged(true)
        }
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
