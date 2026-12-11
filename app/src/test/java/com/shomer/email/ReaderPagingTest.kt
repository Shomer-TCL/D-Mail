package com.shomer.email

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.Button
import android.widget.TextView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ReaderPagingTest {
    private fun readerIntent(): Intent {
        val context = RuntimeEnvironment.getApplication()
        val account = MailAccount("reader", "Test", "reader@example.test", "x",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(context, account)
        val db = MailDb.get(context)
        for (uid in 11L..13L) {
            db.upsertEnvelope(account.id, "Archive", ImapService.Envelope(
                uid, "Test", "sender@example.test", "Message $uid", 0L, true, false, false,
                uidValidity = 55L, mailboxObservation = 1L
            ))
            db.saveBody(account.id, "Archive", uid, "Body $uid", null, 0, null, 55L)
        }
        return Intent(context, ReadActivity::class.java)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, account.id)
            .putExtra(ReadActivity.EXTRA_FOLDER, "Archive")
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, 55L)
            .putExtra(ReadActivity.EXTRA_INDEX, 0)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(11L, 12L, 13L))
    }

    @Test fun repeatedOkOnTheSameKeypadButtonPagesAndReturnsCurrentIdentity() {
        val activity = Robolectric.buildActivity(ReadActivity::class.java, readerIntent()).setup().get()
        val next = activity.findViewById<Button>(R.id.nextButton)
        val previous = activity.findViewById<Button>(R.id.prevButton)
        val subject = activity.findViewById<TextView>(R.id.readSubject)

        // Robolectric starts this fixture in touch mode. Give these two controls
        // the same focusability as the physical keypad puts them in.
        next.isFocusableInTouchMode = true
        previous.isFocusableInTouchMode = true
        assertTrue(next.requestFocus())
        pressOk(activity)
        assertEquals("Message 12", subject.text.toString())
        assertSame(next, activity.currentFocus)
        pressOk(activity)
        assertEquals("Message 13", subject.text.toString())
        assertSame(next, activity.currentFocus)
        pressOk(activity)
        assertEquals("Message 13", subject.text.toString())
        assertSame(next, activity.currentFocus)

        assertTrue(previous.requestFocus())
        pressOk(activity)
        assertEquals("Message 12", subject.text.toString())
        assertSame(previous, activity.currentFocus)
        activity.onBackPressed()
        val result = shadowOf(activity)
        assertEquals(Activity.RESULT_OK, result.resultCode)
        assertEquals(12L, result.resultIntent.getLongExtra(ReadActivity.EXTRA_RESULT_UID, -1L))
        assertEquals(55L, result.resultIntent.getLongExtra(ReadActivity.EXTRA_UID_VALIDITY, -1L))
        assertEquals("Archive", result.resultIntent.getStringExtra(ReadActivity.EXTRA_FOLDER))
        assertEquals("reader", result.resultIntent.getStringExtra(ReadActivity.EXTRA_ACCOUNT_ID))
    }

    @Test fun recreationKeepsThePagedMessageAndItsReturnIdentity() {
        val controller = Robolectric.buildActivity(ReadActivity::class.java, readerIntent()).setup()
        val activity = controller.get()
        val next = activity.findViewById<Button>(R.id.nextButton)
        next.isFocusableInTouchMode = true
        assertTrue(next.requestFocus())
        pressOk(activity)
        controller.recreate()
        val recreated = controller.get()
        assertEquals("Message 12", recreated.findViewById<TextView>(R.id.readSubject).text.toString())
        assertEquals(12L, shadowOf(recreated).resultIntent.getLongExtra(ReadActivity.EXTRA_RESULT_UID, -1L))
    }

    private fun pressOk(activity: Activity) {
        val time = SystemClock.uptimeMillis()
        activity.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        activity.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
    }
}
