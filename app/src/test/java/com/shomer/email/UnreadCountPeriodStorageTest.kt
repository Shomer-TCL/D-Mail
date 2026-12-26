package com.shomer.email

import android.app.Application
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class UnreadCountPeriodStorageTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    @Before fun setup() { ctx.deleteDatabase("dmail.db"); Settings.setUnreadCountDays(ctx, 0) }
    @After fun clean() { ctx.deleteDatabase("dmail.db"); Settings.setUnreadCountDays(ctx, 0) }

    @Test fun ageLimitOnlyChangesCountNotMessageFlagsOrOtherSettings() {
        val poll = Settings.notifyPollMinutes(ctx)
        assertEquals(0, Settings.unreadCountDays(ctx))
        Settings.setUnreadCountDays(ctx, 30)
        assertEquals(30, Settings.unreadCountDays(ctx))
        assertEquals(poll, Settings.notifyPollMinutes(ctx))
        MailDb(ctx).use { db ->
            fun e(uid: Long, date: Long, seen: Boolean = false) = ImapService.Envelope(uid,
                "Synthetic", "sender@example.test", "Message", date, seen, false, false,
                uidValidity = 72, mailboxObservation = 1)
            db.upsertEnvelope("test", "INBOX", e(1, 100))
            db.upsertEnvelope("test", "INBOX", e(2, 200))
            db.upsertEnvelope("test", "INBOX", e(3, 300, true))
            db.upsertEnvelope("test", "INBOX", e(4, 0))
            db.upsertEnvelope("other", "INBOX", e(5, 300))
            db.upsertEnvelope("test", "Archive", e(5, 300))
            assertEquals(3, db.unreadCount("test"))
            assertEquals(1, db.unreadCount("test", cutoff = 200))
            assertFalse(db.message("test", "INBOX", 1, 72)!!.seen)
            assertEquals(3, db.unreadCount("test"))
        }
    }
}
