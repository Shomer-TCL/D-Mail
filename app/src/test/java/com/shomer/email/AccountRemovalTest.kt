package com.shomer.email

import android.content.Intent
import com.shomer.email.db.MailDb
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.PendingMail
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
            Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, target.id)).setup()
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
    }

    @Test fun aStaleJournalAlreadyCommittedToOutboxDoesNotBlockForever() {
        val target = account("old-journal")
        AccountStore.save(ctx, target)
        val key = ComposerJournal.newKey()
        ComposerJournal(ctx).put(ComposerJournal.Edit(key, "unchanged", message(target.id)))
        val queued = AccountRemoval.enqueue(ctx, message(target.id), key)
        MailDb.get(ctx).deletePending(PendingMail.OUTBOX, queued.id)
        assertEquals(AccountRemoval.Result.Removed, AccountRemoval.tryRemove(ctx, target.id))
        assertNotNull(ComposerJournal(ctx).get(key)) // no broad file deletion
    }
}
