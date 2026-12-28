package com.shomer.email

import android.content.Intent
import android.widget.TextView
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
import java.util.concurrent.atomic.AtomicInteger

/** Cached reader navigation uses exact synthetic mail; no actual mailbox or image network. */
@RunWith(AndroidJUnit4::class)
class ReaderCacheNavigationDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun waitFor(label: String, condition: () -> Boolean) {
        repeat(80) {
            if (condition()) return
            Thread.sleep(150L)
        }
        fail("Timed out: $label")
    }

    @Test fun rapidVisitsRenderOnlyNewestCachedUidAndDoNotEvictOrRewriteBodies() {
        val id = "reader-cache-${System.nanoTime()}"
        val folder = "INBOX"
        val validity = 7L
        val db = MailDb.get(ctx)
        AccountStore.save(ctx, MailAccount(id, "Reader cache", "reader@example.test", "unused",
            "127.0.0.1", 993, true, "127.0.0.1", 465, true))
        assertTrue(db.observeMailbox(id, folder, validity, 100L))
        for (uid in 1L..3L) {
            db.upsertEnvelope(id, folder, ImapService.Envelope(uid, "Sender $uid", "sender@example.test",
                "Cache subject $uid", 1_700_000_000_000L, uid == 2L, false, false,
                uidValidity = validity, mailboxObservation = 100L, listUnsubscribe = ""))
            if (uid != 2L) db.saveBody(id, folder, uid,
                "Exact cached body number $uid\n" + "Synthetic reading line\n".repeat(16),
                null, 0, "[]", validity)
        }
        val activity = inst.startActivitySync(Intent(ctx, ReadActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ReadActivity.EXTRA_FOLDER, folder)
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, validity)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(1L, 2L, 3L))) as ReadActivity
        try {
            val web = activity.findViewById<SafeWebView>(R.id.bodyView)
            fun subject(): String {
                var text = ""
                inst.runOnMainSync { text = activity.findViewById<TextView>(R.id.readSubject).text.toString() }
                return text
            }
            fun ready(): Boolean {
                var result = false
                inst.runOnMainSync {
                    result = activity.hasWindowFocus() && web.isShown && web.contentHeight > 200 && web.progress == 100
                }
                return result
            }
            fun count(text: String): Int {
                val matches = AtomicInteger(-1)
                inst.runOnMainSync {
                    web.setFindListener { _, count, done -> if (done) matches.set(count) }
                    web.findAllAsync(text)
                }
                for (i in 0 until 35) {
                    if (matches.get() >= 0) break
                    Thread.sleep(100)
                }
                inst.runOnMainSync { web.setFindListener(null); web.clearMatches() }
                return matches.get()
            }
            fun awaitBody(uid: Long) {
                waitFor("subject $uid and reader readiness") { subject() == "Cache subject $uid" && ready() }
                repeat(10) {
                    if (count("Exact cached body number $uid") == 1) return
                    Thread.sleep(150L)
                }
                fail("Wrong cached body for UID $uid")
            }
            awaitBody(1L)
            // The reader is still visible, with no Back/result callback and
            // no working IMAP endpoint. The local seen/count must already be
            // durable; a slow/offline server does not delay the local commit.
            waitFor("the first exact local read while still in the reader") {
                db.message(id, folder, 1L, validity)?.seen == true && db.unreadCount(id, folder) == 1
            }
            assertTrue(ready())
            assertFalse(db.message(id, folder, 3L, validity)!!.seen)
            // Visit an uncached middle row and immediately leave. The next exact
            // cached visit must not wait for or be repainted by that body's lane.
            inst.runOnMainSync {
                val next = activity.findViewById<android.view.View>(R.id.nextButton)
                next.performClick()
                next.performClick()
            }
            awaitBody(3L)
            waitFor("the second local read before leaving the reader") {
                db.message(id, folder, 3L, validity)?.seen == true && db.unreadCount(id, folder) == 0
            }
            assertTrue(ready())
            assertEquals(0, count("Exact cached body number 1"))
            inst.runOnMainSync {
                val previous = activity.findViewById<android.view.View>(R.id.prevButton)
                previous.performClick()
                previous.performClick()
            }
            awaitBody(1L)
            assertEquals(0, count("Exact cached body number 3"))
            assertTrue(db.message(id, folder, 1L, validity)?.bodyFetched == true)
            assertTrue(db.message(id, folder, 3L, validity)?.bodyFetched == true)
            assertTrue(db.message(id, folder, 1L, validity)?.bodyPlain?.startsWith("Exact cached body number 1") == true)
            assertTrue(db.message(id, folder, 3L, validity)?.bodyPlain?.startsWith("Exact cached body number 3") == true)
        } finally {
            inst.runOnMainSync { activity.finish() }
            AccountStore.remove(ctx, id)
        }
    }
}
