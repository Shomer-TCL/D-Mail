package com.shomer.email.mail

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import javax.mail.Session
import javax.mail.internet.MimeMessage
import org.junit.Assert.*
import org.junit.Test

class MailPartLimitsTest {
    private val account = MailAccount("parts", "", "sender@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)

    @Test fun fullOutgoingMessageRoundTripsThroughReaderAtLimit() {
        val file = File.createTempFile("attachment", ".bin")
        try {
            file.writeBytes(byteArrayOf(1))
            val parts = List(MailPartLimits.MAX_DRAFT_ATTACHMENTS) { index ->
                SmtpService.Attachment(file, "attachment-$index.bin", "application/octet-stream")
            }
            val draft = SmtpService(account).buildMessage("to@example.test", "", "Subject", "Body", parts)
            val wire = ByteArrayOutputStream().also(draft::writeTo).toByteArray()
            val received = MimeMessage(Session.getInstance(Properties()), wire.inputStream())
            val parsed = BodyExtractor.extract(received)
            assertEquals("Body", parsed.plain)
            assertEquals(parts.size, parsed.blockedParts)
            assertEquals(parts.last().name, parsed.attachments.last().name)
            assertThrows(IllegalArgumentException::class.java) {
                SmtpService(account).buildMessage("to@example.test", "", "Subject", "Body", parts + parts.last())
            }
        } finally {
            file.delete()
        }
    }
}
