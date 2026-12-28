package com.shomer.email

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.ComposeLaunchSeed
import com.shomer.email.ui.ComposeSeed
import com.shomer.email.ui.ReadActivity
import org.junit.Assert.*
import org.junit.Test

/** Real cached Reader -> Reply -> history choice -> Composer -> recovery journal.
 * Never opens a transport or sends mail. Shared fixture across all four editions. */
class ComposeHistoryDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun waitFor(label: String, check: () -> Boolean) {
        repeat(120) {
            if (check()) return
            Thread.sleep(100)
        }
        fail("Timed out: $label")
    }

    @Test fun newReplyKeepsCurrentAndThreeNewestWhileTypingAndLegacyDraftRemainIntact() {
        val id = "history-fixture-${System.nanoTime()}"
        val account = MailAccount(id, "History fixture", "mine@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, account)
        Settings.setSignature(ctx, id, "Synthetic signature")
        val folder = "INBOX"
        val validity = 7L
        val uid = 1L
        val stamp = ImapService.observationBarrier()
        val body = buildString {
            append("CURRENT MESSAGE EXACT\n")
            append("current narrative ".repeat(1000)).append("\n")
            for (depth in 1..6) {
                append(">".repeat(depth)).append(" HISTORY-").append(depth).append("-UNIQUE\n")
                append(">".repeat(depth)).append(" ").append("synthetic older content ".repeat(1500)).append("\n")
            }
        }
        val db = MailDb.get(ctx)
        assertTrue(db.observeMailbox(id, folder, validity, stamp))
        db.upsertEnvelope(id, folder, ImapService.Envelope(uid, "Synthetic", "sender@example.test", "Reply history fixture",
            1234L, true, false, false, uidValidity = validity, mailboxObservation = stamp,
            replyToAddresses = "", originalToAddresses = account.email, originalCcAddresses = "",
            messageId = "<history@example.test>"))
        db.saveBody(id, folder, uid, body, null, 0, "[]", validity)
        val originalDraft = "Saved editor text\n\n> HISTORY-1-UNIQUE\n> HISTORY-6-UNIQUE"
        val draftId = db.savePending(PendingMail.DRAFTS, MailDb.Pending(accountId = id,
            to = "sender@example.test", cc = "", subject = "Existing draft", body = originalDraft,
            replyQuoteOffset = "Saved editor text".length))
        val monitor = inst.addMonitor(ComposeActivity::class.java.name, null, false)
        val reader = inst.startActivitySync(Intent(ctx, ReadActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ReadActivity.EXTRA_FOLDER, folder).putExtra(ReadActivity.EXTRA_UID_VALIDITY, validity)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(uid))) as ReadActivity
        var composer: ComposeActivity? = null
        try {
            waitFor("actual reader and focus") {
                var ready = false
                inst.runOnMainSync {
                    ready = reader.hasWindowFocus() &&
                        reader.findViewById<TextView>(R.id.readSubject).text.toString() == "Reply history fixture"
                }
                ready
            }
            inst.runOnMainSync { reader.findViewById<Button>(R.id.replyButton).performClick() }
            val label = ctx.getString(R.string.compose_quote_keep_recent, 3)
            waitFor("history omission choice") {
                inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label).orEmpty()
                    .any { it.isVisibleToUser }
            }
            val choice = checkNotNull(inst.uiAutomation.rootInActiveWindow).findAccessibilityNodeInfosByText(label)
                .first { it.isVisibleToUser }
            var clickable: AccessibilityNodeInfo? = choice
            while (clickable != null && !clickable.isClickable) clickable = clickable.parent
            assertTrue("Select default recent history", clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            composer = inst.waitForMonitorWithTimeout(monitor, 15000) as? ComposeActivity
            val editor = checkNotNull(composer)
            waitFor("real composer loaded") {
                var ready = false
                inst.runOnMainSync { ready = editor.composerReady }
                ready
            }
            val token = checkNotNull(editor.intent.getStringExtra(ComposeLaunchSeed.EXTRA))
            val typed = "T".repeat(ComposeSeed.REPLY_ROOM_BYTES)
            inst.runOnMainSync {
                val field = editor.findViewById<EditText>(R.id.composeBody)
                field.text.insert(0, typed)
                assertTrue("Input filter must keep reply text", field.text.toString().startsWith(typed))
                assertTrue(field.text.toString().contains("Synthetic signature"))
            }
            val journal = ComposerJournal(ctx)
            waitFor("reply text and history durably journaled") {
                journal.get(token)?.draft?.body?.startsWith(typed) == true
            }
            journal.awaitWrites()
            val actual = checkNotNull(journal.get(token)?.draft?.body)
            assertTrue(actual.contains("CURRENT MESSAGE EXACT"))
            (1..3).forEach { assertTrue(actual.contains("HISTORY-$it-UNIQUE")) }
            (4..6).forEach { assertFalse(actual.contains("HISTORY-$it-UNIQUE")) }
            assertEquals(originalDraft, db.pending(PendingMail.DRAFTS, draftId)?.body)
            assertEquals(body, db.message(id, folder, uid, validity)?.bodyPlain)
        } finally {
            inst.removeMonitor(monitor)
            inst.runOnMainSync { composer?.finish(); reader.finish() }
            db.deletePending(PendingMail.DRAFTS, draftId)
            // Synthetic fixture cleanup only; no mailbox/server calls.
            composer?.intent?.getStringExtra(ComposeLaunchSeed.EXTRA)?.let { token ->
                val journal = ComposerJournal(ctx)
                journal.awaitWrites()
                journal.retire(token)
            }
            AccountStore.remove(ctx, id)
            db.clearMailboxCache(id, accountRemoved = true)
        }
    }
}
