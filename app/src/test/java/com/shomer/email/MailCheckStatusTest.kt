package com.shomer.email

import com.shomer.email.notify.MailCheckStatus
import com.shomer.email.notify.MailCheckStatus.Outcome
import com.shomer.email.notify.MailCheckStatus.success
import java.net.SocketTimeoutException
import javax.mail.AuthenticationFailedException
import javax.mail.FolderNotFoundException
import javax.mail.MessagingException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class MailCheckStatusTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun firstCheckAndDisabledOrUnavailableAreNotSuccessfulNoMail() {
        val unseen = MailCheckStatus.read(ctx, "never")
        assertEquals(Outcome.NEVER, unseen.visible(enabled = true, available = true))
        assertEquals(Outcome.DISABLED, unseen.visible(enabled = false, available = true))
        assertEquals(Outcome.UNAVAILABLE, unseen.visible(enabled = true, available = false))
        assertEquals(0L, unseen.lastSuccess)
        assertTrue(MailCheckStatus.state(ctx).edit().success("never", 100L, Outcome.NO_NEW).commit())
        val checked = MailCheckStatus.read(ctx, "never")
        assertEquals(Outcome.NO_NEW, checked.visible(enabled = true, available = true))
        assertEquals(Outcome.UNAVAILABLE, checked.visible(enabled = true, available = false))
        assertEquals(100L, checked.lastSuccess)
    }

    @Test fun failureRetainsPriorSuccessAndStoresNoDiagnosticText() {
        val prefs = MailCheckStatus.state(ctx)
        assertTrue(prefs.edit().success("alice", 100L, Outcome.NEW).commit())
        val authentication = AuthenticationFailedException("private raw server response")
        MailCheckStatus.failed(ctx, "alice", 200L, MailCheckStatus.exception(authentication))
        assertEquals(MailCheckStatus.Snapshot(Outcome.SIGN_IN, 100L, 200L),
            MailCheckStatus.read(ctx, "alice"))
        assertFalse(prefs.all.toString().contains(authentication.message.orEmpty()))
        assertEquals(Outcome.NEVER, MailCheckStatus.read(ctx, "bob").outcome)
        assertTrue(prefs.edit().success("alice", 300L, Outcome.READY).commit())
        assertEquals(MailCheckStatus.Snapshot(Outcome.READY, 300L, 300L),
            MailCheckStatus.read(ctx, "alice"))
    }

    @Test fun classifiedFailuresHaveDistinctOutcomes() {
        assertEquals(Outcome.SECURITY, MailCheckStatus.exception(
            MessagingException("wrapper", SSLHandshakeException("TLS"))))
        assertEquals(Outcome.NETWORK, MailCheckStatus.exception(SocketTimeoutException()))
        assertEquals(Outcome.INBOX, MailCheckStatus.exception(FolderNotFoundException()))
        assertEquals(Outcome.SERVER, MailCheckStatus.exception(MessagingException("BAD")))
    }

    @Test fun forgettingOneAccountClearsCursorAndStatusOnlyForThatAccount() {
        val prefs = MailCheckStatus.state(ctx)
        assertTrue(prefs.edit().putLong("lastUid_a", 42L).putLong("uidValidity_a", 17L)
            .success("a", 100L, Outcome.NEW).success("b", 200L, Outcome.NO_NEW).commit())
        MailCheckStatus.forget(ctx, "a")
        assertEquals(Outcome.NEVER, MailCheckStatus.read(ctx, "a").outcome)
        assertFalse(prefs.contains("lastUid_a"))
        assertFalse(prefs.contains("uidValidity_a"))
        assertEquals(Outcome.NO_NEW, MailCheckStatus.read(ctx, "b").outcome)
    }
}
