package com.shomer.email

import android.app.Application
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.SentCopy
import com.shomer.email.db.MailDb
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.SmtpRoute
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class SentCopyRecoveryTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun account(id: String) = MailAccount(id, "", "$id@example.invalid", "unused",
        "imap.example.invalid", 993, true, "smtp.example.invalid", 465, true)

    @Test fun exhaustedCopyIsKeptAndRetryTouchesOnlyItsAccount() {
        val first = account("a")
        val second = account("b")
        val a = File(SentCopy.dir(ctx), "a__1.eml").apply { writeText("first") }
        val b = File(SentCopy.dir(ctx), "b__1.eml").apply { writeText("second") }
        val accounts = mapOf(first.id to first, second.id to second)
        repeat(SentCopy.MAX_RUNS) {
            val retry = SentCopy.runOnce(ctx, { false }, accounts::get) { _, _ -> throw IOException("stand-in error") }
            assertEquals(it < SentCopy.MAX_RUNS - 1, retry)
        }
        assertEquals("first", a.readText())
        assertEquals("second", b.readText())
        assertEquals(1, SentCopy.status(ctx, first.id).failed)
        assertFalse(SentCopy.hasWaiting(ctx))

        SentCopy.resetAttempts(ctx, first.id)
        assertEquals(1, SentCopy.status(ctx, first.id).pending)
        assertEquals(1, SentCopy.status(ctx, second.id).failed)
        val retried = mutableListOf<String>()
        assertFalse(SentCopy.runOnce(ctx, { false }, accounts::get) { account, _ ->
            retried.add(account.id)
            ImapService.SentCopy.ALREADY_THERE
        })
        assertEquals(listOf(first.id), retried)
        assertFalse(a.exists())
        assertTrue(b.exists())
    }

    @Test fun linkedAcceptedCopyRetainsOriginalUntilFilingProofAndNeverRestagesVerified() {
        val account = account("linked")
        val db = MailDb.get(ctx)
        val p = MailDb.Pending(accountId = account.id, to = "person@example.invalid",
            cc = "", subject = "subject", body = "original", smtpRoute = SmtpRoute.from(account))
        val id = db.enqueueOutbox(p, null).id
        assertTrue(db.compareOutbox(id, 0, OutboxState.ACCEPTED))
        val raw = File(ctx.filesDir, "fixture-$id").apply { writeText("frozen MIME bytes") }
        assertTrue(SentCopy.stageOutbox(ctx, account.id, id, raw, p.smtpRoute))
        assertTrue(SentCopy.localCopies(ctx, account.id).isEmpty())
        repeat(SentCopy.MAX_RUNS) {
            SentCopy.runOnce(ctx, { false }, { account }) { _, _ -> throw IOException("stand-in") }
        }
        val waiting = checkNotNull(db.pending("outbox", id))
        assertEquals(OutboxState.ACCEPTED, waiting.attempts)
        assertEquals("original", waiting.body)
        assertTrue(db.retryAcceptedFiling(waiting))
        assertEquals(OutboxState.ACCEPTED_RETRY, db.pending("outbox", id)?.attempts)
        SentCopy.resetOutboxAttempts(ctx, account.id, id)
        assertTrue(db.compareOutbox(id, OutboxState.ACCEPTED_RETRY, OutboxState.ACCEPTED))
        assertFalse(SentCopy.runOnce(ctx, { false }, { account }) { _, _ -> ImapService.SentCopy.ALREADY_THERE })
        assertEquals(OutboxState.VERIFIED_SENT, db.pending("outbox", id)?.attempts)
        assertTrue(SentCopy.stageOutbox(ctx, account.id, id, raw, p.smtpRoute) {
            db.pending("outbox", id)?.attempts == OutboxState.ACCEPTED
        })
        assertEquals(0, SentCopy.count(ctx, account.id))
        assertTrue(db.removeOutbox(id, OutboxState.VERIFIED_SENT))
    }

    @Test fun noSentFolderParksCopyWithoutReplayingOrDeleting() {
        val account = account("solo")
        val file = File(SentCopy.dir(ctx), "solo__1.eml").apply { writeText("original bytes") }
        assertFalse(SentCopy.runOnce(ctx, { false }, { account }) { _, _ -> ImapService.SentCopy.NO_SENT_FOLDER })
        assertEquals("original bytes", file.readText())
        assertEquals(SentCopy.Status(0, 1, 1), SentCopy.status(ctx, account.id))
        assertFalse(SentCopy.runOnce(ctx, { false }, { account }) { _, _ -> error("must stay parked") })
    }
}
