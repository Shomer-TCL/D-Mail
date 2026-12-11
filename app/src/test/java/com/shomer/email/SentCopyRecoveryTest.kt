package com.shomer.email

import android.app.Application
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.SentCopy
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class SentCopyRecoveryTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun account(id: String) = MailAccount(id, "", "$id@example.invalid", "unused",
        "imap.example.invalid", 993, true, "smtp.example.invalid", 465, true)

    @Test fun exhaustedCopyIsKeptAndRetryTouchesOnlyItsAccount() {
        val first = account("a")
        val second = account("b")
        val a = File(SentCopy.dir(ctx), "a__1.eml").apply { writeText("first") }
        val b = File(SentCopy.dir(ctx), "b__1.eml").apply { writeText("second") }
        val accounts = mapOf(first.id to first, second.id to second)
        repeat(SentCopy.MAX_RUNS) {
            val retry = SentCopy.runOnce(ctx, { false }, accounts::get) { _, _ -> throw IOException("stand-in error") }
            assertEquals(it < SentCopy.MAX_RUNS - 1, retry)
        }
        assertEquals("first", a.readText())
        assertEquals("second", b.readText())
        assertEquals(1, SentCopy.status(ctx, first.id).failed)
        assertFalse(SentCopy.hasWaiting(ctx))

        SentCopy.resetAttempts(ctx, first.id)
        assertEquals(1, SentCopy.status(ctx, first.id).pending)
        assertEquals(1, SentCopy.status(ctx, second.id).failed)
        val retried = mutableListOf<String>()
        assertFalse(SentCopy.runOnce(ctx, { false }, accounts::get) { account, _ ->
            retried.add(account.id)
            ImapService.SentCopy.ALREADY_THERE
        })
        assertEquals(listOf(first.id), retried)
        assertFalse(a.exists())
        assertTrue(b.exists())
    }

    @Test fun noSentFolderParksCopyWithoutReplayingOrDeleting() {
        val account = account("solo")
        val file = File(SentCopy.dir(ctx), "solo__1.eml").apply { writeText("original bytes") }
        assertFalse(SentCopy.runOnce(ctx, { false }, { account }) { _, _ -> ImapService.SentCopy.NO_SENT_FOLDER })
        assertEquals("original bytes", file.readText())
        assertEquals(SentCopy.Status(0, 1, 1), SentCopy.status(ctx, account.id))
        assertFalse(SentCopy.runOnce(ctx, { false }, { account }) { _, _ -> error("must stay parked") })
    }
}
