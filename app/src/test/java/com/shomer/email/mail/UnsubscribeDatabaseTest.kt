package com.shomer.email.mail

import android.app.Application
import com.shomer.email.db.MailDb
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class UnsubscribeDatabaseTest {
    private lateinit var db: MailDb
    private val account = MailAccount("fixture", "", "me@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)
    private val header = "<mailto:leave+token@example.test?subject=stop&body=exact%20token>"
    private val request = checkNotNull(ListUnsubscribe.parse(header))

    @Before fun openFresh() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.deleteDatabase("dmail.db")
        db = MailDb(ctx)
    }

    @After fun close() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase("dmail.db")
    }

    private fun source(generation: Long = 42, stamp: Long = 1, value: String? = header): MailDb.CachedMessage {
        db.upsertEnvelope(account.id, "INBOX", ImapService.Envelope(
            9, "Sender", "sender@example.test", "Subject", 0L, false, false, false,
            uidValidity = generation, mailboxObservation = stamp, listUnsubscribe = value))
        return checkNotNull(db.message(account.id, "INBOX", 9, generation))
    }

    @Test fun exactQueueIsAtomicAndCancellationPermitsNewExplicitRequest() {
        val original = source()
        val id = checkNotNull(db.enqueueUnsubscribe(account, original, request))
        val row = checkNotNull(db.pending("outbox", id))
        assertEquals(account.id, row.accountId)
        assertEquals(request.recipient, row.to)
        assertEquals(request.subject, row.subject)
        assertEquals(request.body, row.body)
        assertEquals("", row.cc)
        assertEquals("", row.inReplyTo)
        assertEquals("", row.refs)
        assertEquals("", row.responseOrigin)
        assertTrue(row.files.isEmpty())
        assertEquals(SmtpRoute.from(account), row.smtpRoute)
        assertEquals(MailDb.UnsubscribeStatus.QUEUED, db.unsubscribeStatus(original))
        assertNull(db.enqueueUnsubscribe(account, original, request))
        assertEquals(1, db.pendingCount("outbox"))
        assertTrue(db.removeOutbox(id, 0))
        assertNull(db.unsubscribeStatus(original))
        assertNotNull(db.enqueueUnsubscribe(account, original, request))
    }

    @Test fun acceptedAndUncertainReceiptsDoNotBecomeNewSends() {
        val original = source()
        val id = checkNotNull(db.enqueueUnsubscribe(account, original, request))
        assertTrue(db.compareOutbox(id, 0, OutboxState.claim(0)))
        assertTrue(db.compareOutbox(id, OutboxState.claim(0), OutboxState.handoff(0)))
        assertTrue(db.acceptOutbox(checkNotNull(db.pending("outbox", id)), OutboxState.handoff(0), account))
        assertTrue(db.removeOutbox(id, OutboxState.ACCEPTED))
        assertEquals(MailDb.UnsubscribeStatus.ACCEPTED, db.unsubscribeStatus(original))
        assertNull(db.enqueueUnsubscribe(account, original, request))
        val newer = source(43, 2)
        val second = checkNotNull(db.enqueueUnsubscribe(account, newer, request))
        assertTrue(db.compareOutbox(second, 0, OutboxState.UNCERTAIN))
        assertTrue(db.removeOutbox(second, OutboxState.UNCERTAIN))
        assertEquals(MailDb.UnsubscribeStatus.UNCERTAIN, db.unsubscribeStatus(newer))
        assertNull(db.enqueueUnsubscribe(account, newer, request))
        assertEquals(0, db.pendingCount("outbox"))
    }

    @Test fun cacheOnlyFillsMissingHeaderAndStaleGenerationOrHeaderCannotQueue() {
        val legacy = source(value = null)
        assertNull(legacy.listUnsubscribe)
        db.fillListUnsubscribe(legacy, header)
        val filled = checkNotNull(db.message(account.id, "INBOX", 9, 42))
        assertEquals(header, filled.listUnsubscribe)
        db.fillListUnsubscribe(legacy, "")
        assertEquals(header, db.message(account.id, "INBOX", 9, 42)?.listUnsubscribe)
        assertThrows(IllegalArgumentException::class.java) {
            db.enqueueUnsubscribe(account, filled, request.copy(recipient = "wrong@example.test"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            db.enqueueUnsubscribe(account.copy(id = "different"), filled, request)
        }
        source(43, 2, "")
        assertThrows(IllegalArgumentException::class.java) {
            db.enqueueUnsubscribe(account, filled, request)
        }
        db.fillListUnsubscribe(filled, header)
        assertEquals("", db.message(account.id, "INBOX", 9, 43)?.listUnsubscribe)
        assertEquals(0, db.pendingCount("outbox"))
    }
}
