package com.shomer.email

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import org.junit.Assert.assertEquals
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
    private fun readerIntent(id: String = "reader"): Intent {
        val context = RuntimeEnvironment.getApplication()
        val account = MailAccount(id, "Test", "reader@example.test", "x",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        // Establish the current credential-store route before seeding remote
        // cache. A reused test database may correctly retire an older route
        // upon binding; its identical numeric UIDVALIDITY is not provenance.
        val route = syncFixtureIo {
            AccountStore.save(context, account)
            val engine = MailSyncEngine.get(context)
            val entry = checkNotNull(engine.prepareEntry(account.id))
            val db = MailDb.get(context)
            val stamp = ImapService.observationBarrier()
            for (uid in 11L..13L) {
                db.upsertEnvelope(account.id, "Archive", ImapService.Envelope(
                    uid, "Test", "sender@example.test", "Message $uid", 0L, true, false, false,
                    uidValidity = 55L, mailboxObservation = stamp, listUnsubscribe = ""
                ))
                db.saveBody(account.id, "Archive", uid, "Body $uid", null, 0, null, 55L)
                assertEquals("Message $uid", db.message(account.id, "Archive", uid, 55L)?.subject)
            }
            assertEquals(55L, engine.cachedMailboxValidity(entry, "Archive"))
            entry.mailboxRevision
        }
        return Intent(context, ReadActivity::class.java)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, account.id)
            .putExtra(ReadActivity.EXTRA_FOLDER, "Archive")
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, 55L)
            .putExtra(ReadActivity.EXTRA_MAILBOX_REVISION, route)
            .putExtra(ReadActivity.EXTRA_INDEX, 0)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(11L, 12L, 13L))
    }

    @Test fun openingCachedUnreadMessageCommitsLocalFlagAndDurableIntentBeforeAnyServer() {
        val context = RuntimeEnvironment.getApplication()
        val id = "reader-unread-offline"
        shadowOf(context.getSystemService(android.net.ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        val intent = readerIntent(id)
        syncFixtureIo {
            val db = MailDb.get(context)
            db.setSeen(id, "Archive", 11L, false, 55L)
            assertEquals(1, db.unreadCount(id, "Archive"))
        }
        val activity = Robolectric.buildActivity(ReadActivity::class.java, intent).setup().get()
        awaitReaderSubject(activity, "Message 11")
        awaitSyncUi("Opening cached unread message did not commit local seen") {
            MailDb.get(context).message(id, "Archive", 11L, 55L)?.seen == true
        }
        val db = MailDb.get(context)
        assertEquals(0, db.unreadCount(id, "Archive"))
        assertTrue(db.seenIntents().any { it.accountId == id && it.folder == "Archive" && it.uid == 11L &&
            it.generation == 55L && it.seen })
        activity.finish()
    }

    @Test fun repeatedOkOnTheSameKeypadButtonPagesAndReturnsCurrentIdentity() {
        val activity = Robolectric.buildActivity(ReadActivity::class.java, readerIntent()).setup().get()
        val next = activity.findViewById<Button>(R.id.nextButton)
        val previous = activity.findViewById<Button>(R.id.prevButton)
        val subject = activity.findViewById<TextView>(R.id.readSubject)
        awaitReaderSubject(activity, "Message 11")

        // Robolectric starts this fixture in touch mode. Give these two controls
        // the same focusability as the physical keypad puts them in.
        next.isFocusableInTouchMode = true
        previous.isFocusableInTouchMode = true
        assertTrue(next.requestFocus())
        pressOk(next)
        awaitReaderSubject(activity, "Message 12")
        assertEquals("Message 12", subject.text.toString())
        assertTrue(next.isFocused)
        pressOk(next)
        awaitReaderSubject(activity, "Message 13")
        assertEquals("Message 13", subject.text.toString())
        assertTrue(next.isFocused)
        pressOk(next)
        assertEquals("Message 13", subject.text.toString())
        assertTrue(next.isFocused)

        assertTrue(previous.requestFocus())
        pressOk(previous)
        awaitReaderSubject(activity, "Message 12")
        assertEquals("Message 12", subject.text.toString())
        assertTrue(previous.isFocused)
        activity.onBackPressed()
        val result = shadowOf(activity)
        assertEquals(Activity.RESULT_OK, result.resultCode)
        assertEquals(12L, result.resultIntent.getLongExtra(ReadActivity.EXTRA_RESULT_UID, -1L))
        assertEquals(55L, result.resultIntent.getLongExtra(ReadActivity.EXTRA_UID_VALIDITY, -1L))
        assertEquals("Archive", result.resultIntent.getStringExtra(ReadActivity.EXTRA_FOLDER))
        assertEquals("reader", result.resultIntent.getStringExtra(ReadActivity.EXTRA_ACCOUNT_ID))
    }

    @Test fun recreationKeepsThePagedMessageAndItsReturnIdentity() {
        val controller = Robolectric.buildActivity(ReadActivity::class.java, readerIntent("reader-recreation")).setup()
        val activity = controller.get()
        awaitReaderSubject(activity, "Message 11")
        val next = activity.findViewById<Button>(R.id.nextButton)
        next.isFocusableInTouchMode = true
        assertTrue(next.requestFocus())
        pressOk(next)
        // Recreate immediately, while the newly selected message may still be loading.
        controller.recreate()
        val recreated = controller.get()
        awaitReaderSubject(recreated, "Message 12")
        assertEquals("Message 12", recreated.findViewById<TextView>(R.id.readSubject).text.toString())
        assertEquals(12L, shadowOf(recreated).resultIntent.getLongExtra(ReadActivity.EXTRA_RESULT_UID, -1L))
        assertEquals("reader-recreation", shadowOf(recreated).resultIntent.getStringExtra(ReadActivity.EXTRA_ACCOUNT_ID))
        controller.pause().stop().destroy()
    }

    private fun pressOk(focusedButton: View) {
        val time = SystemClock.uptimeMillis()
        focusedButton.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        focusedButton.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
    }
}
