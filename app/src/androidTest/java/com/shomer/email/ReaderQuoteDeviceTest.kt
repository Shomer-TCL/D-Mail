package com.shomer.email

import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import com.shomer.email.ui.SafeWebView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Keypad exercise for the project's 240x320 device lane. No server or real mail is used. */
@RunWith(AndroidJUnit4::class)
class ReaderQuoteDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun waitFor(label: String, predicate: () -> Boolean) {
        repeat(80) {
            if (predicate()) return
            Thread.sleep(150)
        }
        fail("Timed out: $label")
    }

    private fun nodes(text: String): List<AccessibilityNodeInfo> =
        inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text).orEmpty()

    private fun key(code: Int) {
        inst.sendKeyDownUpSync(code)
        inst.waitForIdleSync()
    }

    @Test fun keypadLoadsOlderQuotesWithoutReturningToTopAndOriginalOptionRestoresBody() {
        val id = "quote-fixture-${System.nanoTime()}"
        val folder = "INBOX"
        val uid = 1L
        val validity = 7L
        val more = ctx.getString(R.string.read_load_more_quotes)
        val original = ctx.getString(R.string.read_show_original_quotes)
        val compact = ctx.getString(R.string.read_show_compact_quotes)
        val body = buildString {
            append("Current synthetic message\n")
            for (depth in 1..5) {
                append(">".repeat(depth - 1)).append(if (depth > 1) " " else "")
                append("On day $depth, Sender $depth wrote:\n")
                repeat(5) { append(">".repeat(depth)).append(" History $depth paragraph $it\n") }
            }
        }
        AccountStore.save(ctx, MailAccount(id, "Quote fixture", "fixture@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        val db = MailDb.get(ctx)
        db.observeMailbox(id, folder, validity, uid)
        db.upsertEnvelope(id, folder, ImapService.Envelope(uid, "Fixture", "sender@example.test",
            "Quote fixture", 1_700_000_000_000, true, false, false,
            uidValidity = validity, mailboxObservation = uid))
        db.saveBody(id, folder, uid, body, null, 0, "[]", validity)
        val activity = inst.startActivitySync(Intent(ctx, ReadActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ReadActivity.EXTRA_FOLDER, folder)
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, validity)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(uid))) as ReadActivity
        try {
            val web = activity.findViewById<SafeWebView>(R.id.bodyView)
            fun offset(): Int {
                var result = 0
                inst.runOnMainSync { result = web.scrollY }
                return result
            }
            fun bodyFocused(): Boolean {
                var result = false
                inst.runOnMainSync { result = web.hasFocus() }
                return result
            }
            waitFor("compact page and action") { nodes(more).isNotEmpty() && bodyFocused() }
            assertTrue(nodes("History 4 paragraph 0").isEmpty())
            // Navigate using the hardware-equivalent direction keys, never injecting JS.
            for (i in 0 until 100) {
                if (nodes(more).any { it.isFocused && it.isVisibleToUser }) break
                key(KeyEvent.KEYCODE_DPAD_DOWN)
            }
            assertTrue("Load 3 more is a real keypad focus stop",
                nodes(more).any { it.isFocused && it.isVisibleToUser })
            val old = offset()
            assertTrue("Fixture scrolled down before expansion", old > 0)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("older quoted messages") { nodes("History 5 paragraph 0").isNotEmpty() }
            waitFor("same reading position, not top") { offset() >= old - web.height / 2 && bodyFocused() }
            assertTrue(nodes(more).isEmpty())

            inst.runOnMainSync { activity.findViewById<android.view.View>(R.id.deleteButton).performClick() }
            waitFor("Show original action") { nodes(original).isNotEmpty() }
            assertTrue(nodes(original).first().performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitFor("original changed view") { nodes(">>>>> History 5 paragraph 0").isNotEmpty() }
            inst.runOnMainSync { activity.findViewById<android.view.View>(R.id.deleteButton).performClick() }
            waitFor("Show compact quotes action") { nodes(compact).isNotEmpty() }
            assertTrue(nodes(compact).first().performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitFor("compact restored") { nodes("History 5 paragraph 0").isNotEmpty() }
            assertEquals("Reading never edits stored body", body,
                db.message(id, folder, uid, validity)?.bodyPlain)
        } finally {
            inst.runOnMainSync { activity.finish() }
            AccountStore.remove(ctx, id)
        }
    }
}
