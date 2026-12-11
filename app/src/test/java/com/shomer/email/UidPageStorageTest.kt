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
class UidPageStorageTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    @Before fun blank() { ctx.deleteDatabase("dmail.db") }
    @After fun clean() { ctx.deleteDatabase("dmail.db") }

    @Test fun authoritativePagePrunesOnlyAbsentRowsInItsScopeAndPreservesCachedBodies() {
        MailDb(ctx).use { db ->
            for (uid in listOf(4L, 8L, 9L, 10L, 14L)) db.upsertEnvelope("a", "INBOX", envelope(uid, 1))
            db.upsertEnvelope("a", "Archive", envelope(9, 1))
            db.upsertEnvelope("b", "INBOX", envelope(9, 1))
            db.saveBody("a", "INBOX", 8, "keep me", "stored html", 1, "[]", 72)
            assertTrue(db.cachePage("a", "INBOX", page(stamp = 2, range = 8L..10L, 8)))
            assertEquals(setOf(4L, 8L, 14L), db.listRows("a", "INBOX").map { it.uid }.toSet())
            assertEquals("keep me", db.message("a", "INBOX", 8, 72)?.bodyPlain)
            assertNotNull(db.message("a", "Archive", 9, 72))
            assertNotNull(db.message("b", "INBOX", 9, 72))
        }
    }

    @Test fun emptyVerifiedWindowPrunesOnlyThatWindowAndSearchDoesNotPrune() {
        MailDb(ctx).use { db ->
            for (uid in listOf(2L, 5L, 9L)) db.upsertEnvelope("a", "INBOX", envelope(uid, 1))
            assertTrue(db.cachePage("a", "INBOX", page(stamp = 2, range = null, 2)))
            assertEquals(setOf(2L, 5L, 9L), db.listRows("a", "INBOX").map { it.uid }.toSet())
            assertTrue(db.cachePage("a", "INBOX", page(stamp = 3, range = 1L..5L)))
            assertEquals(listOf(9L), db.listRows("a", "INBOX").map { it.uid })
        }
    }

    @Test fun staleMalformedOrCrossGenerationPageCannotReconcile() {
        MailDb(ctx).use { db ->
            db.upsertEnvelope("a", "INBOX", envelope(5, 5))
            assertFalse(db.cachePage("a", "INBOX", page(stamp = 4, range = 1L..9L)))
            assertFalse(db.cachePage("a", "INBOX", page(stamp = 6, range = 1L..9L, 10)))
            assertFalse(db.cachePage("a", "INBOX", page(stamp = 6, range = 1L..9L, 8).copy(
                envelopes = listOf(envelope(8, 6).copy(uidValidity = 73)))))
            assertNotNull(db.message("a", "INBOX", 5, 72))
            assertNull(db.message("a", "INBOX", 8))
            assertTrue(db.cachePage("a", "INBOX", page(stamp = 6, range = 1L..9L)))
            assertNull(db.message("a", "INBOX", 5, 72))
            db.upsertEnvelope("a", "INBOX", envelope(5, 5))
            assertNull(db.message("a", "INBOX", 5, 72))
        }
    }

    @Test fun lightweightQueriesOmitBodiesButStillSearchAndMergeExactServerHits() {
        MailDb(ctx).use { db ->
            for (uid in listOf(2L, 5L, 9L)) db.upsertEnvelope("a", "INBOX", envelope(uid, 1))
            db.upsertEnvelope("b", "INBOX", envelope(7, 1))
            db.upsertEnvelope("a", "Archive", envelope(7, 1))
            db.saveBody("a", "INBOX", 2, "100% match plain text", "<p>cached</p>", 1, "[]", 72)
            val listRow = db.listRows("a", "INBOX").single { it.uid == 2L }
            assertEquals("<thread-2>", listRow.messageId)
            assertNull(listRow.bodyPlain)
            assertNull(listRow.bodyHtml)
            assertNull(listRow.attachmentsJson)
            assertFalse(listRow.bodyFetched)
            assertTrue(db.message("a", "INBOX", 2, 72)?.bodyFetched == true)
            val rows = db.searchRows("a", "INBOX", "100%", 72, listOf(2, 5, 7, 5))
            assertEquals(listOf(5L, 2L), rows.map { it.uid })
            assertNull(rows.last().bodyPlain)
            assertEquals(listOf(2L), db.searchRows("a", "INBOX", "100%", 71, listOf(5)).map { it.uid })
            assertEquals(emptyList<MailDb.CachedMessage>(), db.searchRows("a", "INBOX", "100_"))
        }
    }

    private fun envelope(uid: Long, stamp: Long) =
        ImapService.Envelope(uid, "Sender", "sample@example.test", "Subject", uid, false, false, false,
            messageId = "<thread-$uid>", uidValidity = 72, mailboxObservation = stamp)

    private fun page(stamp: Long, range: LongRange?, vararg uids: Long) =
        ImapService.Page(uids.map { envelope(it, stamp) }, uids.size, null, 72, stamp, verifiedRange = range)
}
