package com.shomer.email

import android.app.Activity
import android.content.Intent
import android.os.Parcel
import android.view.View
import android.widget.EditText
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.PendingTextBudget
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.ComposeLaunchSeed
import com.shomer.email.ui.ComposeSeed
import com.shomer.email.ui.MessageComposeActions
import kotlinx.coroutines.runBlocking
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
class ComposeLaunchTrialTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val account = MailAccount("launch-trial", "", "david@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)

    private fun source(text: String) = MailDb.CachedMessage(account.id, "INBOX", 7L, "Aaron", "aaron@example.test",
        "Schedule", 0L, true, false, false, text, null, 0, true, null,
        uidValidity = 42L, replyToAddresses = "", originalToAddresses = account.email,
        originalCcAddresses = "moshe@example.test", messageId = "<id@example.test>")

    private fun seed() {
        AccountStore.save(ctx, account)
        Settings.setSignature(ctx, account.id, "David")
        assertTrue(MailDb.get(ctx).observeMailbox(account.id, "INBOX", 42L, ImapService.observationBarrier()))
    }

    private fun launch(text: String): Intent {
        val owner = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            runBlocking { assertNull(MessageComposeActions.reply(owner.get(), account, source(text), true)) }
            return checkNotNull(shadowOf(owner.get()).nextStartedActivity)
        } finally { owner.pause().stop().destroy() }
    }

    @Test fun largeReplyNoArtificialIntentTruncationAndExactRecovery() {
        seed()
        val text = "Long line 😀\r\n".repeat(7000)
        assertTrue(text.length > 48_000)
        val intent = launch(text)
        assertFalse(intent.hasExtra(ComposeActivity.EXTRA_BODY))
        val parcel = Parcel.obtain()
        try { intent.writeToParcel(parcel, 0); assertTrue(parcel.dataSize() < 20_000) }
        finally { parcel.recycle() }
        val token = checkNotNull(intent.getStringExtra(ComposeLaunchSeed.EXTRA))
        val expected = checkNotNull(ComposeSeed.formatForDraft("\n\n", text, true, "David")).first.full
        assertEquals(expected, ComposeLaunchSeed(ctx).load(token, account.id)?.pending?.body)
        val controller = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        try {
            val a = controller.get()
            assertTrue(a.composerReady)
            assertEquals("", a.findViewById<EditText>(R.id.replyQuoteEditor).text.toString())
            assertEquals(View.GONE, a.findViewById<EditText>(R.id.replyQuoteEditor).visibility)
            assertEquals(expected, ComposerJournal(ctx).get(token)?.draft?.body)
            assertNull(ComposeLaunchSeed(ctx).load(token, account.id))
            assertEquals("moshe@example.test", ComposerJournal(ctx).get(token)?.draft?.cc)
            assertEquals("<id@example.test>", ComposerJournal(ctx).get(token)?.draft?.inReplyTo)
            a.findViewById<View>(R.id.replyQuoteEdit).performClick()
            a.findViewById<EditText>(R.id.replyQuoteEditor).setText("Uncommitted changed quote")
            a.findViewById<View>(R.id.replyQuoteCancel).performClick()
            assertEquals("", a.findViewById<EditText>(R.id.replyQuoteEditor).text.toString())
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            ComposerJournal(ctx).awaitWrites()
            assertEquals(expected, ComposerJournal(ctx).get(token)?.draft?.body)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun changingAccountOrMailboxEpochRejectsPrivateSeed() {
        seed()
        val changed = launch("Message")
        val token = checkNotNull(changed.getStringExtra(ComposeLaunchSeed.EXTRA))
        assertNull(ComposeLaunchSeed(ctx).load(token, "another-account"))
        AccountStore.save(ctx, account.copy(password = "new-synthetic"))
        assertNull(ComposeLaunchSeed(ctx).load(token, account.id))
        // Fresh stage for the updated exact configuration.
        AccountStore.save(ctx, account)
        assertTrue(MailDb.get(ctx).observeMailbox(account.id, "INBOX", 42L, ImapService.observationBarrier()))
        val mailbox = launch("Message")
        val next = checkNotNull(mailbox.getStringExtra(ComposeLaunchSeed.EXTRA))
        assertTrue(MailDb.get(ctx).observeMailbox(account.id, "INBOX", 43L, ImapService.observationBarrier()))
        assertNull(ComposeLaunchSeed(ctx).load(next, account.id))
    }

    @Test fun onlyTrueDraftUtf8LimitTruncatesAndNeverSplitsUnicodePair() {
        val input = "😀".repeat(140_000)
        val result = checkNotNull(ComposeSeed.formatForDraft("\n\n", input, true, "David"))
        assertTrue(result.second)
        assertTrue(result.first.full.toByteArray(Charsets.UTF_8).size <= PendingTextBudget.MAX_BODY_BYTES)
        assertFalse(result.first.full.last().isHighSurrogate())
        val normal = "A\r\nB"
        val old = ComposeSeed.formatBody("\n\n", normal, true, 4096).text
        assertEquals(com.shomer.email.ui.ReplyQuote.seed(old, "David", true, true).full,
            ComposeSeed.formatForDraft("\n\n", normal, true, "David")!!.first.full)
    }

    @Test fun actualOmissionDialogDefaultsContinueAndOnlyFreshPhysicalPressContinues() {
        seed()
        com.shomer.email.input.SoftKeys.setMode(ctx, "custom")
        com.shomer.email.input.SoftKeys.setCustomCodes(ctx, android.view.KeyEvent.KEYCODE_SOFT_LEFT,
            android.view.KeyEvent.KEYCODE_SOFT_RIGHT)
        val owner = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true)
        try {
            fun show() = runBlocking {
                checkNotNull(MessageComposeActions.reply(owner.get(), account,
                    source("unused").copy(bodyFetched = false, bodyPlain = null), false))
            }
            fun focus(dialog: androidx.appcompat.app.AlertDialog) {
                val decor = checkNotNull(dialog.window).decorView
                // Dialog.show() can return before Robolectric lays out and attaches
                // the window. Deliver focus only to the actual attached root.
                fun viewRoot(): Any? = org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any?>(
                    decor, "getViewRootImpl")
                awaitComposeCondition("Omission dialog window did not attach") {
                    dialog.isShowing && decor.isAttachedToWindow && viewRoot() != null
                }
                val root = checkNotNull(viewRoot())
                org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowViewRootImpl>(root)
                    .callWindowFocusChanged(true)
                awaitComposeCondition("Omission dialog did not acquire window focus") {
                    dialog.isShowing && decor.hasWindowFocus()
                }
            }
            fun key(dialog: androidx.appcompat.app.AlertDialog, code: Int, action: Int, time: Long, repeat: Int = 0) {
                dialog.dispatchKeyEvent(android.view.KeyEvent(time, time + action + repeat, action, code, repeat))
            }
            val cancel = show()
            focus(cancel)
            assertTrue(cancel.getButton(android.content.DialogInterface.BUTTON_POSITIVE).hasFocus())
            assertEquals("Continue", cancel.getButton(android.content.DialogInterface.BUTTON_POSITIVE).text.toString())
            key(cancel, android.view.KeyEvent.KEYCODE_SOFT_LEFT, android.view.KeyEvent.ACTION_DOWN, 1)
            key(cancel, android.view.KeyEvent.KEYCODE_SOFT_LEFT, android.view.KeyEvent.ACTION_UP, 1)
            awaitComposeCondition("Cancel did not dismiss omission dialog") { !cancel.isShowing }
            assertFalse(cancel.isShowing)
            assertNull(shadowOf(owner.get()).nextStartedActivity)
            val proceed = show()
            focus(proceed)
            key(proceed, android.view.KeyEvent.KEYCODE_SOFT_RIGHT, android.view.KeyEvent.ACTION_UP, 2)
            key(proceed, android.view.KeyEvent.KEYCODE_SOFT_RIGHT, android.view.KeyEvent.ACTION_DOWN, 3)
            key(proceed, android.view.KeyEvent.KEYCODE_SOFT_RIGHT, android.view.KeyEvent.ACTION_DOWN, 3, 1)
            key(proceed, android.view.KeyEvent.KEYCODE_SOFT_RIGHT, android.view.KeyEvent.ACTION_UP, 3)
            assertTrue(proceed.isShowing)
            assertNull(shadowOf(owner.get()).nextStartedActivity)
            key(proceed, android.view.KeyEvent.KEYCODE_SOFT_RIGHT, android.view.KeyEvent.ACTION_DOWN, 4)
            key(proceed, android.view.KeyEvent.KEYCODE_SOFT_RIGHT, android.view.KeyEvent.ACTION_UP, 4)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val launched = checkNotNull(shadowOf(owner.get()).nextStartedActivity)
            val token = checkNotNull(launched.getStringExtra(ComposeLaunchSeed.EXTRA))
            assertEquals("\n\n-- \nDavid", ComposeLaunchSeed(ctx).load(token, account.id)?.pending?.body)
            assertFalse(launched.hasExtra(ComposeActivity.EXTRA_BODY))
        } finally { owner.pause().stop().destroy() }
    }

    @Test fun forwardSplitRetainsExactlyThePreviousForwardedBodyAndSignature() {
        val prefix = "\n\nForwarded header\n\n"
        val original = "Message with CR\r\n and emoji 😀."
        val previous = com.shomer.email.ui.ReplyQuote.seed(prefix + original, "David", true, false).full
        val plan = checkNotNull(ComposeSeed.formatForDraft(prefix, original, false, "David", splitForward = true))
        assertFalse(plan.second)
        assertEquals(previous, plan.first.full)
        assertEquals("\n\n-- \nDavid", plan.first.editable)
        assertTrue(plan.first.quote.orEmpty().contains(original))
    }
}
