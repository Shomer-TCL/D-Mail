package com.shomer.email

import android.app.Application
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailboxLimits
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
class MailboxCacheBudgetTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    @Before fun blank() { ctx.deleteDatabase("dmail.db") }
    @After fun clean() { ctx.deleteDatabase("dmail.db") }

    private fun envelope(uid: Long, stamp: Long, validity: Long = 33) =
        ImapService.Envelope(uid, "Sender", "sender@example.test", "Title $uid", uid,
            seen = false, flagged = false, hasAttachment = false, uidValidity = validity, mailboxObservation = stamp)

    private fun page(vararg ids: Long, validity: Long = 33): ImapService.Page {
        val stamp = ImapService.observationBarrier()
        return ImapService.Page(ids.map { envelope(it, stamp, validity) }, ids.size, null, validity, stamp)
    }

    @Test fun inFlightPagesCannotUndoConfirmedFlagsOrResurrectMovedMail() = MailDb(ctx).use { db ->
        assertTrue(db.cachePage("a", "INBOX", page(11, 12, 13)))
        val stale = page(11, 12, 13)
        db.applyConfirmedSeen("a", "INBOX", setOf(11L), 33)
        db.setFlagged("a", "INBOX", 12, true, 33)
        db.delete("a", "INBOX", 13, 33)
        assertFalse(db.cachePage("a", "INBOX", stale))
        db.upsertEnvelope("a", "INBOX", stale.envelopes.last())
        assertTrue(db.message("a", "INBOX", 11)!!.seen)
        assertFalse(db.message("a", "INBOX", 12)!!.seen)
        assertTrue(db.message("a", "INBOX", 12)!!.flagged)
        assertNull(db.message("a", "INBOX", 13))
        val current = page(11, 12)
        assertTrue(db.cachePage("a", "INBOX", current))
        assertFalse(db.message("a", "INBOX", 11)!!.seen)
    }

    @Test fun removedAccountCannotBeRecachedEvenAfterHelperReopens() {
        MailDb(ctx).use { db ->
            assertTrue(db.cachePage("a", "INBOX", page(5)))
            db.clearMailboxCache("a", accountRemoved = true)
            assertFalse(db.cachePage("a", "INBOX", page(6)))
        }
        MailDb(ctx).use { db ->
            assertFalse(db.cachePage("a", "INBOX", page(7)))
            assertTrue(db.cachePage("b", "INBOX", page(7)))
            assertTrue(db.listRows("a", "INBOX").isEmpty())
        }
    }

    @Test fun bodyEvictionPreservesEnvelopesAndUnsentWork() = MailDb(ctx).use { db ->
        val id = db.savePending("drafts", MailDb.Pending(accountId = "a", to = "", cc = "",
            subject = "", body = "Unsent work"))
        val last = MailDb.MAX_CACHE_BODIES.toLong() + 4
        assertTrue(db.cachePage("a", "INBOX", page(*(1L..last).toList().toLongArray())))
        for (uid in 2L..last) db.saveBody("a", "INBOX", uid, "Text $uid", null, 0, null, 33)
        db.saveBody("a", "INBOX", 1, "Body just opened", null, 0, null, 33)
        assertEquals("Body just opened", db.message("a", "INBOX", 1)!!.bodyPlain)
        assertFalse(db.message("a", "INBOX", 2)!!.bodyFetched)
        assertEquals(last.toInt(), db.listRows("a", "INBOX").size)
        assertEquals("Unsent work", db.pending("drafts", id)!!.body)
    }

    @Test fun cachedMetadataIsBoundedAndWindowUsesDistinctStableRows() = MailDb(ctx).use { db ->
        val stamp = ImapService.observationBarrier()
        val huge = "x".repeat(50_000)
        db.upsertEnvelope("a", "INBOX", envelope(3, stamp).copy(subject = huge, refs = huge, replyToAddresses = huge))
        assertTrue(db.cachePage("a", "INBOX", page(9, 12, 15)))
        val exact = db.message("a", "INBOX", 3)!!
        assertEquals(MailboxLimits.SUBJECT, exact.subject.length)
        assertTrue(exact.refs.isEmpty())
        assertEquals(MailboxLimits.HEADER_TOO_LARGE, exact.replyToAddresses)
        assertEquals(listOf(15L,12L), db.listRows("a", "INBOX", limit = 2).map { it.uid })
        assertEquals(listOf(9L,3L), db.listRows("a", "INBOX", limit = 2, offset = 2).map { it.uid })
        assertEquals(listOf(12L), db.searchRows("a", "INBOX", "title", limit = 1, offset = 1).map { it.uid })
    }
}
