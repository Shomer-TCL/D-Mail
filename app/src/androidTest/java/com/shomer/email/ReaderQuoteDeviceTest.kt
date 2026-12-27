package com.shomer.email

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import android.view.KeyEvent
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.appcompat.app.AppCompatDelegate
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
        // sendKeyDownUpSync may construct each event separately, giving them
        // different downTime values. Inject a real matching physical press pair.
        val downTime = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        inst.sendKeySync(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        inst.waitForIdleSync()
        // WebView's compositor may finish a direction-key scroll after the UI queue is idle.
        Thread.sleep(100)
    }

    private fun visible(text: String): Boolean = nodes(text).any { it.isVisibleToUser }

    private fun downUntil(label: String, condition: () -> Boolean, diagnostic: () -> String) {
        repeat(100) {
            if (condition()) return
            key(KeyEvent.KEYCODE_DPAD_DOWN)
        }
        assertTrue("$label; ${diagnostic()}", condition())
    }

    @Test fun keypadLoadsOlderQuotesWithoutReturningToTopAndOriginalOptionRestoresBody() =
        checkQuotePaging(AppCompatDelegate.MODE_NIGHT_NO, Color.rgb(31, 86, 165), "light")

    @Test fun darkModeShowsTheActualSelectedQuoteActionAndPreservesPaging() =
        checkQuotePaging(AppCompatDelegate.MODE_NIGHT_YES, Color.rgb(61, 139, 255), "dark")

    private fun checkQuotePaging(mode: Int, focusColor: Int, palette: String) {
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
        val priorMode = AppCompatDelegate.getDefaultNightMode()
        val priorBg = Settings.readBg(ctx)
        inst.runOnMainSync {
            Settings.setReadBg(ctx, "default")
            AppCompatDelegate.setDefaultNightMode(mode)
        }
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
            fun dimensions(): Pair<Int, Int> {
                var result = 0 to 0
                inst.runOnMainSync { result = web.contentHeight to web.height }
                return result
            }
            fun nativeReady(): Boolean {
                var result = false
                inst.runOnMainSync {
                    // A growing real document, not the small loading placeholder.
                    result = activity.hasWindowFocus() && web.isShown && web.height > 0 &&
                        web.contentHeight > 200 && web.progress == 100
                }
                return result
            }
            fun atBottom(): Boolean {
                var result = false
                inst.runOnMainSync { result = web.hasFocus() && !web.canScrollVertically(1) }
                return result
            }
            fun quoteFocus(): Boolean {
                var result = false
                inst.runOnMainSync { result = web.hasQuoteActionFocus() }
                return result
            }
            fun focusAccentVisible(): Boolean {
                val xy = IntArray(2)
                var width = 0
                var height = 0
                inst.runOnMainSync {
                    web.getLocationOnScreen(xy)
                    width = web.width
                    height = web.height
                }
                val bitmap = inst.uiAutomation.takeScreenshot() ?: return false
                try {
                    // Check the real composed screen inside the reader's lower
                    // viewport; the static link and neutral footer use other colors.
                    val blue = focusColor
                    val left = xy[0].coerceAtLeast(0)
                    val right = (xy[0] + width).coerceAtMost(bitmap.width)
                    val top = (xy[1] + height - 48).coerceAtLeast(0)
                    val bottom = (xy[1] + height).coerceAtMost(bitmap.height)
                    var hits = 0
                    for (y in top until bottom) for (x in left until right) {
                        if (bitmap.getPixel(x, y) == blue && ++hits >= 20) return true
                    }
                    return false
                } finally { bitmap.recycle() }
            }
            fun diagnostic(): String {
                var hit = ""
                inst.runOnMainSync {
                    val result = web.hitTestResult
                    hit = "${result.type}:${result.extra}"
                }
                val focus = inst.uiAutomation.rootInActiveWindow
                    ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                return "scroll=${offset()}, bodyFocused=${bodyFocused()}, dimensions=${dimensions()}, " +
                    "hit=$hit, inputFocus=${focus?.className}:${focus?.text}"
            }
            fun shot(label: String) {
                inst.waitForIdleSync()
                val image = inst.uiAutomation.takeScreenshot() ?: return
                try {
                    val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
                    File(dir, "quote-$palette-$label.png").outputStream().use {
                        image.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { image.recycle() }
            }
            // Native local WebView text matching works without delegated virtual
            // accessibility nodes. It neither runs JS nor contacts a server.
            // Use it only outside the scroll-anchor measurement; a match may
            // highlight or scroll a document, so it cannot stand in for keypad travel.
            fun findCount(value: String): Int {
                val count = AtomicInteger(-1)
                inst.runOnMainSync {
                    web.setFindListener { _, matches, complete ->
                        if (complete) count.set(matches)
                    }
                    web.findAllAsync(value)
                }
                for (i in 0 until 30) {
                    if (count.get() >= 0) break
                    Thread.sleep(100)
                }
                inst.runOnMainSync {
                    web.setFindListener(null)
                    web.clearMatches()
                }
                return count.get()
            }
            fun chooseQuoteMenu(label: String, screenshot: String) {
                // The alert's first selected row is Message details. In this synthetic
                // message (no unsubscribe header or attachments) the fifth row is
                // always the quote toggle, before any edition-specific View mode item.
                inst.runOnMainSync {
                    activity.findViewById<android.view.View>(R.id.deleteButton).performClick()
                }
                waitFor("Actions list owns native input focus") {
                    inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        ?.className?.toString() == "android.widget.ListView"
                }
                repeat(4) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                // The 240x320 dialog initially exposes only three rows; do not
                // wait on the offscreen fifth row before moving. If Android supplies
                // that now-visible native node, verify it; the content postcondition
                // below independently proves the actual Center selected the quote action.
                val entry = nodes(label)
                if (entry.isNotEmpty()) assertTrue("Quote action should now be visible",
                    entry.any { it.isVisibleToUser })
                shot(screenshot)
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Actions closed after physical Center") {
                    var focused = false
                    inst.runOnMainSync { focused = activity.hasWindowFocus() }
                    focused
                }
            }
            fun waitForText(value: String, present: Boolean) {
                repeat(12) {
                    if (nativeReady()) {
                        val count = findCount(value)
                        if (count >= 0 && (count > 0) == present) return
                    }
                    Thread.sleep(200)
                }
                fail("Local reader text '$value' present=$present; ${diagnostic()}")
            }

            try {
                // Confirm the synthetic cache was committed before judging the reader.
                val cached = db.message(id, folder, uid, validity)
                assertNotNull("Fixture envelope must exist", cached)
                assertTrue("Fixture body must be cached, not fetched", cached!!.bodyFetched)
                assertEquals(body, cached.bodyPlain)
                waitFor("native reader document layout") { nativeReady() }
                shot("initial")
                assertFalse("Unreached footer is not selected", quoteFocus())
                val initialOffset = offset()
                assertEquals("Fresh reader starts at top", 0, initialOffset)
                waitForText("Current synthetic message", true)
                waitForText("History 4 paragraph 0", false)
                // No text search for the footer: travel there solely by D-pad.
                // The current-message match is at the top and the absent fourth
                // quote cannot move the page; still verify actual initial position.
                assertEquals("Text verification must not move the reader", initialOffset, offset())
                downUntil("body must receive actual direction-key focus", ::bodyFocused, ::diagnostic)
                downUntil("visible footer must be reachable by D-pad to document bottom",
                    ::atBottom, ::diagnostic)
                val old = offset()
                val (compactHeight, viewport) = dimensions()
                assertTrue("Fixture scrolled down before expansion", old > 0)
                waitFor("$palette footer native selection and visible blue accent") {
                    quoteFocus() && focusAccentVisible()
                }
                key(KeyEvent.KEYCODE_DPAD_UP)
                waitFor("scrolling away clears footer selection and blue accent") {
                    !quoteFocus() && !focusAccentVisible()
                }
                downUntil("$palette footer focus returns", ::atBottom, ::diagnostic)
                waitFor("$palette footer accent returns") { quoteFocus() && focusAccentVisible() }
                shot("footer")
                // Actual directional traversal + physical Center must activate the
                // generated footer. No accessibility click, JS or direct callback.
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("expanded layout") { dimensions().first > compactHeight }
                waitFor("same reading position, not top") { offset() >= old - viewport / 2 && bodyFocused() }
                shot("expanded-anchor")
                downUntil("expanded document bottom must be reachable", ::atBottom, ::diagnostic)
                shot("expanded-bottom")
                assertFalse("No selected pagination when all quotes are shown", quoteFocus())
                waitForText("History 5 paragraph 0", true)
                waitForText(more, false)

                chooseQuoteMenu(original, "menu-original-selected")
                waitForText(">>>>> History 5 paragraph 0", true)
                shot("original")
                chooseQuoteMenu(compact, "menu-compact-selected")
                waitForText(">>>>> History 5 paragraph 0", false)
                waitForText("History 5 paragraph 0", true)
                shot("compact-restored")
            } catch (failure: Throwable) {
                shot("failure")
                throw AssertionError("Reader quote device: ${diagnostic()}", failure)
            }
            assertEquals("Reading never edits stored body", body,
                db.message(id, folder, uid, validity)?.bodyPlain)
        } finally {
            inst.runOnMainSync {
                activity.finish()
                Settings.setReadBg(ctx, priorBg)
                AppCompatDelegate.setDefaultNightMode(priorMode)
            }
            AccountStore.remove(ctx, id)
        }
    }
}
