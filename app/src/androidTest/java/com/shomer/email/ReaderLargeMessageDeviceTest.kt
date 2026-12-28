package com.shomer.email

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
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
    @Test fun linkFreeLongPlainTextScrollsAndDoesNotKeepExcessiveBlankRows() {
        val plain = (1..24).joinToString("\r\n".repeat(15)) { "Paragraph $it" } +
            "\r\n\r\nREADER FINAL SENTINEL"
        checkTextOnlyScroll(plain, null)
    }

    @Test fun htmlOnlyTextModeNormalizesNestedParagraphsAndSurvivesModeChanges() {
        val html = buildString {
            append("<html><body>")
            repeat(24) {
                append("<div>\n <div><p>Paragraph $it</p></div>\n")
                append("<div><p>&nbsp;</p>" + "<br>\n".repeat(14) + "</div></div>\n")
            }
            append("<p>READER FINAL SENTINEL</p></body></html>")
        }
        checkTextOnlyScroll(null, html)
    }

    private fun <T> ui(block: () -> T): T {
        var value: T? = null
        var failure: Throwable? = null
        inst.runOnMainSync { try { value = block() } catch (t: Throwable) { failure = t } }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun awaitCondition(label: String, predicate: () -> Boolean) {
        repeat(100) {
            if (predicate()) return
            Thread.sleep(125)
        }
        fail("Timed out: $label")
    }

    private fun physicalKey(code: Int) {
        val down = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        inst.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        inst.waitForIdleSync()
        Thread.sleep(90)
    }

    private fun viewTree(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(viewTree(root.getChildAt(i)))
    }

    /** Test the actual focused native dialog row, not a virtual accessibility click. */
    private fun chooseNativeRow(label: String) {
        data class Selection(val target: Int, val selected: Int, val focused: Boolean,
                             val button: Boolean, val ready: Boolean)
        fun state(): Selection? = ui {
            WindowInspector.getGlobalWindowViews().asSequence()
                .flatMap(::viewTree).filterIsInstance<ListView>()
                .firstOrNull { list ->
                    list.isShown && list.hasWindowFocus() && list.adapter?.let { adapter ->
                        (0 until adapter.count).any { adapter.getItem(it).toString() == label }
                    } == true
                }?.let { list ->
                    val adapter = list.adapter
                    Selection((0 until adapter.count).indexOfFirst { adapter.getItem(it).toString() == label },
                        list.selectedItemPosition, list.hasFocus(), list.rootView.findFocus() is Button,
                        list.selectedView?.isShown == true && list.selectedView?.isEnabled == true)
                }
        }
        awaitCondition("native choice window for $label") { state() != null }
        repeat(12) {
            val current = checkNotNull(state())
            if (current.focused && current.selected == current.target) {
                awaitCondition("actual native choice visible and enabled: $label") {
                    state()?.let { it.focused && it.selected == it.target && it.ready } == true
                }
                physicalKey(KeyEvent.KEYCODE_DPAD_CENTER)
                return
            }
            physicalKey(if ((!current.focused && current.button) ||
                (current.focused && current.selected > current.target)) KeyEvent.KEYCODE_DPAD_UP
                else KeyEvent.KEYCODE_DPAD_DOWN)
        }
        fail("Could not choose $label: ${state()}")
    }

    private fun checkTextOnlyScroll(plain: String?, html: String?) {
        val id = "text-only-fixture-${System.nanoTime()}"
        val folder = "INBOX"
        val uid = 1L
        val validity = 17L
        val db = MailDb.get(ctx)
        val priorViewMode = Settings.viewMode(ctx)
        val priorScale = Settings.textScale(ctx)
        val priorSoftMode = SoftKeys.mode(ctx)
        val priorCodes = SoftKeys.customCodes(ctx)
        Settings.setViewMode(ctx, "text")
        Settings.setTextScale(ctx, 1f)
        SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        SoftKeys.setMode(ctx, "custom")
        AccountStore.save(ctx, MailAccount(id, "Text reader fixture", "fixture@example.test", "unused",
            "127.0.0.1", 993, true, "127.0.0.1", 465, true))
        val observation = ImapService.observationBarrier()
        assertTrue(db.observeMailbox(id, folder, validity, observation))
        db.upsertEnvelope(id, folder, ImapService.Envelope(uid, "Fixture", "sender@example.test",
            "Text reader fixture", 1_700_000_000_000L, true, false, false,
            uidValidity = validity, mailboxObservation = observation, listUnsubscribe = ""))
        assertTrue(db.saveBody(id, folder, uid, plain, html, 0, "[]", validity))
        val activity = inst.startActivitySync(Intent(ctx, ReadActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ReadActivity.EXTRA_FOLDER, folder)
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, validity)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(uid))) as ReadActivity
        try {
            val web = activity.findViewById<SafeWebView>(R.id.bodyView)
            val meta = activity.findViewById<TextView>(R.id.readMeta)
            fun offset() = ui { web.scrollY }
            fun focused() = ui { web.hasFocus() }
            fun ready(after: Long) = ui {
                activity.hasWindowFocus() && web.readerRenderSequence > after &&
                    web.readerLayoutSettled() && web.contentHeight > 300 && web.height > 0
            }
            fun checkCompactHeight() {
                val height = ui { web.contentHeight }
                // At text scale 100%, 25 short lines + one blank paragraph
                // each occupy roughly 1000 CSS px. The previous layout of the
                // exact fixtures exceeded 6000px from meaningless blank rows.
                assertTrue("Actually long but compact native text extent: $height", height in 450..1800)
                assertTrue("No links or images in the synthetic reader", ui { web.currentPageActions().isEmpty() })
            }
            fun firstDown() {
                val before = offset()
                repeat(8) {
                    if (focused() && offset() > before) return
                    physicalKey(KeyEvent.KEYCODE_DPAD_DOWN)
                }
                assertTrue("D-pad reaches and scrolls the body without a mode change; focus=${focused()} y=${offset()}",
                    focused() && offset() > before)
            }
            fun downToBottom() {
                var moves = 0
                var previous = offset()
                repeat(90) {
                    if (!ui { web.canScrollVertically(1) }) return@repeat
                    physicalKey(KeyEvent.KEYCODE_DPAD_DOWN)
                    val now = offset()
                    assertTrue("Down cannot jump upward ($previous to $now)", now >= previous)
                    if (now > previous) moves++
                    assertTrue("Body retains native D-pad focus", focused())
                    previous = now
                }
                assertTrue("Reached genuine end of a long text-only body", moves >= 4 && offset() > 300 &&
                    !ui { web.canScrollVertically(1) })
            }
            fun upToTop() {
                repeat(90) {
                    if (offset() == 0) return
                    val before = offset()
                    physicalKey(KeyEvent.KEYCODE_DPAD_UP)
                    assertTrue("Up cannot jump downward", offset() <= before)
                }
                assertEquals("Reached top by physical Up", 0, offset())
            }
            fun switchMode(label: Int, fromModeRow: Boolean) {
                val before = ui { web.readerRenderSequence }
                if (fromModeRow) {
                    // Reach the real native mode row with physical Up. No fake
                    // WebView focus manipulation or Accessibility ACTION_CLICK.
                    upToTop()
                    repeat(6) { if (ui { !meta.hasFocus() }) physicalKey(KeyEvent.KEYCODE_DPAD_UP) }
                    assertTrue("Physical focus reaches View mode row", ui { meta.hasFocus() })
                    physicalKey(KeyEvent.KEYCODE_DPAD_CENTER)
                } else {
                    physicalKey(KeyEvent.KEYCODE_SOFT_LEFT)
                    chooseNativeRow(ctx.getString(R.string.read_view_mode))
                }
                chooseNativeRow(ctx.getString(label))
                awaitCondition("mode selected and new local document settled") {
                    ready(before) && ui { meta.text.toString() == ctx.getString(label) }
                }
                assertTrue("Mode selection returns focus directly to the reader body", focused())
                checkCompactHeight()
            }

            awaitCondition("long local text-only document") { ready(0) }
            checkCompactHeight()
            assertEquals(0, offset())
            firstDown()
            downToBottom()
            upToTop()
            // A deliberate move to the lower toolbar must be reversible with
            // Down, even in a link-free text document with no Chromium anchors.
            physicalKey(KeyEvent.KEYCODE_DPAD_UP)
            assertFalse("At top, Up still reaches native controls", focused())
            firstDown()
            if (FlavorConfig.IMAGES) {
                switchMode(R.string.reader_mode_manual, fromModeRow = true)
                firstDown()
                val beforeSwitch = offset()
                switchMode(R.string.reader_mode_text, fromModeRow = false)
                assertTrue("Switching back to text keeps a useful reading position", offset() >= beforeSwitch - 2)
                firstDown()
                downToBottom()
            } else {
                assertFalse("Restricted edition has no alternate reading-mode action", ui { meta.isClickable })
                downToBottom()
            }
            // Local text search is used ONLY after physical end-of-document
            // travel, not as a substitute for scrolling there.
            val matches = AtomicInteger(-1)
            ui {
                web.setFindListener { _, count, done -> if (done) matches.set(count) }
                web.findAllAsync("READER FINAL SENTINEL")
            }
            awaitCondition("last paragraph still exists in actual WebView") { matches.get() >= 0 }
            assertEquals(1, matches.get())
            ui { web.setFindListener(null); web.clearMatches() }
            val source = checkNotNull(db.message(id, folder, uid, validity))
            assertEquals("Reading layout must not rewrite plain MIME text", plain, source.bodyPlain)
            assertEquals("Reading layout must not rewrite HTML MIME text", html, source.bodyHtml)
            assertEquals("Per-message mode change must not alter default", "text", Settings.viewMode(ctx))
        } finally {
            ui { activity.finish() }
            AccountStore.remove(ctx, id)
            db.clearMailboxCache(id, accountRemoved = true)
            Settings.setViewMode(ctx, priorViewMode)
            Settings.setTextScale(ctx, priorScale)
            if (priorCodes != null) SoftKeys.setCustomCodes(ctx, priorCodes.first, priorCodes.second)
            else SoftKeys.prefs(ctx).edit().remove("softLeftCode").remove("softRightCode").apply()
            SoftKeys.setMode(ctx, priorSoftMode)
        }
    }

}
