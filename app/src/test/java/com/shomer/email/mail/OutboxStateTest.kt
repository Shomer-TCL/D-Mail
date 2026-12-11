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
