package com.shomer.email

import android.content.Intent
import android.os.Looper
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ComposerDraftSave
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class ComposerDraftSaveTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun account(id: String) {
        AccountStore.save(ctx, MailAccount(id, "", "$id@example.test", "unset",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
    }

    private fun message(id: String) = MailDb.Pending(accountId = id, to = "test@example.test",
        cc = "", subject = "Subject", body = "Unsent text")

    @Test fun copyAndDraftCommitAreIndependentOfRecoveryFilesAndCannotBeRepeated() {
        val id = "draft-save-independent"
        account(id)
        val journal = ComposerJournal(ctx)
        val token = ComposerJournal.newKey()
        val file = journal.stage(token).apply { writeText("keep bytes") }
        val edit = ComposerJournal.Edit(token, "baseline", message(id).copy(
            files = listOf(MailDb.PendingFile(file.path, "notes.txt", "text/plain"))))
        val saved = ComposerDraftSave.persist(ctx, edit, listOf(file.length()), null) as ComposerDraftSave.Outcome.Saved
        val db = MailDb.get(ctx)
        assertTrue(db.hasFinishedComposer(token))
        assertNull(journal.get(token))
        val stored = checkNotNull(db.pending(PendingMail.DRAFTS, saved.draftId))
        assertEquals("keep bytes", File(stored.files.single().path).readText())
        assertNotEquals(file.path, stored.files.single().path)
        assertEquals(ComposerDraftSave.Outcome.Failed, ComposerDraftSave.persist(ctx, edit, listOf(10), null))
        assertEquals(1, db.pendingList(PendingMail.DRAFTS, id).size)
        assertTrue(db.pendingList(PendingMail.OUTBOX, id).isEmpty())
    }

    @Test fun failedAttachmentCopyLeavesExistingDraftAndRecoveryIntact() {
        val id = "draft-save-failed"
        account(id)
        val db = MailDb.get(ctx)
        val previous = message(id)
        val draftId = db.savePending(PendingMail.DRAFTS, previous)
        val old = checkNotNull(db.pending(PendingMail.DRAFTS, draftId))
        val journal = ComposerJournal(ctx)
        val token = ComposerJournal.newKey()
        val kept = journal.stage(token).apply { writeText("temporary source") }
        val missing = File(kept.parentFile!!, "missing")
        val edit = ComposerJournal.Edit(token, "baseline", old.copy(body = "New edits", files = listOf(
            MailDb.PendingFile(kept.path, "keep.txt", "text/plain"),
            MailDb.PendingFile(missing.path, "missing.txt", "text/plain")
        )))
        assertEquals(ComposerDraftSave.Outcome.MissingAttachment,
            ComposerDraftSave.persist(ctx, edit, listOf(kept.length(), 1), old))
        assertEquals(old, db.pending(PendingMail.DRAFTS, draftId))
        assertEquals("New edits", journal.get(token)?.draft?.body)
        assertEquals("temporary source", kept.readText())
        assertFalse(db.hasFinishedComposer(token))
        assertFalse(PendingMail.dir(ctx).listFiles().orEmpty().any { it.name.startsWith("draft-save-$token") })
    }

    @Test fun staleDraftEditorSavesAnotherCopyAndCannotDeleteTheNewerVersion() {
        val id = "draft-save-conflict"
        account(id)
        val db = MailDb.get(ctx)
        val original = db.savePending(PendingMail.DRAFTS, message(id))
        val base = checkNotNull(db.pending(PendingMail.DRAFTS, original))
        db.savePending(PendingMail.DRAFTS, base.copy(body = "Newer changes"))
        assertFalse(PendingMail.discardDraft(ctx, base))
        val another = ComposerJournal.Edit(ComposerJournal.newKey(), "baseline", base.copy(body = "Older editor changes"))
        val committed = ComposerDraftSave.persist(ctx, another, emptyList(), base) as ComposerDraftSave.Outcome.Saved
        assertTrue(committed.separately)
        assertNotEquals(original, committed.draftId)
        assertEquals("Newer changes", db.pending(PendingMail.DRAFTS, original)?.body)
        assertEquals("Older editor changes", db.pending(PendingMail.DRAFTS, committed.draftId)?.body)
    }

    @Test fun keypadBackSaveShowsProgressAndRotationDoesNotDuplicateTheDraft() {
        val id = "draft-save-ui"
        account(id)
        val intent = Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id)
        val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        val activity = controller.get()
        activity.findViewById<EditText>(R.id.composeBody).setText("Draft from Back")
        @Suppress("DEPRECATION")
        activity.onBackPressed()
        val menu = ShadowDialog.getLatestDialog() as AlertDialog
        val list = checkNotNull(menu.listView)
        list.performItemClick(list.adapter.getView(0, null, list), 0, list.adapter.getItemId(0))
        assertFalse(activity.findViewById<EditText>(R.id.composeBody).isEnabled)
        controller.recreate()
        val recreated = controller.get()
        var observed = false
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (recreated.isFinishing && MailDb.get(ctx).pendingList(PendingMail.DRAFTS, id).size == 1) {
                observed = true
                return@repeat
            }
            Thread.sleep(5)
        }
        assertTrue(observed)
        assertEquals("Draft from Back", MailDb.get(ctx).pendingList(PendingMail.DRAFTS, id).single().body)
    }
}
