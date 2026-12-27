package com.shomer.email.mail

import com.sun.mail.smtp.SMTPAddressFailedException
import com.sun.mail.smtp.SMTPSendFailedException
import javax.mail.SendFailedException
import javax.mail.internet.InternetAddress
import org.junit.Assert.*
import org.junit.Test

class OutboxStateTest {
    @Test fun safeClaimsRecoverButHandoffsBecomeUncertain() {
        for (attempt in 0 until OutboxState.LIMIT) {
            assertEquals(attempt, OutboxState.restore(OutboxState.claim(attempt)))
            assertEquals(OutboxState.UNCERTAIN, OutboxState.restore(OutboxState.handoff(attempt)))
            assertTrue(OutboxState.schedule(OutboxState.claim(attempt)))
            assertTrue(OutboxState.schedule(OutboxState.handoff(attempt)))
        }
        assertFalse(OutboxState.ready(OutboxState.UNCERTAIN))
        assertFalse(OutboxState.schedule(OutboxState.UNCERTAIN))
        assertFalse(OutboxState.unsent(OutboxState.UNCERTAIN))
        assertTrue(OutboxState.schedule(OutboxState.ACCEPTED))
        assertFalse(OutboxState.ready(OutboxState.ACCEPTED))
        assertFalse(OutboxState.schedule(OutboxState.LIMIT))
    }

    @Test fun manualRetryAuthorizesOnlyOneFurtherAttempt() {
        val queued = OutboxState.MANUAL_RETRY
        assertTrue(OutboxState.ready(queued))
        assertTrue(OutboxState.schedule(queued))
        assertFalse(OutboxState.unsent(queued))
        assertEquals(OutboxState.MANUAL_CLAIM, OutboxState.claim(queued))
        assertEquals(OutboxState.MANUAL_HANDOFF, OutboxState.handoff(queued))
        assertTrue(OutboxState.handoffPhase(OutboxState.MANUAL_HANDOFF))
        for (phase in listOf(OutboxState.MANUAL_CLAIM, OutboxState.MANUAL_HANDOFF)) {
            assertTrue(OutboxState.schedule(phase))
            assertEquals(OutboxState.UNCERTAIN, OutboxState.restore(phase))
            assertFalse(OutboxState.ready(OutboxState.restore(phase)))
            assertFalse(OutboxState.unsent(phase))
        }
        assertEquals(OutboxState.UNCERTAIN, OutboxState.blocked(queued))
        assertEquals(OutboxState.UNCERTAIN, OutboxState.failed(queued, false))
        assertEquals(OutboxState.UNCERTAIN, OutboxState.failed(queued, true))
        assertFalse(OutboxState.schedule(OutboxState.UNCERTAIN))
    }

    @Test fun cancelAndReconciliationNeverReleaseUncertainSmtp() {
        for (value in 0 until OutboxState.LIMIT) {
            assertEquals(OutboxState.CANCELED, OutboxState.canceled(value))
            assertEquals(OutboxState.CANCELED, OutboxState.canceled(OutboxState.claim(value)))
            assertNull(OutboxState.canceled(OutboxState.handoff(value)))
        }
        assertEquals(OutboxState.UNCERTAIN, OutboxState.canceled(OutboxState.MANUAL_RETRY))
        assertEquals(OutboxState.UNCERTAIN, OutboxState.canceled(OutboxState.MANUAL_CLAIM))
        assertNull(OutboxState.canceled(OutboxState.MANUAL_HANDOFF))
        assertTrue(OutboxState.unsent(OutboxState.CANCELED))
        assertFalse(OutboxState.schedule(OutboxState.CANCELED))
        for (phase in listOf(OutboxState.VERIFY_PENDING, OutboxState.VERIFIED_SENT, OutboxState.ACCEPTED_RETRY)) {
            assertTrue(OutboxState.schedule(phase))
            assertFalse(OutboxState.ready(phase))
            assertFalse(OutboxState.unsent(phase))
            assertNull(OutboxState.canceled(phase))
        }
    }

    @Test fun onlyDefiniteSmtpNegativesCanBeRetried() {
        val address = InternetAddress("synthetic@example.invalid")
        assertEquals(451, SmtpService.rejection(SMTPSendFailedException(".", 451, "try later",
            null, null, null, null)))
        assertEquals(550, SmtpService.rejection(SendFailedException("recipient refused",
            SMTPAddressFailedException(address, "RCPT TO:<synthetic@example.invalid>", 550, "unavailable"),
            null, null, null)))
        assertNull(SmtpService.rejection(java.io.EOFException("reply lost")))
        assertNull(SmtpService.rejection(SMTPSendFailedException("QUIT", 451, "lost",
            null, null, null, null)))
        assertNull(SmtpService.rejection(SMTPSendFailedException(".", 451, "partial delivery",
            null, arrayOf(address), null, null)))
    }

    @Test fun catchesInvalidAddressesBeforeQueueing() {
        SmtpService.validateRecipients("person@example.invalid", "other@example.invalid")
        assertThrows(Exception::class.java) { SmtpService.validateRecipients("   ", "") }
        assertThrows(Exception::class.java) { SmtpService.validateRecipients("not an address", "") }
    }
}
