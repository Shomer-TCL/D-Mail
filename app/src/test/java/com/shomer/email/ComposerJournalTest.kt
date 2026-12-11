package com.shomer.email

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.widget.EditText
import android.widget.Button
import android.widget.TextView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.ComposeShareActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class ComposerJournalTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun recoversTextAndCaretAcrossActivityRecreation() {
        val acct = MailAccount("recovery", "", "mail@example.test", "unset",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, acct)
        val intent = Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, acct.id)
        val editor = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup()
        val body = editor.get().findViewById<EditText>(R.id.composeBody)
        body.setText("Recover this text")
        body.setSelection(4)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals("Recover this text", ComposerJournal(ctx).list(acct.id).single().draft.body)
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.DRAFTS, acct.id).isEmpty())
        val saved = Bundle()
        editor.pause().saveInstanceState(saved).stop().destroy()
        val restored = Robolectric.buildActivity(ComposeActivity::class.java, intent).create(saved)
        val field = restored.get().findViewById<EditText>(R.id.composeBody)
        assertEquals("Recover this text", field.text.toString())
        assertEquals(4, field.selectionStart)
        restored.destroy()
    }

    @Test fun removingJournalDoesNotRemoveAttachmentsOwnedBySavedDraft() {
        val journal = ComposerJournal(ctx)
        val key = ComposerJournal.newKey()
        val real = File(PendingMail.dir(ctx), "saved.txt").apply { writeText("old attachment") }
        val staged = journal.stage(key).apply { writeText("temporary edit") }
        val pending = MailDb.Pending(accountId = "saved", to = "", cc = "", subject = "", body = "",
            files = listOf(MailDb.PendingFile(real.path, real.name, "text/plain"),
                MailDb.PendingFile(staged.path, staged.name, "text/plain")))
        journal.put(ComposerJournal.Edit(key, "base", pending))
        assertEquals(pending.files, journal.get(key)?.draft?.files)
        journal.remove(key)
        assertNull(journal.get(key))
        assertFalse(staged.exists())
        assertEquals("old attachment", real.readText())
    }

    @Test fun copyChecksActualByteCountAndCancels() {
        val payload = ByteArray(20_000)
        val output = ByteArrayOutputStream()
        assertEquals(20_000L, ComposerJournal.copy(payload.inputStream(), output, 20_000))
        assertArrayEquals(payload, output.toByteArray())
        assertThrows(ComposerJournal.TooLarge::class.java) {
            ComposerJournal.copy(payload.inputStream(), ByteArrayOutputStream(), 19_999)
        }
        assertThrows(IllegalStateException::class.java) {
            ComposerJournal.copy(payload.inputStream(), ByteArrayOutputStream(), 20_000) { error("cancelled") }
        }
    }

    @Test fun missingAttachmentIsVisibleAndPreventsQueueing() {
        assumeTrue(FlavorConfig.ATTACHMENTS)
        val acct = MailAccount("missing-file", "", "missing@example.test", "unset",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, acct)
        val db = MailDb.get(ctx)
        val missing = File(PendingMail.dir(ctx), "missing.txt")
        val id = db.savePending(PendingMail.DRAFTS, MailDb.Pending(accountId = acct.id,
            to = "recipient@example.test", cc = "", subject = "Test", body = "Test",
            files = listOf(MailDb.PendingFile(missing.path, missing.name, "text/plain"))))
        val intent = Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, acct.id)
            .putExtra(ComposeActivity.EXTRA_DRAFT_ID, id)
        val editor = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup()
        assertTrue(editor.get().findViewById<TextView>(R.id.attachedLabel).text.toString().contains("missing.txt"))
        editor.get().findViewById<Button>(R.id.sendButton).performClick()
        assertTrue(db.pendingList(PendingMail.OUTBOX, acct.id).isEmpty())
        assertNotNull(db.pending(PendingMail.DRAFTS, id))
        editor.pause().stop().destroy()
    }

    @Test fun externalShareOnlyPassesExplicitTextAndVerifiedReadGrants() {
        val allowed = Uri.parse("content://example.test/allowed")
        val source = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            putExtra(Intent.EXTRA_TEXT, "Shared")
            putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, "unexpected")
            putExtra(ComposeActivity.EXTRA_DRAFT_ID, 12L)
            putExtra(ComposeActivity.EXTRA_TO, "someone@example.test")
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(allowed,
                Uri.parse("content://example.test/denied"), Uri.parse("file:///tmp/a")))
        }
        val sent = ComposeShareActivity.sanitise(ctx, source) { it == allowed }!!
        assertEquals("Shared", sent.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(allowed, sent.clipData!!.getItemAt(0).uri)
        assertEquals(1, sent.clipData!!.itemCount)
        for (key in listOf(ComposeActivity.EXTRA_ACCOUNT_ID, ComposeActivity.EXTRA_DRAFT_ID, ComposeActivity.EXTRA_TO))
            assertFalse(sent.hasExtra(key))
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, sent.flags)
    }
}
