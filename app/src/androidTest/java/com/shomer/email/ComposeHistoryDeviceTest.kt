package com.shomer.email

import android.content.Intent
import android.view.KeyEvent
import android.os.SystemClock
import com.shomer.email.input.SoftKeys
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ListView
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

/** Cached Reader -> direct Reply/Reply all/Forward -> Composer -> recovery journal.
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

    @Test fun newReplyKeepsCurrentAndThreeNewestWhileTypingAndLegacyDraftRemainIntact() = verifyDirect("reply")
    @Test fun replyAllOpensDirectlyAfterSelectingReaderAction() = verifyDirect("all")
    @Test fun forwardOpensDirectlyAfterSelectingReaderAction() = verifyDirect("forward")

    private fun press(code: Int) {
        val down = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0))
        Thread.sleep(60)
        inst.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0))
        inst.waitForIdleSync()
    }

    private fun <T> ui(block: () -> T): T {
        var value: T? = null
        var failure: Throwable? = null
        inst.runOnMainSync {
            try { value = block() } catch (t: Throwable) { failure = t }
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    /** Inspect the native focused window on our API 30 QA device, then navigate
     * entirely by physical D-pad presses. Do not click an accessibility proxy:
     * its row can exist before the real list acquires focus or while detached. */
    private fun chooseReaderAction(label: String) {
        val replyAll = ctx.getString(R.string.action_reply_all)
        val forward = ctx.getString(R.string.action_forward)
        fun menuList(): ListView? = WindowInspector.getGlobalWindowViews().asSequence()
            .flatMap(::views).filterIsInstance<ListView>().firstOrNull { list ->
                list.isShown && list.hasWindowFocus() && list.adapter?.let { adapter ->
                    val labels = (0 until adapter.count).map { adapter.getItem(it).toString() }
                    replyAll in labels && forward in labels
                } == true
            }
        data class Selection(val target: Int, val selected: Int, val focused: Boolean,
                             val focusOnButton: Boolean, val rowShown: Boolean, val rowEnabled: Boolean)
        fun state(): Selection? = ui {
            menuList()?.let { list ->
                val adapter = list.adapter
                Selection((0 until adapter.count).indexOfFirst { adapter.getItem(it).toString() == label },
                    list.selectedItemPosition, list.hasFocus(),
                    list.rootView.findFocus() is Button,
                    list.selectedView?.isShown == true, list.selectedView?.isEnabled == true)
            }
        }
        waitFor("focused native reader action window ($label)") { state() != null }
        repeat(12) {
            val before = checkNotNull(state()) { "Reader action window disappeared while choosing $label" }
            assertTrue("Requested native row exists: $label ($before)", before.target >= 0)
            if (before.focused && before.selected == before.target) {
                waitFor("selected reader action visibly ready ($label)") {
                    state()?.let { it.focused && it.selected == it.target && it.rowShown && it.rowEnabled } == true
                }
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                return
            }
            val key = when {
                !before.focused && before.focusOnButton -> KeyEvent.KEYCODE_DPAD_UP
                !before.focused || before.selected < before.target -> KeyEvent.KEYCODE_DPAD_DOWN
                before.selected > before.target -> KeyEvent.KEYCODE_DPAD_UP
                else -> error("No physical navigation from $before to reader action $label")
            }
            press(key)
        }
        fail("Could not focus native reader action $label: ${state()}")
    }

    private fun verifyDirect(action: String) {
        val priorMode = SoftKeys.mode(ctx)
        val priorCodes = SoftKeys.customCodes(ctx)
        SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        SoftKeys.setMode(ctx, "custom")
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
            replyToAddresses = "", originalToAddresses = account.email, originalCcAddresses = "other@example.test",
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
            if (action == "reply") {
                press(KeyEvent.KEYCODE_SOFT_RIGHT) // the real physical Reply softkey
            } else {
                press(KeyEvent.KEYCODE_SOFT_LEFT) // the existing Actions menu
                val label = ctx.getString(if (action == "all") R.string.action_reply_all else R.string.action_forward)
                chooseReaderAction(label)
            }
            // Nothing else is clicked or dismissed. A quote-history or warning
            // dialog here would block the activity monitor and fail this test.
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
                if (action != "forward") {
                    assertTrue("Reply starts ready to type", field.hasFocus())
                    assertEquals(0, field.selectionStart)
                }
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
            val pending = checkNotNull(journal.get(token)?.draft)
            assertEquals(if (action == "all") "other@example.test" else "", pending.cc)
            assertEquals(if (action == "forward") "" else "sender@example.test", pending.to)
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
            if (priorCodes == null) SoftKeys.prefs(ctx).edit().remove("softLeftCode").remove("softRightCode").apply()
            else SoftKeys.setCustomCodes(ctx, priorCodes.first, priorCodes.second)
            SoftKeys.setMode(ctx, priorMode)
        }
    }
}
