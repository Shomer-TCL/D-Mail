package com.shomer.email

import android.content.Intent
import android.widget.ListView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.db.MailDb
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.SmtpRoute
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.OutboxActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only synthetic durable rows, offline emulator, no actual mail submission. */
@RunWith(AndroidJUnit4::class)
class OutboxRecoveryDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun waitFor(label: String, condition: () -> Boolean) {
        repeat(80) {
            var ready = false
            inst.runOnMainSync { ready = condition() }
            if (ready) return
            Thread.sleep(150)
        }
        fail("Timed out: $label")
    }

    @Test fun nativeOutboxShowsExactAccountAndCompleteUncertainMessage() {
        val id = "outbox-device-${System.nanoTime()}"
        val other = "$id-other"
        val db = MailDb.get(ctx)
        fun account(key: String) = MailAccount(key, key, "$key@example.test", "unused",
            "127.0.0.1", 993, true, "127.0.0.1", 465, true)
        val first = account(id)
        val second = account(other)
        AccountStore.save(ctx, first)
        AccountStore.save(ctx, second)
        val text = "Original recovery body\n" + "Synthetic message line\n".repeat(28) + "Exact end marker"
        fun row(a: MailAccount, subject: String, body: String) = db.savePending(PendingMail.OUTBOX,
            MailDb.Pending(accountId = a.id, to = "recipient@example.test", cc = "cc@example.test",
                subject = subject, body = body, attempts = OutboxState.UNCERTAIN, smtpRoute = SmtpRoute.from(a)))
        val original = row(first, "Recover me", text)
        val foreign = row(second, "Other account", "Do not display")
        val revision = AccountStore.versioned(ctx).single { it.account.id == id }.configurationRevision
        val activity = inst.startActivitySync(Intent(ctx, OutboxActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(OutboxActivity.EXTRA_ACCOUNT, id)
            .putExtra(OutboxActivity.EXTRA_REVISION, revision)) as OutboxActivity
        try {
            val list = activity.findViewById<ListView>(R.id.outboxList)
            val detail = activity.findViewById<TextView>(R.id.outboxDetail)
            waitFor("exact account has one queued row") {
                list.isShown && list.isEnabled && list.adapter?.count == 1
            }
            inst.runOnMainSync {
                val adapter = list.adapter
                assertTrue(list.performItemClick(adapter.getView(0, null, list), 0, adapter.getItemId(0)))
            }
            waitFor("complete native message is displayed") {
                detail.isShown && detail.text.toString().contains(text)
            }
            inst.runOnMainSync {
                val displayed = detail.text.toString()
                assertTrue(displayed.contains("recipient@example.test"))
                assertTrue(displayed.contains("cc@example.test"))
                assertTrue(displayed.contains("Recover me"))
                assertFalse(displayed.contains("Do not display"))
            }
            assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, original)?.attempts)
            assertEquals(text, db.pending(PendingMail.OUTBOX, original)?.body)
            assertEquals(OutboxState.UNCERTAIN, db.pending(PendingMail.OUTBOX, foreign)?.attempts)
        } finally {
            inst.runOnMainSync { activity.finish() }
            db.removeOutbox(original, OutboxState.UNCERTAIN)
            db.removeOutbox(foreign, OutboxState.UNCERTAIN)
            AccountStore.remove(ctx, id)
            AccountStore.remove(ctx, other)
        }
    }
}
