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
class OutboxDatabaseTest {
    private lateinit var db: MailDb

    @Before fun openFreshDatabase() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("dmail.db")
        db = MailDb(context)
    }

    @After fun closeDatabase() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase("dmail.db")
    }
    private fun sample() = MailDb.Pending(accountId = "account", to = "person@example.invalid",
        cc = "", subject = "fixture", body = "mail")

    @Test fun atomicHandoffAndUniqueComposerToken() {
        val original = sample()
        val draft = db.savePending("drafts", original)
        val expected = checkNotNull(db.pending("drafts", draft))
        db.updateDraftCopy(draft, "Drafts", ImapService.DraftCopy(3, 17))
        val result = db.enqueueOutbox(original.copy(id = draft), "composer-one", expected)
        assertEquals(draft, result.replaced?.id)
        assertNull(db.pending("drafts", draft))
        assertTrue(db.hasQueuedComposer("composer-one"))
        assertThrows(Exception::class.java) { db.enqueueOutbox(original, "composer-one") }
        assertEquals(1, db.pendingCount("outbox"))
    }

    @Test fun staleUiCannotModifyClaimedOrUncertainMail() {
        val id = db.enqueueOutbox(sample(), null).id
        assertTrue(db.compareOutbox(id, 0, OutboxState.claim(0)))
        assertFalse(db.removeOutbox(id, 0))
        assertNull(db.editOutbox(id))
        assertTrue(db.compareOutbox(id, OutboxState.claim(0), OutboxState.handoff(0)))
        assertTrue(db.compareOutbox(id, OutboxState.handoff(0), OutboxState.UNCERTAIN))
        assertFalse(db.compareOutbox(id, 0, 0))
        assertNull(db.editOutbox(id))
        assertEquals("mail", db.pending("outbox", id)?.body)
    }

    @Test fun explicitManualRetryPreservesPayloadAndRejectsStaleConsent() {
        val account = MailAccount("account", "", "me@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        val route = SmtpRoute.from(account)
        val original = sample().copy(body = "Long original text\n" + "body ".repeat(2400),
            smtpRoute = route, files = listOf(MailDb.PendingFile("/synthetic/file", "original.txt", "text/plain")))
        val id = db.enqueueOutbox(original, null).id
        assertTrue(db.compareOutbox(id, 0, OutboxState.UNCERTAIN))
        val before = checkNotNull(db.pending("outbox", id))
        assertFalse(db.armUncertainRetry(before, SmtpRoute.from(account.copy(smtpHost = "other.example.test"))))
        assertTrue(db.armUncertainRetry(before, route))
        val queued = checkNotNull(db.pending("outbox", id))
        assertEquals(before.body, queued.body)
        assertEquals(before.files, queued.files)
        assertEquals(before.to, queued.to)
        assertEquals(OutboxState.MANUAL_RETRY, queued.attempts)
        assertTrue(queued.updatedMillis > before.updatedMillis)
        assertFalse(db.armUncertainRetry(before, route))
        assertFalse(db.cancelUncertainRetry(before))
        assertNull(db.editOutbox(id))
        assertFalse(db.removeOutbox(id, OutboxState.UNCERTAIN, before.updatedMillis, before.accountId))
        assertEquals(listOf(id), db.schedulableOutbox(account.id, 10, null).map { it.id })
        assertTrue(db.cancelUncertainRetry(queued))
        assertFalse(db.cancelUncertainRetry(queued))
        val canceled = checkNotNull(db.pending("outbox", id))
        assertEquals(OutboxState.UNCERTAIN, canceled.attempts)
        assertTrue(db.armUncertainRetry(canceled, route))
        val requeued = checkNotNull(db.pending("outbox", id))
        assertFalse(db.cancelUncertainRetry(queued))
        assertTrue(db.compareOutbox(id, requeued.attempts, OutboxState.MANUAL_CLAIM))
        assertTrue(db.compareOutbox(id, OutboxState.MANUAL_CLAIM, OutboxState.MANUAL_HANDOFF))
        assertTrue(db.compareOutbox(id, OutboxState.MANUAL_HANDOFF, OutboxState.UNCERTAIN))
        assertFalse(db.armUncertainRetry(before, route))
        assertTrue(db.schedulableOutbox(account.id, 10, null).isEmpty())
        val current = checkNotNull(db.pending("outbox", id))
        val output = java.io.ByteArrayOutputStream()
        assertTrue(db.writeLegacyMailText("outbox", account.id, id, current.updatedMillis, output, allowNormal = true))
        assertTrue(output.toString("UTF-8").endsWith(before.body))
        assertTrue(db.armUncertainRetry(current, route))
        assertTrue(db.compareOutbox(id, OutboxState.MANUAL_RETRY, OutboxState.MANUAL_CLAIM))
        assertTrue(db.compareOutbox(id, OutboxState.MANUAL_CLAIM, OutboxState.MANUAL_HANDOFF))
        assertTrue(db.acceptOutbox(current, OutboxState.MANUAL_HANDOFF, account))
        assertFalse(db.armUncertainRetry(current, route))
    }

    @Test fun cancelDuringConnectionIsDurableButCannotCrossCarrierHandoff() {
        val account = MailAccount("account", "", "me@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        val route = SmtpRoute.from(account)
        val id = db.enqueueOutbox(sample().copy(smtpRoute = route), null).id
        val before = checkNotNull(db.pending("outbox", id))
        assertTrue(db.compareOutbox(id, 0, OutboxState.claim(0)))
        assertTrue(db.cancelOutbox(before))
        assertFalse(db.compareOutbox(id, OutboxState.claim(0), OutboxState.handoff(0)))
        val canceled = checkNotNull(db.pending("outbox", id))
        assertEquals(OutboxState.CANCELED, canceled.attempts)
        assertEquals(before.body, canceled.body)
        assertTrue(canceled.updatedMillis > before.updatedMillis)
        assertTrue(db.schedulableOutbox(account.id, 10, null).isEmpty())
        assertFalse(db.retryUnsent(canceled, SmtpRoute.from(account.copy(smtpPort = 587))))
        assertTrue(db.retryUnsent(canceled, route))
        assertFalse(db.cancelOutbox(before))
        val renewed = checkNotNull(db.pending("outbox", id))
        assertTrue(db.compareOutbox(id, 0, OutboxState.claim(0)))
        assertTrue(db.compareOutbox(id, OutboxState.claim(0), OutboxState.handoff(0)))
        assertFalse(db.cancelOutbox(renewed))
    }

    @Test fun sentVerificationIsAnExactDurableNonSendingState() {
        val account = MailAccount("account", "", "me@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        val route = SmtpRoute.from(account)
        val id = db.enqueueOutbox(sample().copy(smtpRoute = route), null).id
        assertTrue(db.compareOutbox(id, 0, OutboxState.UNCERTAIN))
        val uncertain = checkNotNull(db.pending("outbox", id))
        assertTrue(db.requestSentCheck(uncertain))
        val pending = checkNotNull(db.pending("outbox", id))
        assertEquals(OutboxState.VERIFY_PENDING, pending.attempts)
        assertEquals(listOf(id), db.schedulableOutbox(account.id, 10, null).map { it.id })
        assertFalse(db.armUncertainRetry(uncertain, route))
        assertFalse(db.cancelOutbox(pending))
        assertFalse(db.confirmSentOutbox(uncertain, OutboxState.VERIFY_PENDING, account))
        assertTrue(db.compareOutbox(id, OutboxState.VERIFY_PENDING, OutboxState.UNCERTAIN))
        val notFound = checkNotNull(db.pending("outbox", id))
        assertFalse(OutboxState.unsent(notFound.attempts))
        assertTrue(db.requestSentCheck(notFound))
        val next = checkNotNull(db.pending("outbox", id))
        assertFalse(db.confirmSentOutbox(next, OutboxState.VERIFY_PENDING, account.copy(id = "other")))
        assertTrue(db.confirmSentOutbox(next, OutboxState.VERIFY_PENDING, account))
        val filed = checkNotNull(db.pending("outbox", id))
        assertEquals(OutboxState.VERIFIED_SENT, filed.attempts)
        assertFalse(db.retryUnsent(filed, route))
        assertFalse(db.retryAcceptedFiling(filed))
        assertEquals(sample().body, filed.body)
    }

    @Test fun anotherEditorCannotQueueOrDeleteEvenAnIdenticalDraftThatWasResaved() {
        val id = db.savePending("drafts", sample())
        val before = checkNotNull(db.pending("drafts", id))
        db.validateDraftForSend(before, before)
        db.savePending("drafts", before.copy(body = "another editor"))
        db.savePending("drafts", before)
        val latest = checkNotNull(db.pending("drafts", id))
        assertTrue(latest.updatedMillis > before.updatedMillis)
        assertThrows(MailDb.StaleDraft::class.java) {
            db.enqueueOutbox(before.copy(body = "old editor"), "stale-token", before)
        }
        assertEquals(latest, db.pending("drafts", id))
        assertEquals(0, db.pendingCount("outbox"))
        assertFalse(db.hasFinishedComposer("stale-token"))
    }

    @Test fun vanishedDraftRollsBackTheQueueAndComposerMarker() {
        assertThrows(Exception::class.java) { db.enqueueOutbox(sample().copy(id = 123), "failed") }
        assertEquals(0, db.pendingCount("outbox"))
        assertFalse(db.hasQueuedComposer("failed"))
    }

    @Test fun responseOriginsOnlyMarkAcceptedExactSourcesAndSurviveRefresh() {
        val account = MailAccount("account", "", "me@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        fun envelope(generation: Long, stamp: Long) = ImapService.Envelope(
            9, "Sender", "sender@example.test", "Subject", 0L, false, false, false,
            uidValidity = generation, mailboxObservation = stamp)
        listOf("INBOX", "Archive").forEach { db.upsertEnvelope(account.id, it, envelope(52, 1)) }
        db.upsertEnvelope("other", "INBOX", envelope(52, 1))
        val source = checkNotNull(db.message(account.id, "INBOX", 9, 52))
        fun status() = checkNotNull(db.listRows(account.id, "INBOX").singleOrNull())
        fun queued(forwarded: Boolean): MailDb.Pending {
            val origin = ResponseOrigin.of(account, source, forwarded)
            val draft = db.savePending("drafts", sample().copy(responseOrigin = origin))
            val saved = checkNotNull(db.pending("drafts", draft))
            assertEquals(origin, saved.responseOrigin)
            val id = db.enqueueOutbox(saved, null, saved).id
            return checkNotNull(db.pending("outbox", id))
        }
        val unsent = queued(false)
        assertFalse(status().replied)
        assertFalse(status().forwarded)
        assertTrue(db.compareOutbox(unsent.id, 0, OutboxState.claim(0)))
        assertTrue(db.compareOutbox(unsent.id, OutboxState.claim(0), OutboxState.handoff(0)))
        assertTrue(db.compareOutbox(unsent.id, OutboxState.handoff(0), OutboxState.UNCERTAIN))
        assertFalse(status().replied)
        assertFalse(db.acceptOutbox(unsent, OutboxState.handoff(0), account))
        for (forwarded in listOf(false, true)) {
            val pending = queued(forwarded)
            assertTrue(db.compareOutbox(pending.id, 0, OutboxState.claim(0)))
            assertTrue(db.compareOutbox(pending.id, OutboxState.claim(0), OutboxState.handoff(0)))
            assertTrue(db.acceptOutbox(pending, OutboxState.handoff(0), account))
            assertTrue(db.removeOutbox(pending.id, OutboxState.ACCEPTED))
        }
        assertTrue(status().replied)
        assertTrue(status().forwarded)
        assertFalse(status().seen)
        db.upsertEnvelope(account.id, "INBOX", envelope(52, 2))
        assertTrue(status().replied && status().forwarded)
        assertFalse(checkNotNull(db.message(account.id, "Archive", 9, 52)).replied)
        assertFalse(checkNotNull(db.message("other", "INBOX", 9, 52)).forwarded)
        val old = queued(true)
        db.upsertEnvelope(account.id, "INBOX", envelope(53, 3))
        assertTrue(db.compareOutbox(old.id, 0, OutboxState.claim(0)))
        assertTrue(db.compareOutbox(old.id, OutboxState.claim(0), OutboxState.handoff(0)))
        assertTrue(db.acceptOutbox(old, OutboxState.handoff(0), account))
        assertFalse(status().replied || status().forwarded)
        db.upsertEnvelope(account.id, "INBOX", envelope(53, 4).copy(replied = true, forwarded = true))
        assertTrue(status().replied && status().forwarded) // native server flags also render
    }
}
