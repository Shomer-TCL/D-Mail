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

    private fun open() = Robolectric.buildActivity(ComposeActivity::class.java,
        Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ComposeActivity.EXTRA_TO, "\"Test User\" <to@example.test>, second@example.test")
            .putExtra(ComposeActivity.EXTRA_CC, "copy@example.test, ")
            .putExtra(ComposeActivity.EXTRA_BODY, "Keep this draft"))
        .apply {
            AccountStore.save(ctx, MailAccount(id, "Display label", "sender@example.test", "unused",
                "imap.example.test", 993, true, "smtp.example.test", 465, true))
            SoftKeys.setMode(ctx, "custom")
            SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        }.setup()

    private fun soft(action: Int, down: Long, repeat: Int = 0, flags: Int = 0) =
        KeyEvent(down, down + action + repeat, action, KeyEvent.KEYCODE_SOFT_LEFT, repeat, 0, 0, 0, flags)

    @Test fun aFreshSendReleaseShowsExactAddressesAndBackKeepsEditing() {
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
        assertEquals("From: sender@example.test\n\nTo:\nto@example.test\nsecond@example.test\n\nCc:\ncopy@example.test", text)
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

    @Test fun onScreenSendAlsoReviewsAndCannotQueueAnEditedAddress() {
        val controller = open()
        val activity = controller.get()
        activity.findViewById<Button>(R.id.sendButton).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        activity.findViewById<EditText>(R.id.composeTo).setText("different@example.test")
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertFalse(activity.isFinishing)
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
        controller.pause().stop().destroy()
    }
}
