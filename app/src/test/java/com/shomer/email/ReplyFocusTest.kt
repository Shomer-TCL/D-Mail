package com.shomer.email

import android.app.Activity
import android.content.Intent
import android.widget.EditText
import android.widget.TextView
import android.view.View
import com.shomer.email.db.MailDb
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.ImapService
import kotlinx.coroutines.runBlocking
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.MessageComposeActions
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ReplyFocusTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val account = MailAccount("reply-focus", "", "me@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)
    private val source = MailDb.CachedMessage(account.id, "INBOX", 7L, "Sender", "sender@example.test",
        "Subject", 0L, true, false, false, "Original message", null, 0, true, null,
        uidValidity = 42L, replyToAddresses = "", originalToAddresses = account.email,
        originalCcAddresses = "copy@example.test")

    private fun seed() {
        AccountStore.save(ctx, account)
        Settings.setSignature(ctx, account.id, "My signature")
        assertTrue(MailDb.get(ctx).observeMailbox(account.id, "INBOX", 42L, ImapService.observationBarrier()))
    }

    private fun actionIntent(reply: Boolean, all: Boolean = false): Intent {
        // Exercise the actual common reader/inbox launch path, including MIME reply
        // routing, source without Message-ID, and bounded quoted-text preparation.
        val owner = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            runBlocking {
                if (reply) assertNull(MessageComposeActions.reply(owner.get(), account, source, all))
                else assertNull(MessageComposeActions.forward(owner.get(), account, source))
            }
            return checkNotNull(shadowOf(owner.get()).nextStartedActivity)
        } finally {
            owner.pause().stop().destroy()
        }
    }

    @Test fun replyAndReplyAllStartBeforeSignatureAndQuoteEvenWithoutMessageId() {
        seed()
        for (all in listOf(false, true)) {
            val intent = actionIntent(reply = true, all = all)
            assertTrue(intent.getBooleanExtra(ComposeActivity.EXTRA_FOCUS_REPLY_BODY, false))
            assertEquals("", intent.getStringExtra(ComposeActivity.EXTRA_IN_REPLY_TO))
            val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
            try {
                val activity = controller.get()
                val body = activity.findViewById<EditText>(R.id.composeBody)
                assertTrue(body.hasFocus())
                assertEquals(0, body.selectionStart)
                assertEquals(0, body.selectionEnd)
                assertTrue(body.text.toString().contains("My signature"))
                assertFalse(body.text.toString().contains("> Original message"))
                val quote = activity.findViewById<EditText>(R.id.replyQuoteEditor)
                assertEquals(View.GONE, quote.visibility)
                assertEquals("", quote.text.toString()) // no eager large hidden EditText
                awaitComposeCondition("Previous message preview") {
                    activity.findViewById<TextView>(R.id.replyQuotePreview).text.toString() == "Original message"
                }
                activity.findViewById<View>(R.id.replyQuoteEdit).performClick()
                assertEquals("\n\n> Original message", quote.text.toString())
                activity.findViewById<View>(R.id.replyQuoteCancel).performClick()
                assertEquals("", quote.text.toString())
                assertEquals(all, activity.findViewById<EditText>(R.id.composeCc).text.contains("copy@example.test"))
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    @Test fun composeAndForwardKeepExistingFocusPolicy() {
        seed()
        val intents = listOf(Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id),
            actionIntent(reply = false))
        for (intent in intents) {
            assertFalse(intent.getBooleanExtra(ComposeActivity.EXTRA_FOCUS_REPLY_BODY, false))
            val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
            try {
                val activity = controller.get()
                assertFalse(activity.findViewById<EditText>(R.id.composeBody).hasFocus())
                assertTrue(activity.findViewById<EditText>(R.id.composeTo).text.isEmpty())
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    @Test fun recreationPreservesUserChosenFocusAndSelectionInsteadOfResettingReply() {
        seed()
        val intent = actionIntent(reply = true)
        val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent)
            .setup().awaitComposer().windowFocusChanged(true)
        val state = android.os.Bundle()
        val originalText: String
        try {
            val original = controller.get()
            awaitSyncUi("Reply preview and original window must be ready") {
                original.findViewById<TextView>(R.id.replyQuotePreview).text.toString() == "Original message" &&
                    original.window.decorView.hasWindowFocus()
            }
            layoutFlip(original)
            original.findViewById<View>(R.id.replyRecipientSummary).performClick()
            val subject = original.findViewById<EditText>(R.id.composeSubject)
            val body = original.findViewById<EditText>(R.id.composeBody)
            // Settle real expanded ScrollView bounds, then simulate navigation
            // from the body to the subject. A collapsed, unmeasured header can
            // otherwise take focus back during Robolectric's first traversal.
            layoutFlip(original)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            layoutFlip(original)
            assertTrue(subject.isShown)
            assertTrue(body.requestFocus())
            body.setSelection(4)
            assertTrue(subject.requestFocus())
            subject.setSelection(2)
            awaitSyncUi("User-selected subject must own focus in the visible editor", {
                "focus=${original.currentFocus?.id}, subject=${subject.id}, attached=${subject.isAttachedToWindow}, bounds=${subject.width}x${subject.height}"
            }) { original.currentFocus === subject && subject.hasFocus() }
            assertEquals(2, subject.selectionStart)
            assertEquals(4, body.selectionStart)
            originalText = body.text.toString()
        } finally {
            controller.pause().saveInstanceState(state).stop().destroy()
        }
        // Prove the real lifecycle saved the user's focus and caret, rather
        // than injecting a fabricated target into the restoration bundle.
        assertEquals(R.id.composeSubject, state.getInt("focus"))
        assertArrayEquals(intArrayOf(2, 2), state.getIntArray("selection:${R.id.composeSubject}"))
        assertArrayEquals(intArrayOf(4, 4), state.getIntArray("selection:${R.id.composeBody}"))
        val restoredController = Robolectric.buildActivity(ComposeActivity::class.java, intent)
            .create(state).start().restoreInstanceState(state).resume().visible()
            .awaitComposer().windowFocusChanged(true)
        try {
            val restored = restoredController.get()
            val restoredSubject = restored.findViewById<EditText>(R.id.composeSubject)
            val restoredBody = restored.findViewById<EditText>(R.id.composeBody)
            layoutFlip(restored)
            awaitSyncUi("Restored subject must regain actual focus after layout", {
                "focus=${restored.currentFocus?.id}, subject=${restoredSubject.id}, attached=${restoredSubject.isAttachedToWindow}, bounds=${restoredSubject.width}x${restoredSubject.height}"
            }) { restoredSubject.isAttachedToWindow && restored.currentFocus === restoredSubject && restoredSubject.hasFocus() }
            assertTrue(restoredSubject.hasFocus())
            assertEquals(2, restoredSubject.selectionStart)
            assertEquals(4, restoredBody.selectionStart)
            assertEquals(originalText, restoredBody.text.toString())
        } finally {
            restoredController.pause().stop().destroy()
        }
    }

    @Test fun savedDraftNeverUsesFreshReplyFocusEvenWithStaleLaunchExtra() {
        seed()
        val db = MailDb.get(ctx)
        val id = db.savePending(PendingMail.DRAFTS, MailDb.Pending(accountId = account.id,
            to = "sender@example.test", cc = "", subject = "Draft reply", body = "Preserved draft"))
        val intent = actionIntent(reply = true).putExtra(ComposeActivity.EXTRA_DRAFT_ID, id)
        val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        try {
            val body = controller.get().findViewById<EditText>(R.id.composeBody)
            assertEquals("Preserved draft", body.text.toString())
            assertFalse(body.hasFocus())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
