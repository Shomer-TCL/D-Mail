package com.shomer.email

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImageSource
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import com.shomer.email.ui.ReaderMarkup
import com.shomer.email.ui.SafeWebView
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue

/** Native reader with synthetic in-memory raster transport. No real mailbox,
 * external request, sender page, media fetch, or JavaScript. */
@RunWith(AndroidJUnit4::class)
class ReaderModeDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun await(label: String, condition: () -> Boolean) {
        repeat(80) {
            if (condition()) return
            Thread.sleep(125)
        }
        fail("Timed out: $label")
    }

    private fun node(label: String): AccessibilityNodeInfo? =
        inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
            ?.firstOrNull { it.isVisibleToUser }

    private fun select(label: String) {
        // These are ordinary native dialog items, not WebView virtual anchors.
        // A fourth row can be clipped on the smallest display.
        repeat(5) {
            if (node(label) != null) return@repeat
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            inst.waitForIdleSync()
        }
        await("visible $label") { node(label) != null }
        val item = checkNotNull(node(label))
        val clickable = generateSequence(item) { it.parent }.firstOrNull { it.isClickable }
        assertTrue(clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        inst.waitForIdleSync()
    }

    @Test fun fourthModeRequiresConsentThenLoadsRemainingExternalImageOnlyOnce() {
        assumeTrue(FlavorConfig.IMAGES)
        val previous = Settings.viewMode(ctx)
        Settings.setViewMode(ctx, "textimg")
        val id = "reader-mode-${System.nanoTime()}"
        val validity = 17L
        val uid = 1L
        val embedded = "cid:chart"
        val external = "https://example.com/chart.png"
        val html = "<p>Opening synthetic report</p><img src='$embedded'><p>Middle</p><img src='$external'><p>Ending synthetic report</p>"
        val db = MailDb.get(ctx)
        val calls = ConcurrentLinkedQueue<String>()
        val bytes = ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(31, 86, 165))
                compress(Bitmap.CompressFormat.PNG, 100, output)
                recycle()
            }
            output.toByteArray()
        }
        AccountStore.save(ctx, MailAccount(id, "Mode fixture", "fixture@example.test", "unused",
            "127.0.0.1", 1, true, "127.0.0.1", 1, true))
        db.observeMailbox(id, "INBOX", validity, 1L)
        db.upsertEnvelope(id, "INBOX", ImapService.Envelope(uid, "David", "david@example.test",
            "Mode fixture", 0L, true, false, false, uidValidity = validity, mailboxObservation = 1L,
            listUnsubscribe = ""))
        db.saveBody(id, "INBOX", uid, "Plain synthetic alternative", html, 0, null, validity)
        val activity = inst.startActivitySync(Intent(ctx, ReadActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ReadActivity.EXTRA_FOLDER, "INBOX")
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, validity)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(uid))) as ReadActivity
        try {
            val web = activity.findViewById<SafeWebView>(R.id.bodyView)
            inst.runOnMainSync {
                activity.fetchReaderImage = { _, _, generation, targetUid, source, check ->
                    check()
                    assertEquals(validity, generation)
                    assertEquals(uid, targetUid)
                    calls.add(source)
                    ImageSource.Result.Data(bytes, "image/png")
                }
            }
            fun images(): List<String> {
                var sources = emptyList<String>()
                inst.runOnMainSync {
                    sources = web.currentPageActions().mapNotNull { (it.action as? ReaderMarkup.Action.Image)?.source }
                }
                return sources
            }
            fun renderedImages(): Int {
                var count = 0
                inst.runOnMainSync { if (web.progress == 100) count = web.approvedImageCount() }
                return count
            }
            fun mode(label: Int) {
                inst.runOnMainSync { activity.findViewById<View>(R.id.readMeta).performClick() }
                select(ctx.getString(label))
            }
            await("manual image placeholders") { images() == listOf(embedded, external) }
            assertTrue(calls.isEmpty())
            mode(R.string.reader_mode_embedded)
            await("only embedded image automatically admitted") {
                calls.toList() == listOf(embedded) && images() == listOf(external) && renderedImages() == 1
            }
            mode(R.string.reader_mode_auto)
            await("external tracking warning") { node(ctx.getString(R.string.reader_mode_auto_enable)) != null }
            select(ctx.getString(android.R.string.cancel))
            assertEquals(listOf(embedded), calls.toList())
            assertEquals("manual persistent default was not changed", "textimg", Settings.viewMode(ctx))
            mode(R.string.reader_mode_auto)
            select(ctx.getString(R.string.reader_mode_auto_enable))
            await("automatic external image admitted without image consent dialog") {
                calls.toList() == listOf(embedded, external) && images().isEmpty() && renderedImages() == 2
            }
            assertEquals("textimg", Settings.viewMode(ctx))
            assertEquals(html, db.message(id, "INBOX", uid, validity)?.bodyHtml)
        } finally {
            inst.runOnMainSync { activity.finish() }
            Settings.setViewMode(ctx, previous)
            AccountStore.remove(ctx, id)
        }
    }
}
