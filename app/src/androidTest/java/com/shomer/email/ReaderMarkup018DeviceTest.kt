package com.shomer.email

import android.content.Intent
import android.graphics.Bitmap
import android.view.KeyEvent
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import com.shomer.email.ui.ReaderMarkup
import com.shomer.email.ui.SafeWebView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Offline synthetic 240x320 reader exercise; all referenced images stay blocked. */
@RunWith(AndroidJUnit4::class)
class ReaderMarkup018DeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun waitFor(label: String, condition: () -> Boolean) {
        repeat(80) {
            if (condition()) return
            Thread.sleep(150)
        }
        fail("Timed out: $label")
    }

    private fun key(code: Int) {
        // sendKeyDownUpSync may construct each event separately, giving them
        // different downTime values. Inject a real matching physical press pair.
        val downTime = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        inst.sendKeySync(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        inst.waitForIdleSync()
        Thread.sleep(100)
    }

    private fun sees(value: String) = inst.uiAutomation.rootInActiveWindow
        ?.findAccessibilityNodeInfosByText(value)?.any { it.isVisibleToUser } == true

    @Test fun malformedPlainDocumentScrollsBothWaysAndOffersDeliberateActions() {
        val id = "reader018-${System.nanoTime()}"
        val folder = "INBOX"
        val uid = 1L
        val validity = 7L
        val centerUrl = "https://example.com/middle"
        val raw = buildString {
            append("<meta name='viewport' content='width=device-width'><title>Fixture title only</title>")
            append("<style>fixture-hidden-css { color:red; }</style><p>Readable fixture opening</p>")
            repeat(6) { append("<p>Opening paragraph $it with short readable text.</p>") }
            append("<table><tr><td><a href='https://example.com/left'><img src='https://example.com/left.png'></a></td>")
            append("<td><a href='$centerUrl'>")
            repeat(20) { append("Middle link content $it. ") }
            append("</a></td><td><a href='https://example.com/right'><img src='https://example.com/right.png'></a></td></tr></table>")
            repeat(12) { append("<p>Ending paragraph $it with readable text.</p>") }
            append("<p>Readable fixture end</p>")
        }
        val previousMode = Settings.viewMode(ctx)
        val previousLinks = Settings.showLinks(ctx)
        Settings.setViewMode(ctx, if (FlavorConfig.IMAGES) "html" else "text")
        Settings.setShowLinks(ctx, true)
        AccountStore.save(ctx, MailAccount(id, "Reader fixture", "fixture@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        val db = MailDb.get(ctx)
        db.observeMailbox(id, folder, validity, uid)
        db.upsertEnvelope(id, folder, ImapService.Envelope(uid, "Fixture", "sender@example.test",
            "Reader 0.1.8 fixture", 1_700_000_000_000, true, false, false,
            uidValidity = validity, mailboxObservation = uid))
        db.saveBody(id, folder, uid, raw, null, 0, "[]", validity)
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
            fun readerReady(): Boolean {
                var result = false
                inst.runOnMainSync {
                    result = activity.hasWindowFocus() && web.isShown && web.height > 0 &&
                        web.contentHeight > 300 && web.progress == 100
                }
                return result
            }
            fun atBottom(): Boolean {
                var result = false
                inst.runOnMainSync { result = !web.canScrollVertically(1) }
                return result
            }
            fun focusBody() {
                repeat(12) { if (!bodyFocused()) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                assertTrue("Reader body accepts physical keypad focus", bodyFocused())
            }
            fun findCount(text: String): Int {
                val count = AtomicInteger(-1)
                inst.runOnMainSync {
                    web.setFindListener { _, matches, complete -> if (complete) count.set(matches) }
                    web.findAllAsync(text)
                }
                for (i in 0 until 40) {
                    if (count.get() >= 0) break
                    Thread.sleep(100)
                }
                inst.runOnMainSync {
                    web.setFindListener(null)
                    web.clearMatches()
                }
                assertTrue("Local rendered text query completed", count.get() >= 0)
                return count.get()
            }
            fun shot(label: String) {
                inst.waitForIdleSync()
                Thread.sleep(250)
                val bitmap = inst.uiAutomation.takeScreenshot() ?: return
                try {
                    val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
                    File(dir, "reader018-$label.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { bitmap.recycle() }
            }
            fun choices(): List<SafeWebView.PageAction> {
                var result = emptyList<SafeWebView.PageAction>()
                inst.runOnMainSync { result = web.currentPageActions() }
                return result
            }
            fun selectAction(index: Int) {
                focusBody()
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                // Capture the exact window even if accessibility doesn't expose
                // the title at 240x320. Native ListView input focus is the same
                // independent signal used by the existing real Actions menu test.
                shot("chooser-open-${index}")
                waitFor("native deliberate link/image chooser; focused " +
                    inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.className) {
                    var readerHasWindow = false
                    inst.runOnMainSync { readerHasWindow = activity.hasWindowFocus() }
                    !readerHasWindow &&
                        inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                            ?.className?.toString() == "android.widget.ListView"
                }
                repeat(index) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                shot("action-$index")
                key(KeyEvent.KEYCODE_DPAD_CENTER)
            }
            fun chooseMode(position: Int, label: String) {
                val meta = activity.findViewById<android.widget.TextView>(R.id.readMeta)
                inst.runOnMainSync {
                    assertTrue("Reader mode shortcut is visible and actionable", meta.isShown && meta.isClickable)
                    assertTrue("Reader mode picker requested", meta.performClick())
                }
                // A single-choice picker opens at its checked mode. At 240x320
                // Text only (row 0) may be above the initially visible list.
                // Do not require that offscreen accessibility node to appear.
                waitFor("native view-mode ListView owns input focus") {
                    var readerHasWindow = false
                    inst.runOnMainSync { readerHasWindow = activity.hasWindowFocus() }
                    !readerHasWindow &&
                        inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                            ?.className?.toString() == "android.widget.ListView"
                }
                shot("mode-picker-$position")
                // Four source-defined modes, so at most three Up moves reach
                // the beginning. All physical events use matching downTime.
                repeat(3) { key(KeyEvent.KEYCODE_DPAD_UP) }
                repeat(position) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                // The selected row is now reachable; an exposed native label is
                // additional evidence. The actual persisted-to-current visual
                // mode label and content assertions below prove the selection
                // even if Android's native accessibility tree omits its row.
                val rows = inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label).orEmpty()
                if (rows.isNotEmpty()) assertTrue("Selected $label is visible", rows.any { it.isVisibleToUser })
                shot("mode-selected-$position")
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("reader returns with mode $label") {
                    var selected = false
                    inst.runOnMainSync {
                        selected = activity.hasWindowFocus() && meta.text.toString() == label
                    }
                    selected
                }
            }
            assertEquals(raw, db.message(id, folder, uid, validity)?.bodyPlain)
            waitFor("sanitized reader layout") { readerReady() }
            shot("initial")
            focusBody()
            assertEquals("Fresh body starts at top", 0, offset())
            var previous = offset()
            var moves = 0
            for (i in 0 until 100) {
                if (atBottom()) break
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                val now = offset()
                assertTrue("Down $i does not jump upward: $previous -> $now", now >= previous)
                if (now > previous) moves++
                assertTrue("Body retains keypad focus while reading", bodyFocused())
                previous = now
            }
            assertTrue("Long table/linked body is actually scrollable", moves >= 5)
            assertTrue("D-pad reaches exact bottom", atBottom())
            shot("bottom")
            val bottom = offset()
            previous = bottom
            moves = 0
            // Return through the long linked middle cell without jumping back down.
            for (i in 0 until 100) {
                if (offset() == 0) break
                key(KeyEvent.KEYCODE_DPAD_UP)
                val now = offset()
                assertTrue("Up $i does not jump downward: $previous -> $now", now <= previous)
                if (now < previous) moves++
                assertTrue("Body retains keypad focus until top", bodyFocused())
                previous = now
            }
            assertTrue("Up genuinely moves through linked content", moves >= 5)
            assertEquals("Reach exact top again", 0, offset())
            shot("top-return")
            key(KeyEvent.KEYCODE_DPAD_UP)
            assertFalse("At top, Up can return to normal header controls", bodyFocused())
            focusBody()

            // No virtual WebView accessibility dependency. Text matching is local,
            // only after the actual monotonic key-driven scroll checks are complete.
            assertEquals(1, findCount("Readable fixture opening"))
            assertEquals(1, findCount("Readable fixture end"))
            assertEquals(0, findCount("<meta"))
            assertEquals(0, findCount("fixture-hidden-css"))
            assertEquals(0, findCount("Fixture title only"))
            assertEquals(if (FlavorConfig.IMAGES) 2 else 0, findCount("External image"))
            val actions = choices()
            val central = actions.indexOfFirst { it.action == ReaderMarkup.Action.Link(centerUrl) }
            assertTrue("Deliberate central link exists", central >= 0)
            assertEquals(if (FlavorConfig.IMAGES) 2 else 0,
                actions.count { it.action is ReaderMarkup.Action.Image })
            selectAction(central)
            waitFor("existing link-only details dialog with exact URL") {
                sees(ctx.getString(R.string.link_dialog_title)) && sees(centerUrl)
            }
            shot("link-dialog")
            key(KeyEvent.KEYCODE_BACK)
            waitFor("back to reader") { readerReady() }
            if (FlavorConfig.IMAGES) {
                val image = choices().indexOfFirst { it.action is ReaderMarkup.Action.Image }
                assertTrue(image >= 0)
                selectAction(image)
                waitFor("existing image consent, not automatic retrieval") {
                    sees(ctx.getString(R.string.img_dialog_title))
                }
                shot("image-consent")
                key(KeyEvent.KEYCODE_BACK) // Never approve or fetch the synthetic image.
                waitFor("reader after image cancellation") { readerReady() }
                // On image editions verify all three real reader modes against the
                // malformed plaintext part, not just the HTML table reproduction.
                var oldIds = choices().map { it.id }
                chooseMode(0, ctx.getString(R.string.reader_mode_text))
                waitFor("Text-only repaired reader") {
                    readerReady() && choices().isNotEmpty() && choices().map { it.id } != oldIds &&
                        choices().none { it.action is ReaderMarkup.Action.Image }
                }
                assertEquals(1, findCount("Readable fixture opening"))
                assertEquals(0, findCount("<meta"))
                assertEquals(0, findCount("External image"))
                shot("text-only")
                oldIds = choices().map { it.id }
                chooseMode(1, ctx.getString(R.string.reader_mode_manual))
                waitFor("Text+images repaired reader with blocked image actions") {
                    readerReady() && choices().map { it.id } != oldIds &&
                        choices().count { it.action is ReaderMarkup.Action.Image } == 2
                }
                assertEquals(1, findCount("Readable fixture opening"))
                assertEquals(0, findCount("<meta"))
                assertEquals(2, findCount("External image"))
                shot("text-images")
            }
            assertEquals("Display repair never changes cached MIME plaintext", raw,
                db.message(id, folder, uid, validity)?.bodyPlain)
        } finally {
            inst.runOnMainSync { activity.finish() }
            AccountStore.remove(ctx, id)
            Settings.setViewMode(ctx, previousMode)
            Settings.setShowLinks(ctx, previousLinks)
        }
    }
}
