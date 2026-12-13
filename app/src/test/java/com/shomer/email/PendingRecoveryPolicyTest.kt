package com.shomer.email

import com.shomer.email.db.MailDb
import com.shomer.email.mail.DraftMirrorJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.PendingTextBudget
import com.shomer.email.mail.SentCopy
import com.shomer.email.mail.SmtpRoute
import com.shomer.email.mail.chooseDraftFolder
import com.shomer.email.mail.chooseSentFolder
import com.shomer.email.security.AccountStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class PendingRecoveryPolicyTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val db get() = MailDb.get(ctx)
    private fun account(id: String = "smtp-test") = MailAccount(id, "Private", "$id@example.invalid", "first",
        "imap.gmail.com", 993, true, "relay.example.invalid", 587, false)
    private fun draft(account: MailAccount = account()) = MailDb.Pending(accountId = account.id,
        to = "first@example.invalid", cc = "", subject = "Draft", body = "Saved locally")

    @Test fun reviewedRouteHoldsWithoutDestroyingOriginalDraftWhenDetailsChange() {
        val original = account()
        val reviewed = SmtpRoute.from(original)
        assertEquals(reviewed, SmtpRoute.from(original.copy(password = "refreshed", displayName = "changed")))
        assertNotEquals(reviewed, SmtpRoute.from(original.copy(smtpPort = 465, smtpSsl = true)))
        assertNotEquals(reviewed, SmtpRoute.from(original.copy(smtpUsername = "alternate@example.invalid")))
        AccountStore.save(ctx, original.copy(smtpHost = "new-relay.example.invalid"))
        val id = db.savePending(PendingMail.DRAFTS, draft(original))
        val expected = requireNotNull(db.pending(PendingMail.DRAFTS, id))
        assertTrue(runCatching { PendingMail.queue(ctx, expected, "changed-route", expected, reviewed) }.isFailure)
        assertEquals(expected, db.pending(PendingMail.DRAFTS, id))
        assertEquals(0, db.pendingCount(PendingMail.OUTBOX, original.id))
        assertFalse(db.hasFinishedComposer("changed-route"))
    }

    @Test fun acceptedCopiesAreStagedEvenForGoogleImapAndMissingCredentials() {
        val mixed = account("mixed")
        val google = account("google").copy(smtpHost = "smtp.gmail.com", smtpPort = 465, smtpSsl = true)
        val raw = File(ctx.filesDir, "accepted-message.eml").apply { writeText("exact accepted bytes") }
        assertTrue(SentCopy.stageOutbox(ctx, mixed.id, 31L, raw, SmtpRoute.from(mixed)))
        assertTrue(SentCopy.stageOutbox(ctx, google.id, 32L, raw, SmtpRoute.from(google)))
        assertFalse(SentCopy.stageOutbox(ctx, "missing", 33L, File(ctx.filesDir, "does-not-exist"), ""))
        assertFalse(SentCopy.runOnce(ctx, { false }, { null }) { _, _ -> error("No account; cannot file") })
        assertEquals("exact accepted bytes", File(SentCopy.dir(ctx), "mixed__outbox-31.eml").readText())
        assertEquals("exact accepted bytes", File(SentCopy.dir(ctx), "google__outbox-google-32.eml").readText())
        assertEquals(1, SentCopy.status(ctx, google.id).failed)
    }

    @Test fun clearingALocalDraftPersistsOnlyItsExactRemoteCleanupTarget() {
        val first = draft().copy(serverUid = 43L, serverFolder = "Drafts", serverUidValidity = 88L)
        val id = db.savePending(PendingMail.DRAFTS, first)
        val row = requireNotNull(db.pending(PendingMail.DRAFTS, id))
        assertNotNull(db.removeDraft(id, row))
        val item = db.draftCleanup(first.accountId).single()
        assertEquals(43L, item.uid)
        assertEquals("Drafts", item.folder)
        assertEquals(88L, item.validity)
        db.updateDraftCleanup(item, DraftMirrorJournal.GENERATION_CHANGED)
        assertEquals(DraftMirrorJournal.GENERATION_CHANGED, db.draftCleanup(first.accountId).single().status)
        assertTrue(db.draftCleanup(first.accountId, waitingOnly = true).isEmpty())
        db.retryDraftCleanup(first.accountId)
        assertEquals(1, db.draftCleanup(first.accountId, waitingOnly = true).size)
        assertNull(db.pending(PendingMail.DRAFTS, id))
    }

    @Test fun accountRemovalWaitsForKnownRemoteCopyAndOnlyAcknowledgesTheReviewedRecord() {
        val first = account("cleanup-removal")
        AccountStore.save(ctx, first)
        val known = MailDb.DraftCleanup(first.id, "Drafts", 9L, 12L, DraftMirrorJournal.GENERATION_CHANGED)
        db.rememberDraftCleanup(known)
        assertEquals(1, (com.shomer.email.mail.AccountRemoval.tryRemove(ctx, first.id)
            as com.shomer.email.mail.AccountRemoval.Result.Blocked).draftCleanups)
        db.updateDraftCleanup(known, DraftMirrorJournal.UNCONFIRMED)
        db.dismissDraftCleanup(listOf(known))
        assertEquals(1, db.draftCleanupCount(first.id))
        val reviewed = db.draftCleanup(first.id).single()
        db.dismissDraftCleanup(listOf(reviewed))
        assertEquals(0, db.draftCleanupCount(first.id))
        assertNotNull(AccountStore.get(ctx, first.id))
        assertTrue(com.shomer.email.mail.AccountRemoval.tryRemove(ctx, first.id)
            !is com.shomer.email.mail.AccountRemoval.Result.Blocked)
        assertNull(AccountStore.get(ctx, first.id))
    }

    @Test fun oversizedLegacyContentIsHeldIntactAndDoesNotFillCursorWindow() {
        val id = db.savePending(PendingMail.DRAFTS, draft(account("legacy-body-only")))
        val body = "x".repeat(PendingTextBudget.MAX_BODY_BYTES + 10)
        db.writableDatabase.execSQL("UPDATE drafts SET body=? WHERE id=?", arrayOf(body, id))
        val row = requireNotNull(db.pending(PendingMail.DRAFTS, id))
        assertTrue(row.tooLarge)
        assertTrue(row.body.isEmpty())
        assertTrue(db.pendingLabels(PendingMail.DRAFTS, row.accountId, 2).single().tooLarge)
        assertNull(db.removeDraft(id, row))
        assertFalse(PendingTextBudget.accepts(draft().copy(body = body)))
        db.readableDatabase.rawQuery("SELECT length(body) FROM drafts WHERE id=?", arrayOf(id.toString())).use {
            assertTrue(it.moveToFirst())
            assertEquals(body.length, it.getInt(0))
        }
    }

    @Test fun legacyExportKeepsAllUtf8BytesAndRejectsDifferentAccountOrRevision() {
        val value = draft(account("legacy-export-only")).copy(subject = "Saved Subject", files = listOf(
            MailDb.PendingFile("/private/no-export", "private", "image/png")))
        val id = db.savePending(PendingMail.DRAFTS, value)
        // UTF-8 sequences deliberately cross multiple 8 KiB boundaries.
        val oversized = "x".repeat(8190) + "𐍈é".repeat(70_000) + "last line\nnext line"
        db.writableDatabase.execSQL("UPDATE drafts SET body=? WHERE id=?", arrayOf(oversized, id))
        val revision = requireNotNull(db.pending(PendingMail.DRAFTS, id)).updatedMillis
        val output = java.io.ByteArrayOutputStream()
        assertFalse(db.writeLegacyMailText(PendingMail.DRAFTS, "wrong", id, revision, output))
        assertFalse(db.writeLegacyMailText(PendingMail.DRAFTS, value.accountId, id, revision + 1, output))
        assertEquals(0, output.size())
        assertTrue(db.writeLegacyMailText(PendingMail.DRAFTS, value.accountId, id, revision, output))
        val exported = output.toByteArray().decodeToString(throwOnInvalidSequence = true)
        assertTrue(exported.contains("Subject: Saved Subject"))
        assertEquals(oversized, exported.substringAfter("\n\n"))
        assertFalse(exported.contains("/private/no-export"))
        assertTrue(requireNotNull(db.pending(PendingMail.DRAFTS, id)).tooLarge)
    }

    @Test fun onlyUnambiguousExactDraftFolderCanBeChosen() {
        assertEquals("INBOX/Drafts", chooseDraftFolder(emptyList(), listOf("Shared/Drafts", "Team Drafts", "INBOX/Drafts")))
        assertNull(chooseDraftFolder(emptyList(), listOf("Shared/Drafts", "Draft Archives")))
        assertNull(chooseDraftFolder(emptyList(), listOf("Drafts", "INBOX/Drafts")))
        assertNull(chooseDraftFolder(listOf("Drafts", "Alternate"), listOf("Drafts")))
        assertEquals("Mailbox/Drafts", chooseDraftFolder(listOf("Mailbox/Drafts"), listOf("Drafts")))
    }

    @Test fun sendCopyCannotSelectAnAmbiguousOrSharedFolderByBasename() {
        assertNull(chooseSentFolder(emptyList(), listOf("Shared/Sent", "Team Sent")))
        assertNull(chooseSentFolder(emptyList(), listOf("Sent", "INBOX.Sent")))
        assertNull(chooseSentFolder(listOf("Sent", "Another/Sent"), listOf("Sent")))
        assertEquals("Sent Items", chooseSentFolder(emptyList(), listOf("Shared/Sent", "Sent Items")))
        assertEquals("Localized Sent", chooseSentFolder(listOf("Localized Sent"), listOf("Shared/Sent")))
    }
}
