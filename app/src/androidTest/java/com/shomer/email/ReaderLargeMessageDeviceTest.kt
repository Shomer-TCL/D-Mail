package com.shomer.email

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import com.shomer.email.ui.SafeWebView
import java.util.concurrent.atomic.AtomicInteger
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMultipart
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Reproduces an ordinary long nested mail in the real 240x320 reader, offline. */
@RunWith(AndroidJUnit4::class)
class ReaderLargeMessageDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun body(plain: String, html: String? = null): BodyExtractor.Extracted {
        val alternative = MimeMultipart("alternative").apply {
            if (html != null) addBodyPart(MimeBodyPart().apply { setContent(html, "text/html; charset=UTF-8"); setHeader("Content-Type", "text/html; charset=UTF-8") })
            addBodyPart(MimeBodyPart().apply { setText(plain, "UTF-8"); setHeader("Content-Type", "text/plain; charset=UTF-8") })
        }
        val mixed = MimeMultipart("mixed").apply {
            addBodyPart(MimeBodyPart().apply { setContent(alternative); setHeader("Content-Type", alternative.contentType) })
            addBodyPart(MimeBodyPart().apply {
                setText("Synthetic attachment must not be read as message body", "UTF-8")
                setHeader("Content-Type", "text/plain; charset=UTF-8")
                fileName = "synthetic-attachment.txt"
                disposition = "attachment"
            })
        }
        return BodyExtractor.extractRemote(MimeBodyPart().apply { setContent(mixed); setHeader("Content-Type", mixed.contentType) })
    }

    private fun assertShows(message: BodyExtractor.Extracted, present: List<String>, absent: List<String>) {
        val id = "large-reader-${System.nanoTime()}"
        val folder = "INBOX"
        val uid = 1L
        val validity = 17L
        val db = MailDb.get(ctx)
        AccountStore.save(ctx, MailAccount(id, "Large reader fixture", "fixture@example.test", "unused",
            "127.0.0.1", 993, true, "127.0.0.1", 465, true))
        assertTrue(db.observeMailbox(id, folder, validity, uid))
        db.upsertEnvelope(id, folder, ImapService.Envelope(uid, "Fixture", "sender@example.test",
            "Long mail fixture", 1_700_000_000_000L, true, false, true,
            uidValidity = validity, mailboxObservation = uid))
        db.saveBody(id, folder, uid, message.plain, message.html, message.blockedParts,
            AttachmentOps.metasToJson(message.attachments), validity,
            plainPartial = message.plainPartial, htmlPartial = message.htmlPartial, attachmentsPartial = message.attachmentsPartial)
        val cached = db.message(id, folder, uid, validity)!!
        assertTrue("Large mail should be cached with its useful body", cached.bodyFetched)
        assertEquals(message.plainPartial, cached.bodyPlainPartial)
        assertEquals(message.htmlPartial, cached.bodyHtmlPartial)
        assertEquals(1, cached.blockedParts)
        assertTrue(cached.attachmentsJson.orEmpty().contains("synthetic-attachment.txt"))
        val activity = inst.startActivitySync(Intent(ctx, ReadActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ReadActivity.EXTRA_FOLDER, folder)
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, validity)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(uid))) as ReadActivity
        try {
            val web = activity.findViewById<SafeWebView>(R.id.bodyView)
            fun ready(): Boolean {
                var value = false
                inst.runOnMainSync { value = web.isShown && web.progress == 100 && web.contentHeight > 0 }
                return value
            }
            fun count(text: String): Int {
                val matches = AtomicInteger(-1)
                inst.runOnMainSync {
                    web.setFindListener { _, n, done -> if (done) matches.set(n) }
                    web.findAllAsync(text)
                }
                repeat(40) { if (matches.get() < 0) Thread.sleep(100) }
                inst.runOnMainSync { web.setFindListener(null); web.clearMatches() }
                return matches.get()
            }
            fun awaitText(text: String, wanted: Boolean) {
                repeat(20) {
                    if (ready()) {
                        val n = count(text)
                        if (n >= 0 && (n > 0) == wanted) return
                    }
                    Thread.sleep(150)
                }
                fail("Large reader text '$text' expected present=$wanted")
            }
            present.forEach { awaitText(it, true) }
            absent.forEach { awaitText(it, false) }
            assertEquals(cached.bodyPlain, db.message(id, folder, uid, validity)?.bodyPlain)
        } finally {
            inst.runOnMainSync { activity.finish() }
            AccountStore.remove(ctx, id)
        }
    }

    @Test fun oversizedQuotedPlainMailRetainsCurrentAndNewestThree() {
        val plain = buildString {
            append("CURRENT_MAIL_SENTINEL\n")
            for (depth in 1..4) {
                append(">".repeat(depth - 1)).append(if (depth > 1) " " else "")
                append("On day $depth, Sender $depth wrote:\n")
                append(">".repeat(depth)).append(" QUOTE_SENTINEL_$depth\n")
                if (depth == 4) repeat(3500) {
                    append(">>>> Old nested reply ").append("obsolete history ".repeat(5)).append('\n')
                }
            }
        }
        assertTrue(plain.toByteArray().size > 256 * 1024)
        val extracted = body(plain)
        assertTrue(extracted.plainPartial)
        assertShows(extracted, listOf("CURRENT_MAIL_SENTINEL", "QUOTE_SENTINEL_1", "QUOTE_SENTINEL_2", "QUOTE_SENTINEL_3"),
            listOf("QUOTE_SENTINEL_4", "Synthetic attachment must not be read as message body"))
    }

    @Test fun hugeHtmlAlternativeDoesNotDiscardSmallCompletePlainText() {
        val html = "<html><body><p>Alternate content</p>" + "<p>Old history ".repeat(25_000) + "</body></html>"
        val extracted = body("COMPLETE_CURRENT_SENTINEL\nThis entire plain alternative should remain readable.", html)
        assertFalse(extracted.plainPartial)
        assertEquals("COMPLETE_CURRENT_SENTINEL\nThis entire plain alternative should remain readable.", extracted.plain)
        assertShows(extracted, listOf("COMPLETE_CURRENT_SENTINEL"), listOf("Synthetic attachment must not be read as message body"))
    }
}
