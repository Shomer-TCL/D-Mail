package com.shomer.email

import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ComposeSendReviewTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val id = "review-account"

    private fun open(senderName: String = "") = Robolectric.buildActivity(ComposeActivity::class.java,
        Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ComposeActivity.EXTRA_TO, "\"Test User\" <to@example.test>, second@example.test")
            .putExtra(ComposeActivity.EXTRA_CC, "copy@example.test, ")
            .putExtra(ComposeActivity.EXTRA_BODY, "Keep this draft"))
        .apply {
            AccountStore.save(ctx, MailAccount(id, "Display label", "sender@example.test", "unused",
                "imap.example.test", 993, true, "smtp.example.test", 465, true, senderName = senderName))
            SoftKeys.setMode(ctx, "custom")
            SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        }.setup().awaitComposer()

    private fun soft(action: Int, down: Long, repeat: Int = 0, flags: Int = 0) =
        KeyEvent(down, down + action + repeat, action, KeyEvent.KEYCODE_SOFT_RIGHT, repeat, 0, 0, 0, flags)

    @Test fun aFreshSendReleaseShowsCompactConfirmationAndBackKeepsEditing() {
        val controller = open()
        val activity = controller.get()
        val before = ShadowDialog.getLatestDialog()
        assertTrue(activity.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 1)))
        assertSame(before, ShadowDialog.getLatestDialog())
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())

        assertTrue(activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 1)))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        val text = dialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertEquals("Confirm sending?", text)
        assertEquals("Send", dialog.getButton(DialogInterface.BUTTON_NEGATIVE).text.toString())
        assertEquals("Go back", dialog.getButton(DialogInterface.BUTTON_POSITIVE).text.toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog.getButton(DialogInterface.BUTTON_NEGATIVE).hasFocus())
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())

        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertFalse(activity.isFinishing)
        assertEquals("Keep this draft", activity.findViewById<EditText>(R.id.composeBody).text.toString())
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
        controller.pause().stop().destroy()
    }

    @Test fun namedSenderStillUsesCompactConfirmation() {
        val controller = open("Renée Sender")
        val activity = controller.get()
        activity.findViewById<Button>(R.id.sendButton).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val text = dialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertEquals("Confirm sending?", text)
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
        dialog.dismiss()
        controller.pause().stop().destroy()
    }
    
    @Test fun heldRightAndOrphanReleaseCannotSendAndFreshRightReturnsToDraft() {
        val controller = open()
        val activity = controller.get()
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 1))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 1))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        shadowOf(Looper.getMainLooper()).idle()
        dialog.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 1))
        dialog.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 2))
        dialog.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 2, repeat = 1))
        dialog.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 2))
        assertTrue(dialog.isShowing)
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
        dialog.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 3))
        dialog.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 3))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 3))
        assertSame(dialog, ShadowDialog.getLatestDialog())
        assertEquals("Keep this draft", activity.findViewById<EditText>(R.id.composeBody).text.toString())
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
        controller.pause().stop().destroy()
    }

    @Test fun holdsCanceledEventsAndOldReleasesCannotOpenSendReview() {
        val controller = open()
        val activity = controller.get()
        val before = ShadowDialog.getLatestDialog()
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 1))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 2))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 2, repeat = 1))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 2))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 3))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 3, flags = KeyEvent.FLAG_CANCELED))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 4))
        activity.onWindowFocusChanged(false)
        activity.onWindowFocusChanged(true)
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 4))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_DOWN, 5))
        activity.dispatchKeyEvent(soft(KeyEvent.ACTION_UP, 6))
        assertSame(before, ShadowDialog.getLatestDialog())
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
        controller.pause().stop().destroy()
    }

    @Test fun competingSavedEditorCannotQueueAndCanSaveItsEditsSeparately() {
        val name = "stale-send"
        AccountStore.save(ctx, MailAccount(name, "", "sender@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        val db = MailDb.get(ctx)
        val draftId = db.savePending(PendingMail.DRAFTS, MailDb.Pending(accountId = name,
            to = "to@example.test", cc = "", subject = "Original", body = "Opened draft"))
        val controller = Robolectric.buildActivity(ComposeActivity::class.java,
            Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, name)
                .putExtra(ComposeActivity.EXTRA_DRAFT_ID, draftId)).setup().awaitComposer()
        val activity = controller.get()
        activity.findViewById<EditText>(R.id.composeBody).setText("My separate edit")
        activity.findViewById<Button>(R.id.sendButton).performClick()
        val review = ShadowDialog.getLatestDialog() as AlertDialog
        val original = checkNotNull(db.pending(PendingMail.DRAFTS, draftId))
        db.savePending(PendingMail.DRAFTS, original.copy(body = "Newer saved edit"))
        review.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        waitFor { ShadowDialog.getLatestDialog() !== review }
        val conflict = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(R.string.stale_send_detail),
            conflict.findViewById<TextView>(android.R.id.message)?.text.toString())
        assertTrue(db.pendingList(PendingMail.OUTBOX, name).isEmpty())
        assertEquals("Newer saved edit", db.pending(PendingMail.DRAFTS, draftId)?.body)
        assertEquals("My separate edit", activity.findViewById<EditText>(R.id.composeBody).text.toString())
        conflict.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        waitFor { activity.isFinishing && db.pendingList(PendingMail.DRAFTS, name).size == 2 }
        assertTrue(db.pendingList(PendingMail.OUTBOX, name).isEmpty())
        assertEquals(setOf("My separate edit", "Newer saved edit"),
            db.pendingList(PendingMail.DRAFTS, name).map { it.body }.toSet())
        controller.pause().stop().destroy()
    }

    private fun waitFor(predicate: () -> Boolean) {
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(5)
        }
        assertTrue(predicate())
    }

    @Test fun onScreenSendAlsoReviewsAndCannotQueueAnEditedAddress() {
        val controller = open()
        val activity = controller.get()
        activity.findViewById<Button>(R.id.sendButton).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        activity.findViewById<EditText>(R.id.composeTo).setText("different@example.test")
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertFalse(activity.isFinishing)
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
        controller.pause().stop().destroy()
    }
}
