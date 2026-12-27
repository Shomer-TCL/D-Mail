package com.shomer.email

import android.content.Intent
import com.shomer.email.db.MailDb
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.SentCopy
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class AccountRemovalTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun account(id: String) = MailAccount(id, "", "$id@example.test", "unset",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)
    private fun message(id: String) = MailDb.Pending(accountId = id, to = "recipient@example.test",
        cc = "", subject = "Keep this", body = "Unsent text")

    @Test fun refusalPreservesSavedFilesOutboxAndRecoveredEdits() {
        val target = account("protected")
        val other = account("other")
        AccountStore.save(ctx, target)
        AccountStore.save(ctx, other)
        val db = MailDb.get(ctx)
        val file = File(PendingMail.dir(ctx), "attachment.txt").apply { writeText("keep") }
        val draft = message(target.id).copy(files = listOf(MailDb.PendingFile(file.path, file.name, "text/plain")))
        val draftId = db.savePending(PendingMail.DRAFTS, draft)
        db.savePending(PendingMail.DRAFTS, message(other.id))
        val queue = AccountRemoval.enqueue(ctx, message(target.id), null).id
        assertTrue(db.compareOutbox(queue, 0, OutboxState.handoff(0)))
        val key = ComposerJournal.newKey()
        ComposerJournal(ctx).put(ComposerJournal.Edit(key, "unchanged", message(target.id)))

        assertEquals(AccountRemoval.Result.Blocked(1, 1, 1, 0), AccountRemoval.tryRemove(ctx, target.id))
        assertEquals(target, AccountStore.get(ctx, target.id))
        assertEquals("keep", file.readText())
        assertEquals(draft.body, db.pending(PendingMail.DRAFTS, draftId)?.body)
        assertEquals(OutboxState.handoff(0), db.pending(PendingMail.OUTBOX, queue)?.attempts)
        assertNotNull(ComposerJournal(ctx).get(key))
    }

    @Test fun activeComposerBlocksRemovalAndLateQueueCannotResurrectRemovedAccount() {
        val target = account("active")
        val other = account("neighbor")
        AccountStore.save(ctx, target)
        AccountStore.save(ctx, other)
        val db = MailDb.get(ctx)
        assertTrue(db.observeMailbox(target.id, "INBOX", 9L, 1L))
        assertTrue(db.observeMailbox(other.id, "INBOX", 10L, 1L))
        val editor = Robolectric.buildActivity(ComposeActivity::class.java,
            Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, target.id)).setup().awaitComposer()
        try {
            assertEquals(AccountRemoval.Result.Blocked(0, 0, 0, 1), AccountRemoval.tryRemove(ctx, target.id))
        } finally { editor.pause().stop().destroy() }
        assertEquals(AccountRemoval.Result.Removed, AccountRemoval.tryRemove(ctx, target.id))
        assertNull(AccountStore.get(ctx, target.id))
        assertEquals(other, AccountStore.get(ctx, other.id))
        assertEquals(0L, db.mailboxUidValidity(target.id, "INBOX"))
        assertEquals(10L, db.mailboxUidValidity(other.id, "INBOX"))
        assertThrows(IllegalStateException::class.java) { AccountRemoval.enqueue(ctx, message(target.id), null) }
        assertEquals(0 to 0, db.unsentCounts(target.id))
        assertTrue(AccountStore.pendingRemovals(ctx).isEmpty()) // normal route runs cleanup immediately
        assertFalse(db.observeMailbox(target.id, "INBOX", 9L, 1L))
    }

    @Test fun aStaleJournalAlreadyCommittedToOutboxDoesNotBlockForever() {
        val target = account("old-journal")
        AccountStore.save(ctx, target)
        val key = ComposerJournal.newKey()
        ComposerJournal(ctx).put(ComposerJournal.Edit(key, "unchanged", message(target.id)))
        val queued = AccountRemoval.enqueue(ctx, message(target.id), key)
        MailDb.get(ctx).deletePending(PendingMail.OUTBOX, queued.id)
        assertEquals(AccountRemoval.Result.Removed, AccountRemoval.tryRemove(ctx, target.id))
        assertNull(ComposerJournal(ctx).get(key)) // only this transactionally completed recovery
    }
    @Test fun staleCredentialsAndRemovedIdRejectLateCacheCommits() {
        val target = account("late")
        AccountStore.save(ctx, target)
        val edited = target.copy(password = "updated-fixture-password")
        assertTrue(AccountRemoval.saveValidatedAccount(ctx, edited, target))
        assertNull(AccountRemoval.withCurrentAccount(ctx, target) { error("Stale credentials committed") })
        assertEquals(7, AccountRemoval.withCurrentAccount(ctx, edited) { 7 })
        assertEquals(AccountRemoval.Result.Removed, AccountRemoval.tryRemove(ctx, edited.id))
        assertNull(AccountRemoval.withCurrentAccount(ctx, edited) { error("Removed account committed") })
        assertFalse(MailDb.get(ctx).observeMailbox(edited.id, "INBOX", 77L, 1L))
    }

    @Test fun retriesExactInterruptedCleanupWithoutRemovingNeighborState() {
        val old = account("old")
        val other = account("other")
        AccountStore.save(ctx, old)
        AccountStore.save(ctx, other)
        val db = MailDb.get(ctx)
        assertTrue(db.observeMailbox(old.id, "INBOX", 9L, 1L))
        assertTrue(db.observeMailbox(other.id, "INBOX", 10L, 1L))
        Settings.setSignature(ctx, old.id, "Old signature")
        Settings.setSignature(ctx, other.id, "Keep signature")
        Settings.setNotifyAccountIds(ctx, setOf(old.id, other.id))
        Settings.setLastRefresh(ctx, old.id, "INBOX")
        val folderPrefs = ctx.getSharedPreferences("imap_folder_choices", 0)
        assertTrue(folderPrefs.edit().putString(old.id, "old").putString(other.id, "keep").commit())
        // Simulated process interruption after the credential removal commit.
        AccountStore.remove(ctx, old.id)
        assertEquals(setOf(old.id), AccountStore.pendingRemovals(ctx))
        assertEquals(9L, db.mailboxUidValidity(old.id, "INBOX"))
        assertTrue(AccountRemoval.retryCleanup(ctx))
        assertTrue(AccountStore.pendingRemovals(ctx).isEmpty())
        assertEquals(0L, db.mailboxUidValidity(old.id, "INBOX"))
        assertEquals(10L, db.mailboxUidValidity(other.id, "INBOX"))
        assertEquals("", Settings.signature(ctx, old.id))
        assertEquals("Keep signature", Settings.signature(ctx, other.id))
        assertEquals(setOf(other.id), Settings.notifyAccountIds(ctx))
        assertEquals(0L, Settings.lastRefresh(ctx, old.id, "INBOX"))
        assertNull(folderPrefs.getString(old.id, null))
        assertEquals("keep", folderPrefs.getString(other.id, null))
    }

    @Test fun filingKeepsAccountUntilSuccessfulServerResultAndPreventsSimultaneousDiscard() {
        val target = account("filing")
        AccountStore.save(ctx, target)
        val file = File(SentCopy.dir(ctx), "${target.id}__test.eml").apply {
            writeText("Subject: Exact subject\r\n\r\nMessage already sent")
        }
        val selected = SentCopy.localCopies(ctx, target.id).single()
        assertEquals("Exact subject", selected.subject)
        assertFalse(SentCopy.runOnce(ctx, { false }, { target }) { _, active ->
            assertEquals(file, active)
            assertEquals(AccountRemoval.Result.Blocked(0, 0, 0, 0, 1), AccountRemoval.tryRemove(ctx, target.id))
            assertEquals(SentCopy.Discard.BUSY, SentCopy.discardLocalCopy(ctx, target.id, selected))
            assertEquals(target, AccountStore.get(ctx, target.id))
            ImapService.SentCopy.SAVED
        })
        assertFalse(file.exists())
        assertEquals(AccountRemoval.Result.Removed, AccountRemoval.tryRemove(ctx, target.id))
    }

    @Test fun discardTouchesOnlyExactFailedCopyNotNeighborOrAcceptedOutboxTransfer() {
        val target = account("target-copy")
        val other = account("other-copy")
        AccountStore.save(ctx, target)
        AccountStore.save(ctx, other)
        val outbox = AccountRemoval.enqueue(ctx, message(target.id), null).id
        val db = MailDb.get(ctx)
        assertTrue(db.compareOutbox(outbox, 0, OutboxState.ACCEPTED))
        val transfer = File(SentCopy.dir(ctx), "${target.id}__outbox-$outbox.eml").apply { writeText("Stage") }
        val chosen = File(SentCopy.dir(ctx), "${target.id}__orphan.eml").apply { writeText("Old") }
        val neighbor = File(SentCopy.dir(ctx), "${other.id}__orphan.eml").apply { writeText("Other") }
        // The accepted row owns its staged MIME, so the legacy Sent-copy
        // list must not duplicate the row. Even an exact old selection is busy.
        assertFalse(SentCopy.localCopies(ctx, target.id).any { it.name == transfer.name })
        assertFalse(SentCopy.localCopiesPage(ctx, target.id, 24, null).any { it.name == transfer.name })
        val staged = SentCopy.LocalCopy(transfer.name, transfer.lastModified(), transfer.length(), "", false)
        assertEquals(SentCopy.Discard.BUSY, SentCopy.discardLocalCopy(ctx, target.id, staged))
        assertNull(SentCopy.withLocalCopy(ctx, target.id, staged) { it.readText() })
        assertFalse(SentCopy.retryLocalCopy(ctx, target.id, staged))
        val selection = SentCopy.localCopies(ctx, target.id).single { it.name == chosen.name }
        chosen.writeText("Changed length")
        assertEquals(SentCopy.Discard.CHANGED, SentCopy.discardLocalCopy(ctx, target.id, selection))
        val marker = File(SentCopy.dir(ctx), "${chosen.name}.attempts").apply { writeText(SentCopy.MAX_RUNS.toString()) }
        val failed = SentCopy.localCopies(ctx, target.id).single { it.name == chosen.name }
        assertTrue(failed.failed)
        assertEquals(AccountRemoval.Result.Blocked(0, 1, 0, 0, 2), AccountRemoval.tryRemove(ctx, target.id))
        assertEquals(SentCopy.Discard.REMOVED, SentCopy.discardLocalCopy(ctx, target.id, failed))
        assertFalse(chosen.exists())
        assertFalse(marker.exists())
        assertEquals("Other", neighbor.readText())
        assertEquals("Stage", transfer.readText())
        assertEquals(OutboxState.ACCEPTED, db.pending("outbox", outbox)?.attempts)
        assertEquals("Unsent text", db.pending("outbox", outbox)?.body)
    }
}
