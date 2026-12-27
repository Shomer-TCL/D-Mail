package com.shomer.email

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.MessageListActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class InboxRoundTwoTest {
    private val fixtures = mutableListOf<AccountSyncUiFixture>()
    private val controllers = mutableListOf<org.robolectric.android.controller.ActivityController<MessageListActivity>>()
    @After fun closeFixtures() {
        controllers.forEach { it.pause().stop().destroy() }
        fixtures.forEach { it.close() }
    }
    @Test fun holdingAConversationExposesOnlyExplicitlyScopedActions() {
        val activity = inbox("group-inbox")
        val list = activity.findViewById<RecyclerView>(R.id.messageList)
        awaitRows(list)
        // Entry point is the same adapter long-click that a D-pad hold dispatches.
        layout(list)
        val row = checkNotNull(list.findViewHolderForAdapterPosition(0)).itemView
        assertTrue(row.performLongClick())
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val items = checkNotNull(dialog.listView).adapter
        assertEquals(2, items.count)
        assertEquals(activity.getString(R.string.conversation_open_message_actions), items.getItem(0))
        assertEquals(activity.getString(R.string.conversation_select_all_fmt, 2), items.getItem(1))
        assertFalse(MailDb.get(activity).message("group-inbox", "INBOX", 1L, 55L)!!.seen)
    }

    @Test fun inboxKeepsTwoUnrelatedReportsSeparateInConversationView() {
        val activity = inbox("separate-reports", linkMessages = false)
        val list = activity.findViewById<RecyclerView>(R.id.messageList)
        awaitRows(list, expected = 2)
        layout(list)
        val row = checkNotNull(list.findViewHolderForAdapterPosition(0)).itemView
        assertTrue(row.performLongClick())
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val items = checkNotNull(dialog.listView).adapter
        assertEquals(activity.getString(R.string.action_mark_unread), items.getItem(0))
    }

    @Test fun cachedFoldersCanBeOpenedWithoutAWorkingMailServer() {
        val activity = inbox("folders-inbox")
        activity.getSharedPreferences("imap_folder_choices", Context.MODE_PRIVATE).edit()
            .putString("folders-inbox", "[\"Archive\",\"INBOX\"]").commit()
        activity.findViewById<Button>(R.id.foldersButton).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = checkNotNull(dialog.listView)
        assertEquals(2, list.count)
        assertEquals("INBOX", list.adapter.getItem(0))
        assertEquals("Archive", list.adapter.getItem(1))
        assertEquals("Current Inbox remains selected after display reorder", 0, list.checkedItemPosition)
        assertEquals(activity.getString(R.string.folders_refresh_choices),
            dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).text.toString())
    }

    @Test fun partialSavedFolderNamesStayLabeledAndHaveAKeypadRefreshAction() {
        val activity = inbox("folders-partial")
        activity.getSharedPreferences("imap_folder_choices", Context.MODE_PRIVATE).edit()
            .putString("folders-partial", """{"names":["Archive","INBOX","Work"],"limited":true}""").commit()
        activity.findViewById<Button>(R.id.foldersButton).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = checkNotNull(dialog.listView)
        assertEquals(3, list.count)
        assertEquals(0, list.checkedItemPosition)
        assertEquals("INBOX", list.adapter.getItem(0))
        assertEquals("Archive", list.adapter.getItem(1))
        assertEquals("Work", list.adapter.getItem(2))
        assertEquals(activity.getString(R.string.mailbox_folders_limited),
            dialog.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)?.text.toString())
        assertEquals(activity.getString(R.string.folders_refresh_choices),
            dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).text.toString())
    }

    @Test fun oldFolderDialogCannotSwitchFoldersAfterAccountReplacement() {
        val id = "folders-stale-owner"
        val activity = inbox(id)
        Settings.setLastRefresh(activity, id, "Archive") // A failed guard test still uses only cache.
        activity.getSharedPreferences("imap_folder_choices", Context.MODE_PRIVATE).edit()
            .putString(id, """{"names":["Archive","INBOX"],"limited":false}""").commit()
        val title = activity.findViewById<android.widget.TextView>(R.id.listTitle)
        val before = title.text.toString()
        activity.findViewById<Button>(R.id.foldersButton).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = checkNotNull(dialog.listView)
        val capturedAccount = checkNotNull(AccountStore.get(activity, id))
        syncFixtureIo { AccountStore.save(activity.applicationContext, capturedAccount.copy(displayName = "Replaced account snapshot")) }
        val archive = (0 until list.count).single { list.adapter.getItem(it) == "Archive" }
        assertTrue(list.performItemClick(list.adapter.getView(archive, null, list), archive, list.adapter.getItemId(archive)))
        assertEquals(before, title.text.toString())
    }

    private fun inbox(id: String, linkMessages: Boolean = true): MessageListActivity {
        val ctx = RuntimeEnvironment.getApplication()
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_CONTACTS)
        Settings.setAutoRefreshMinutes(ctx, -1)
        Settings.setLastRefresh(ctx, id, "INBOX")
        Settings.setThreaded(ctx, true)
        com.shomer.email.input.SoftKeys.setMode(ctx, "off")
        shadowOf(ctx.getSystemService(android.net.ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        syncFixtureIo {
            AccountStore.save(ctx, MailAccount(id, "Test", "$id@example.test", "x",
                "127.0.0.1", 993, true, "127.0.0.1", 465, true))
            val db = MailDb.get(ctx)
            val observation = ImapService.observationBarrier()
            for (uid in 1L..2L) db.upsertEnvelope(id, "INBOX", ImapService.Envelope(
                uid, "Sender", "sender@example.test", "Report", uid, uid == 2L, false, false,
                messageId = "<report-$uid@example.test>",
                inReplyTo = if (uid == 2L && linkMessages) "<report-1@example.test>" else "",
                uidValidity = 55L, mailboxObservation = observation
            ))
        }
        val fixture = AccountSyncUiFixture(ctx).also { fixtures.add(it) }
        val controller = Robolectric.buildActivity(MessageListActivity::class.java,
            Intent(ctx, MessageListActivity::class.java).putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, id))
        controllers.add(controller)
        controller.get().syncEngineOverride = fixture.engine
        controller.setup()
        return controller.get().also { awaitInboxBound(it, "Inbox exact route and toolbar did not bind") }
    }

    private fun awaitRows(list: RecyclerView, expected: Int = 1) {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            if (list.adapter?.itemCount == expected) return
            Thread.sleep(10)
        }
        assertEquals(expected, list.adapter?.itemCount)
    }

    private fun layout(list: RecyclerView) {
        val mode = android.view.View.MeasureSpec.EXACTLY
        list.measure(android.view.View.MeasureSpec.makeMeasureSpec(240, mode),
            android.view.View.MeasureSpec.makeMeasureSpec(210, mode))
        list.layout(0, 0, 240, 210)
    }
}
