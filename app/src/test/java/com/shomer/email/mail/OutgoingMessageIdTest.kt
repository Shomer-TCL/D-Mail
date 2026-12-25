package com.shomer.email.mail

import com.shomer.email.TestDMailApp
import com.shomer.email.db.MailDb
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class OutgoingMessageIdTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val account = MailAccount("message-id-fixture", "Local label", "sender@Example.TEST", "unused",
        "imap.server.example", 993, true, "smtp.server.example", 465, true,
        smtpUsername = "login@different.example")
    private val session get() = Session.getInstance(Properties())

    private fun serialize(message: MimeMessage): ByteArray =
        ByteArrayOutputStream().also(message::writeTo).toByteArray()

    private fun parse(bytes: ByteArray): MimeMessage = MimeMessage(session, ByteArrayInputStream(bytes))
    private fun mid(message: MimeMessage): String = checkNotNull(SentMessageIdentity.expected(message.getHeader("Message-ID")))

    @Test fun usesActualFromDomainNotSmtpHostLoginOrLocalHostAndKeepsThreadHeaders() {
        val first = SmtpService(account).buildMessage("to@example.test", "", "S", "Body",
            inReplyTo = "<original@elsewhere.example>", references = "<older@old.example> <original@elsewhere.example>")
        val parsed = parse(serialize(first))
        val id = mid(parsed)
        assertTrue(id.matches(Regex("<[0-9a-f-]{36}@example[.]test>")))
        assertEquals(account.email, (parsed.from.single() as InternetAddress).address)
        assertEquals("<original@elsewhere.example>", parsed.getHeader("In-Reply-To", null))
        assertEquals("<older@old.example> <original@elsewhere.example>", parsed.getHeader("References", null))
        assertNull(parsed.getHeader("Received"))
        val second = SmtpService(account).buildMessage("to@example.test", "", "S", "Body")
        assertNotEquals(id, mid(second))
        val other = SmtpService(account.copy(email = "sender@other.example"))
            .buildMessage("to@example.test", "", "S", "Body")
        assertTrue(mid(other).endsWith("@other.example>"))
    }

    @Test fun normalizesIdnAndRejectsDomainsThatCannotBeSafeMessageIdAtoms() {
        assertEquals("example.test", OutgoingMessageId.domain("sender@Example.TEST"))
        assertEquals("xn--bcher-kva.example", OutgoingMessageId.domain("sender@bücher.example"))
        assertEquals("example.test", OutgoingMessageId.domain("\"contains@sign\"@example.test"))
        for (mailbox in listOf("", "no-address", "sender@", "sender@bad..example", "sender@-bad.example",
            "sender@bad_.example", "sender@[127.0.0.1]", "sender@bad example",
            "sender@bad\r\nBcc: x.example", "sender@${"x".repeat(64)}.example")) {
            assertEquals("dmail.invalid", OutgoingMessageId.domain(mailbox))
            assertTrue(OutgoingMessageId.create(mailbox).endsWith("@dmail.invalid>"))
        }
    }

    @Test fun repeatedSaveAndSeparateDraftMirrorIdentityAreNotRegenerated() {
        val message = SmtpService(account).buildMessage("to@example.test", "", "S", "Body")
        val id = mid(message)
        message.saveChanges()
        message.saveChanges()
        assertEquals(id, mid(parse(serialize(message))))
        message.setHeader("Message-ID", "<explicit-draft-token@draft.example>")
        message.saveChanges()
        assertEquals("<explicit-draft-token@draft.example>", mid(parse(serialize(message))))
    }

    @Test fun exactDurableOutgoingMimeAndSentHandoffPreserveIdAcrossRetries() {
        val p = MailDb.Pending(accountId = account.id, to = "to@example.test", cc = "",
            subject = "S", body = "Body", inReplyTo = "<original@other.example>", smtpRoute = SmtpRoute.from(account))
        val queueId = System.nanoTime()
        val raw = PendingMail.mimeFile(ctx, queueId)
        val sent = File(SentCopy.dir(ctx), "${account.id}__outbox-$queueId.eml")
        try {
            val staged = PendingMail.stageMime(ctx, queueId, account, p)
            val bytes = staged.readBytes()
            val id = mid(parse(bytes))
            assertTrue(id.endsWith("@example.test>"))
            // The production SMTP handoff reparses the durable file without saveChanges.
            javax.mail.util.SharedFileInputStream(staged).use { input ->
                assertEquals(id, mid(MimeMessage(session, input)))
            }
            val retried = PendingMail.stageMime(ctx, queueId, account, p)
            assertArrayEquals(bytes, retried.readBytes())
            assertTrue(SentCopy.stageOutbox(ctx, account.id, queueId, raw, p.smtpRoute))
            assertArrayEquals(bytes, sent.readBytes())
            assertEquals(id, mid(parse(sent.readBytes())))
            assertEquals("<original@other.example>", parse(sent.readBytes()).getHeader("In-Reply-To", null))
            assertTrue(SentCopy.stageOutbox(ctx, account.id, queueId, raw, p.smtpRoute))
            assertArrayEquals(bytes, sent.readBytes())
        } finally {
            raw.delete()
            sent.delete()
        }
    }

    @Test fun alreadyStagedLegacyMessageIsNotRewritten() {
        val p = MailDb.Pending(accountId = account.id, to = "to@example.test", cc = "", subject = "S", body = "Body")
        val queueId = System.nanoTime()
        val file = PendingMail.mimeFile(ctx, queueId)
        try {
            val legacy = SmtpService(account).buildMessage(p.to, p.cc, p.subject, p.body)
            legacy.setHeader("Message-ID", "<legacy-id@localhost>")
            val bytes = serialize(legacy)
            file.writeBytes(bytes)
            assertArrayEquals(bytes, PendingMail.stageMime(ctx, queueId, account, p).readBytes())
            assertEquals("<legacy-id@localhost>", mid(parse(file.readBytes())))
        } finally {
            file.delete()
        }
    }
}
