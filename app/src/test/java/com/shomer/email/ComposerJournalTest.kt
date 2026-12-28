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
        val editor = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        val body = editor.get().findViewById<EditText>(R.id.composeBody)
        body.setText("Recover this text")
        body.setSelection(4)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        ComposerJournal(ctx).awaitWrites()
        assertEquals("Recover this text", ComposerJournal(ctx).list(acct.id).single().draft.body)
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.DRAFTS, acct.id).isEmpty())
        val saved = Bundle()
        editor.pause().saveInstanceState(saved).stop().destroy()
        val restored = Robolectric.buildActivity(ComposeActivity::class.java, intent).create(saved).awaitComposer()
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

    @Test fun competingEditorsOwnIndependentCopiesAndOnlyDurablyDetachedStagesAreReclaimed() {
        val journal = ComposerJournal(ctx)
        val real = File(PendingMail.dir(ctx), "shared.txt").apply { writeText("the saved bytes") }
        val source = MailDb.PendingFile(real.path, real.name, "text/plain")
        val one = ComposerJournal.newKey()
        val two = ComposerJournal.newKey()
        val firstOwner = Any()
        assertTrue(journal.claim(one, firstOwner))
        assertFalse(journal.claim(one, Any()))
        val a = journal.pinPending(listOf(source))
        val b = journal.pinPending(listOf(source))
        ComposerJournal.deletePendingFile(real)
        a.close()
        assertTrue(real.isFile)
        fun make(key: String): Pair<File, ComposerJournal.Edit> {
            val copy = journal.copyAttachment(key, 1024, { real.inputStream() }) {}
            val pending = MailDb.Pending(accountId = "two-editors", to = "", cc = "", subject = "", body = "",
                files = listOf(source.copy(path = copy.path)))
            val edit = ComposerJournal.Edit(key, "base", pending)
            journal.put(edit)
            journal.finishStage(key, copy)
            return copy to edit
        }
        val (first, firstRecord) = make(one)
        val (second, _) = make(two)
        b.close()
        assertFalse(real.exists())
        assertNotEquals(first.path, second.path)
        assertEquals("the saved bytes", first.readText())
        assertEquals("the saved bytes", second.readText())
        journal.put(firstRecord.copy(draft = firstRecord.draft.copy(files = emptyList())))
        assertFalse(first.exists())
        assertEquals("the saved bytes", second.readText())
        journal.release(one, firstOwner)
        assertTrue(journal.claim(one, Any()))
    }

    @Test fun rotatingOrDiscardingCannotUnlinkAnActiveOutboxFreeze() {
        val journal = ComposerJournal(ctx)
        val key = ComposerJournal.newKey()
        val editor = Any()
        assertTrue(journal.claim(key, editor))
        val bytes = journal.stage(key).apply { writeText("freeze me") }
        val file = MailDb.PendingFile(bytes.path, "attach.txt", "text/plain")
        journal.put(ComposerJournal.Edit(key, "baseline", MailDb.Pending(accountId = "freeze", to = "",
            cc = "", subject = "", body = "save me", files = listOf(file))))
        val inProgress = checkNotNull(journal.beginQueueFreeze(key, editor))
        assertSame(inProgress, journal.queueFreeze(key))
        journal.release(key, editor)
        val replacement = Any()
        assertFalse(journal.claim(key, replacement))
        journal.retire(key)
        journal.awaitWrites()
        assertEquals("freeze me", bytes.readText())

        journal.finishQueueFreeze(key, inProgress, queued = false)
        assertFalse(kotlinx.coroutines.runBlocking { inProgress.await() })
        assertTrue(journal.claim(key, replacement))
        assertEquals("save me", journal.get(key)?.draft?.body)

        val retried = checkNotNull(journal.beginQueueFreeze(key, replacement))
        journal.finishQueueFreeze(key, retried, queued = true)
        journal.awaitWrites()
        assertFalse(bytes.exists())
        assertNull(journal.get(key))
        journal.release(key, replacement)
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
        val editor = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        assertTrue(editor.get().findViewById<TextView>(R.id.attachedLabel).text.toString().contains("missing.txt"))
        editor.get().findViewById<Button>(R.id.sendButton).performClick()
        assertTrue(db.pendingList(PendingMail.OUTBOX, acct.id).isEmpty())
        assertNotNull(db.pending(PendingMail.DRAFTS, id))
        editor.pause().stop().destroy()
    }

    @Test fun sharedBodyAndAccountSignatureAppearTogetherAfterRecreation() {
        assumeTrue(FlavorConfig.ATTACHMENTS)
        val acct = MailAccount("share-signature", "", "share@example.test", "unset",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, acct)
        Settings.setSignature(ctx, acct.id, "Chosen sender's signature")
        val incoming = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "Shared text")
        val intent = checkNotNull(ComposeShareActivity.sanitise(ctx, incoming) { false })
            .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, acct.id)
        val first = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        val expected = "Shared text\n\n-- \nChosen sender's signature"
        assertEquals(expected, first.get().findViewById<EditText>(R.id.composeBody).text.toString())
        val state = Bundle()
        first.pause().saveInstanceState(state).stop().destroy()
        val second = Robolectric.buildActivity(ComposeActivity::class.java, intent).create(state).awaitComposer()
        assertEquals(expected, second.get().findViewById<EditText>(R.id.composeBody).text.toString())
        second.destroy()
    }

    @Test fun longPrivateShareHandoffKeepsSignatureAndRetiresAfterRecovery() {
        assumeTrue(FlavorConfig.ATTACHMENTS)
        val acct = MailAccount("long-share-seed", "", "owner@example.test", "unset",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, acct)
        Settings.setSignature(ctx, acct.id, "Long share signature")
        val source = "Long synthetic share 😀\n".repeat(5000)
        val seeds = com.shomer.email.ui.ShareTextSeed(ctx)
        val token = checkNotNull(seeds.stage(acct, source))
        assertEquals(source, seeds.load(token, acct))
        assertNull(seeds.load(token, acct.copy(id = "other-account")))
        val intent = Intent(ctx, ComposeActivity::class.java).setAction(Intent.ACTION_SEND)
            .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, acct.id)
            .putExtra(com.shomer.email.ui.ShareTextSeed.EXTRA, token)
        val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        try {
            assertEquals(source + "\n\n-- \nLong share signature", controller.get().findViewById<EditText>(R.id.composeBody).text.toString())
            ComposerJournal(ctx).awaitWrites()
            awaitComposeCondition("private share seed not retired after durable editor") { seeds.load(token, acct) == null }
        } finally { controller.pause().stop().destroy(); seeds.retire(token) }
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
