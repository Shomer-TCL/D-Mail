package com.shomer.email

import android.content.DialogInterface
import android.content.Intent
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ReaderUnsubscribeTest {
    @Test fun onlyValidHeaderShowsActionAndOpeningOrCancelingDoesNotQueue() {
        val ctx = RuntimeEnvironment.getApplication()
        val account = MailAccount("unsubscribe-fixture", "Fixture", "reader@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true, senderName = "Actual Sender")
        AccountStore.save(ctx, account)
        val db = MailDb.get(ctx)
        val headers = listOf("<https://example.test/remove>",
            "<mailto:leave+token@example.test?subject=Unsubscribe&body=exact%20token>",
            "<mailto:leave@example.test?bcc=hidden@example.test>")
        for ((index, header) in headers.withIndex()) {
            val uid = index + 1L
            db.upsertEnvelope(account.id, "INBOX", ImapService.Envelope(uid, "Test", "sender@example.test",
                "Fixture $uid", 0L, true, false, false, uidValidity = 7L, mailboxObservation = 1L,
                listUnsubscribe = header))
            db.saveBody(account.id, "INBOX", uid, "Body has mailto:body-only@example.test", null, 0, null, 7L)
        }
        val intent = Intent(ctx, ReadActivity::class.java)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, account.id)
            .putExtra(ReadActivity.EXTRA_FOLDER, "INBOX")
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, 7L)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(1L, 2L, 3L))
        val controller = Robolectric.buildActivity(ReadActivity::class.java, intent)
            .setup().windowFocusChanged(true)
        val activity = controller.get()
        val label = activity.getString(R.string.action_unsubscribe)
        fun menu(subject: String): AlertDialog {
            awaitReaderSubject(activity, subject)
            // The previous dialog has relinquished the simulated keypad window.
            controller.windowFocusChanged(true)
            val prior = ShadowDialog.getLatestDialog()
            activity.findViewById<Button>(R.id.deleteButton).performClick()
            return awaitNewReaderMenu(prior)
        }
        fun position(dialog: AlertDialog) = (0 until dialog.listView.adapter.count)
            .firstOrNull { dialog.listView.adapter.getItem(it) == label }
        try {
            val webOnly = menu("Fixture 1")
            assertNull(position(webOnly))
            webOnly.dismiss()
            activity.findViewById<Button>(R.id.nextButton).performClick()
            val supported = menu("Fixture 2")
            val item = checkNotNull(position(supported))
            assertTrue(supported.listView.performItemClick(null, item, supported.listView.adapter.getItemId(item)))
            val confirm = ShadowDialog.getLatestDialog() as AlertDialog
            val message = checkNotNull(confirm.findViewById<TextView>(android.R.id.message)).text.toString()
            assertTrue(message.contains("Actual Sender <reader@example.test>"))
            assertTrue(message.contains("To: leave+token@example.test"))
            assertTrue(message.contains("Subject: Unsubscribe"))
            assertTrue(message.contains("exact token"))
            assertEquals(0, db.unsentCounts(account.id).second)
            confirm.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            assertEquals(0, db.unsentCounts(account.id).second)
            activity.findViewById<Button>(R.id.nextButton).performClick()
            val hidden = menu("Fixture 3")
            assertNull(position(hidden))
            hidden.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
