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
class InboxMetadataStorageTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    @Before fun fresh() { ctx.deleteDatabase("dmail.db") }
    @After fun clean() { ctx.deleteDatabase("dmail.db") }

    private fun envelope(uid: Long, stamp: Long, validity: Long = 72, seen: Boolean = false,
                         subject: String = "Message $uid") =
        ImapService.Envelope(uid, "Sender $uid", "sender@example.test", subject, uid, seen, true, true,
            messageId = "<cache-$uid@example.test>", uidValidity = validity, mailboxObservation = stamp)

    @Test fun newUnreadMetadataIsImmediatelyRenderableWithoutDeletingOlderOrOtherAccounts() {
        MailDb(ctx).use { db ->
            db.upsertEnvelope("a", "INBOX", envelope(1, 1, seen = true))
            db.upsertEnvelope("a", "INBOX", envelope(2, 1))
            db.saveBody("a", "INBOX", 2, "Previously read body", null, 0, "[]", 72)
            db.upsertEnvelope("a", "Archive", envelope(3, 1, subject = "Archive"))
            db.upsertEnvelope("b", "INBOX", envelope(3, 1, subject = "Other account"))
            assertTrue(db.cacheInboxEnvelopes("a", 72, 2, listOf(envelope(3, 2))))
            assertEquals(listOf(3L, 2L, 1L), db.listRows("a", "INBOX").map { it.uid })
            val visible = checkNotNull(db.message("a", "INBOX", 3, 72))
            assertEquals("Message 3", visible.subject)
            assertEquals("Sender 3", visible.fromName)
            assertFalse(visible.seen)
            assertTrue(visible.flagged && visible.hasAttachment)
            assertFalse(visible.bodyFetched)
            assertNull(visible.bodyPlain)
            assertNull(visible.bodyHtml)
            assertNull(visible.attachmentsJson)
            assertEquals(2, db.unreadCount("a", "INBOX"))
            assertEquals("Previously read body", db.message("a", "INBOX", 2, 72)?.bodyPlain)
            assertEquals("Other account", db.message("b", "INBOX", 3, 72)?.subject)
            assertEquals("Archive", db.message("a", "Archive", 3, 72)?.subject)
            assertTrue(db.cacheInboxEnvelopes("a", 72, 3, listOf(envelope(3, 3))))
            assertEquals(3, db.listRows("a", "INBOX").size)
            assertEquals(2, db.unreadCount("a", "INBOX"))
        }
    }

    @Test fun staleDuplicateAndMismatchedGenerationMetadataCannotChangeRows() {
        MailDb(ctx).use { db ->
            assertTrue(db.cacheInboxEnvelopes("a", 72, 5, listOf(envelope(1, 5))))
            assertFalse(db.cacheInboxEnvelopes("a", 72, 4, listOf(envelope(2, 4))))
            assertFalse(db.cacheInboxEnvelopes("a", 72, 6, listOf(envelope(2, 6), envelope(2, 6))))
            assertFalse(db.cacheInboxEnvelopes("a", 72, 6, listOf(envelope(2, 6, validity = 73))))
            assertFalse(db.cacheInboxEnvelopes("a", 72, 6, (2L..130L).map { envelope(it, 6) }))
            assertEquals(listOf(1L), db.listRows("a", "INBOX").map { it.uid })
            assertTrue(db.cacheInboxEnvelopes("a", 73, 7, listOf(envelope(1, 7, validity = 73, seen = true))))
            assertNull(db.message("a", "INBOX", 1, 72))
            assertTrue(db.message("a", "INBOX", 1, 73)?.seen == true)
            assertFalse(db.cacheInboxEnvelopes("a", 72, 6, listOf(envelope(1, 6))))
            assertEquals(0, db.unreadCount("a", "INBOX"))
            db.clearMailboxCache("a", accountRemoved = true)
            assertFalse(db.cacheInboxEnvelopes("a", 73, 8, listOf(envelope(2, 8, validity = 73))))
            assertTrue(db.listRows("a", "INBOX").isEmpty())
        }
    }
}
