package com.shomer.email

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Button
import android.widget.TextView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailPartLimits
import com.shomer.email.mail.PendingMail
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.ComposeShareActivity
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ComposeAttachmentLimitTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val cap = MailPartLimits.MAX_DRAFT_ATTACHMENTS

    @Test fun priorOversizedDraftKeepsAllFilesButDoesNotOpenSendReview() {
        assumeTrue(FlavorConfig.ATTACHMENTS)
        val account = "over-limit"
        AccountStore.save(ctx, MailAccount(account, "", "sender@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        val db = MailDb.get(ctx)
        val data = File.createTempFile("attachment", ".bin", ctx.filesDir)
        val files = List(cap + 1) { MailDb.PendingFile(data.path, "$it.bin", "application/octet-stream") }
        val id = db.savePending(PendingMail.DRAFTS, MailDb.Pending(accountId = account,
            to = "to@example.test", cc = "", subject = "Original", body = "Original", files = files))
        val controller = Robolectric.buildActivity(ComposeActivity::class.java,
            Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account)
                .putExtra(ComposeActivity.EXTRA_DRAFT_ID, id)).setup().awaitComposer()
        val activity = controller.get()
        assertTrue(activity.findViewById<TextView>(R.id.attachedLabel).text.contains(files.last().name))
        val before = ShadowDialog.getLatestDialog()
        activity.findViewById<Button>(R.id.sendButton).performClick()
        assertSame(before, ShadowDialog.getLatestDialog())
        assertEquals(activity.getString(R.string.compose_remove_excess_attachments_fmt, cap),
            ShadowToast.getTextOfLatestToast())
        assertTrue(db.pendingList(PendingMail.OUTBOX, account).isEmpty())
        assertEquals(files, db.pending(PendingMail.DRAFTS, id)?.files)
        controller.pause().stop().destroy()
    }

    @Test fun largeExternalSelectionReportsOmittedCountWithoutDuplicatingClipAndExtras() {
        val all = ArrayList(List(35) { Uri.parse("content://example.test/item/$it") })
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, all)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                clipData = ClipData.newRawUri("files", all.first()).apply {
                    all.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
            }
        val sanitized = checkNotNull(ComposeShareActivity.sanitise(ctx, intent) { true })
        assertEquals(32, sanitized.clipData?.itemCount)
        assertEquals(3, sanitized.getIntExtra(ComposeActivity.EXTRA_SHARE_FILES_SKIPPED, 0))
    }

    @Test fun rejectedShareFilesDoNotDiscardIntentionalBodyOrMisreportTheLimit() {
        val body = "Synthetic draft text"
        val bodyOnly = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, body)
        val first = checkNotNull(ComposeShareActivity.sanitise(ctx, bodyOnly) { false })
        assertEquals(body, first.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse(first.getBooleanExtra(ComposeShareActivity.EXTRA_SHARE_REJECTED_FILES, false))

        val rejected = Uri.parse("content://example.test/synthetic")
        val withFile = Intent(bodyOnly).putExtra(Intent.EXTRA_STREAM, rejected)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val partial = checkNotNull(ComposeShareActivity.sanitise(ctx, withFile) { false })
        assertEquals(body, partial.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(partial.clipData)
        assertTrue(partial.getBooleanExtra(ComposeShareActivity.EXTRA_SHARE_REJECTED_FILES, false))
        assertEquals(0, partial.getIntExtra(ComposeActivity.EXTRA_SHARE_FILES_SKIPPED, 0))
        withFile.removeExtra(Intent.EXTRA_TEXT)
        assertNull(ComposeShareActivity.sanitise(ctx, withFile) { false })

        val duplicated = Intent(bodyOnly).putExtra(Intent.EXTRA_STREAM, rejected)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                clipData = ClipData.newRawUri("Synthetic", rejected)
            }
        val accepted = checkNotNull(ComposeShareActivity.sanitise(ctx, duplicated) { true })
        assertEquals(1, accepted.clipData?.itemCount)
        assertFalse(accepted.getBooleanExtra(ComposeShareActivity.EXTRA_SHARE_REJECTED_FILES, false))
    }    @Test fun longSharedTextUsesActualUtf8EditorBudgetAndNeverBreaksUnicode() {
        val shared = "Synthetic text ".repeat(6000)
        val sanitised = checkNotNull(ComposeShareActivity.sanitise(ctx,
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, shared)) { false })
        assertEquals(shared, sanitised.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse(sanitised.getBooleanExtra(ComposeActivity.EXTRA_SHARE_TEXT_TRUNCATED, false))
        val (text, shortened) = com.shomer.email.ui.ShareTextSeed.fit("A😀B", 5)
        assertEquals("A😀", text)
        assertTrue(shortened)
    }

}
