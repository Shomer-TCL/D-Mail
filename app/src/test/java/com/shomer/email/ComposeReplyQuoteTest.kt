package com.shomer.email

import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.ComposeSeed
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ComposeReplyQuoteTest {
    @Test fun previewPagingAndExplicitQuoteEditPreserveExactRecoveryAndSavedDraft() {
        val ctx = RuntimeEnvironment.getApplication()
        val account = MailAccount("quote-editor", "", "me@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, account)
        Settings.setSignature(ctx, account.id, "Signature")
        val source = buildString {
            append("Immediate previous")
            (1..21).forEach { append('\n').append("> ".repeat(it)).append("Older $it") }
        }
        val given = ComposeSeed.formatBody("\n\n", source, true, 4096).text
        val base = Intent(ctx, ComposeActivity::class.java)
            .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
            .putExtra(ComposeActivity.EXTRA_FOCUS_REPLY_BODY, true)
            .putExtra(ComposeActivity.EXTRA_TO, "sender@example.test")
            .putExtra(ComposeActivity.EXTRA_CC, "copy@example.test")
            .putExtra(ComposeActivity.EXTRA_SUBJECT, "Re: Fixture")
            .putExtra(ComposeActivity.EXTRA_IN_REPLY_TO, "<previous@example.test>")
            .putExtra(ComposeActivity.EXTRA_REFERENCES, "<first@example.test> <previous@example.test>")
            .putExtra(ComposeActivity.EXTRA_BODY, given)
        val controller = Robolectric.buildActivity(ComposeActivity::class.java, base).setup().awaitComposer()
        val journal = ComposerJournal(ctx)
        try {
            val a = controller.get()
            val edit = a.findViewById<EditText>(R.id.composeBody)
            val quote = a.findViewById<EditText>(R.id.replyQuoteEditor)
            val preview = a.findViewById<TextView>(R.id.replyQuotePreview)
            val load = a.findViewById<Button>(R.id.replyQuoteMore)
            assertEquals("\n\n-- \nSignature", edit.text.toString())
            assertEquals("", quote.text.toString())
            assertEquals(View.GONE, quote.visibility)
            assertFalse(preview.isFocusable)
            awaitComposeCondition("Actual quote preview") { preview.text.toString().trim() == "Immediate previous" }
            assertEquals("Immediate previous", preview.text.toString().trim())
            assertEquals(View.VISIBLE, load.visibility)
            load.performClick()
            assertTrue(preview.text.contains("Older 1"))
            assertFalse(preview.text.contains("Older 21"))
            a.findViewById<Button>(R.id.replyQuoteEdit).performClick()
            assertEquals(View.VISIBLE, quote.visibility)
            assertEquals(given, quote.text.toString())
            edit.setText("New reply" + edit.text)
            quote.setText(given.replace("Older 21", "Manually edited oldest"))
            a.findViewById<Button>(R.id.replyQuoteEdit).performClick()
            assertEquals(View.GONE, quote.visibility)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            journal.awaitWrites()
            val saved = journal.list(account.id).single().draft
            val exact = "New reply\n\n-- \nSignature" + given.replace("Older 21", "Manually edited oldest")
            assertEquals(exact, saved.body)
            assertEquals("New reply\n\n-- \nSignature".length, saved.replyQuoteOffset)
            assertEquals("sender@example.test", saved.to)
            assertEquals("copy@example.test", saved.cc)
            assertEquals("Re: Fixture", saved.subject)
            assertEquals("<previous@example.test>", saved.inReplyTo)
            assertEquals("<first@example.test> <previous@example.test>", saved.refs)
            val db = MailDb.get(ctx)
            val id = db.savePending(PendingMail.DRAFTS, saved.copy(id = 0))
            assertEquals(exact, db.pending(PendingMail.DRAFTS, id)?.body)
            assertEquals(saved.replyQuoteOffset, db.pending(PendingMail.DRAFTS, id)?.replyQuoteOffset)
            controller.recreate()
            controller.awaitComposer()
            val restored = controller.get()
            assertEquals("New reply\n\n-- \nSignature", restored.findViewById<EditText>(R.id.composeBody).text.toString())
            assertEquals("", restored.findViewById<EditText>(R.id.replyQuoteEditor).text.toString())
            restored.findViewById<View>(R.id.replyQuoteEdit).performClick()
            assertEquals(given.replace("Older 21", "Manually edited oldest"),
                restored.findViewById<EditText>(R.id.replyQuoteEditor).text.toString())
            restored.findViewById<View>(R.id.replyQuoteCancel).performClick()
            val reopened = Robolectric.buildActivity(ComposeActivity::class.java,
                Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
                    .putExtra(ComposeActivity.EXTRA_DRAFT_ID, id)).setup().awaitComposer()
            try {
                assertEquals("New reply\n\n-- \nSignature", reopened.get().findViewById<EditText>(R.id.composeBody).text.toString())
                assertEquals("", reopened.get().findViewById<EditText>(R.id.replyQuoteEditor).text.toString())
                reopened.get().findViewById<View>(R.id.replyQuoteEdit).performClick()
                assertEquals(given.replace("Older 21", "Manually edited oldest"),
                    reopened.get().findViewById<EditText>(R.id.replyQuoteEditor).text.toString())
            } finally { reopened.pause().stop().destroy() }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun actualComposerCanReachLastHistoryAfterSixtyFourAndReturnWithoutChangingQuote() {
        val ctx = RuntimeEnvironment.getApplication()
        val account = MailAccount("deep-quote-editor", "", "me@example.test", "unused",
            "127.0.0.1", 1, true, "127.0.0.1", 1, true)
        AccountStore.save(ctx, account)
        val source = buildString {
            append("Immediate previous")
            (1..70).forEach { append('\n').append("> ".repeat(it)).append("History section $it.") }
        }
        val given = ComposeSeed.formatBody("\n\n", source, true, 32768).text
        val intent = Intent(ctx, ComposeActivity::class.java)
            .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
            .putExtra(ComposeActivity.EXTRA_FOCUS_REPLY_BODY, true)
            .putExtra(ComposeActivity.EXTRA_TO, "sender@example.test")
            .putExtra(ComposeActivity.EXTRA_SUBJECT, "Re: Fixture")
            .putExtra(ComposeActivity.EXTRA_BODY, given)
        val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        try {
            val activity = controller.get()
            val preview = activity.findViewById<TextView>(R.id.replyQuotePreview)
            val more = activity.findViewById<Button>(R.id.replyQuoteMore)
            val previous = activity.findViewById<Button>(R.id.replyQuotePrevious)
            awaitComposeCondition("Prepared deep quote") { preview.text.toString().trim() == "Immediate previous" && more.visibility == View.VISIBLE }
            repeat(24) {
                assertEquals("Load button available for page $it", View.VISIBLE, more.visibility)
                more.performClick()
            }
            assertTrue(preview.text.contains("History section 70."))
            assertFalse(preview.text.contains("History section 69."))
            assertEquals(View.GONE, more.visibility)
            assertEquals(View.VISIBLE, previous.visibility)
            previous.performClick()
            assertTrue(preview.text.contains("History section 69."))
            assertFalse(preview.text.contains("History section 70."))
            assertEquals(View.VISIBLE, more.visibility)
            activity.findViewById<Button>(R.id.replyQuoteEdit).performClick()
            assertEquals(given, activity.findViewById<EditText>(R.id.replyQuoteEditor).text.toString())
        } finally { controller.pause().stop().destroy() }
    }

}
