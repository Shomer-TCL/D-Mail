package com.shomer.email

import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.ReplyRouting
import java.io.IOException
import javax.mail.MessagingException
import javax.mail.Session
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import java.util.Properties
import org.junit.Assert.*
import org.junit.Test

class ReplyRoutingTest {
    private val own = "me@example.test"

    @Test fun prefersReplyToOverSender() {
        val result = ReplyRouting.pick(own, "sender@example.test", "support@example.test", own, "", false)
        assertEquals(ReplyRouting.Recipients("support@example.test", ""), result)
    }

    @Test fun replyAllRemovesOwnAddressAndDuplicates() {
        val result = ReplyRouting.pick(own, "origin@example.test", "reply@example.test",
            "ME@example.test, person@example.test, REPLY@example.test",
            "PERSON@example.test, second@example.test", true)
        assertEquals(ReplyRouting.Recipients("reply@example.test", "person@example.test, second@example.test"), result)
    }

    @Test fun ownSentRepliesToOriginalRecipientsAndNotSelf() {
        val result = ReplyRouting.pick(own, "ME@example.test", "", "first@example.test",
            "second@example.test", true)
        assertEquals(ReplyRouting.Recipients("first@example.test", "second@example.test"), result)
    }

    @Test fun ownCcOnlyMessageStillHasValidTo() {
        val result = ReplyRouting.pick(own, "ME@example.test", "", "", "second@example.test", false)
        assertEquals(ReplyRouting.Recipients("second@example.test", ""), result)
    }

    @Test fun regularReplyDoesNotUseAnotherRecipientWhenSenderIsUnavailable() {
        assertNull(ReplyRouting.pick(own, "bad", "", "other@example.test", "", false))
    }

    @Test fun attachmentsStayOpaqueAndTextBodyErrorsPropagate() {
        val mail = MimeMessage(Session.getInstance(Properties()))
        val mime = MimeMultipart()
        mime.addBodyPart(MimeBodyPart().apply { setText("Visible") })
        val opaquePart = object : MimeBodyPart() {
            override fun getContent(): Any = error("an attached text part must not be opened")
        }.apply { setText("does not leak"); fileName = "attached.txt" }
        mime.addBodyPart(opaquePart)
        mail.setContent(mime)
        mail.saveChanges()
        val extracted = BodyExtractor.extract(mail)
        assertEquals("Visible", extracted.plain)
        assertEquals(1, extracted.blockedParts)
        val interrupted = object : MimeBodyPart() {
            override fun getInputStream(): java.io.InputStream = throw IOException("connection interrupted")
        }.apply { setText("not loaded") }
        assertThrows(IOException::class.java) { BodyExtractor.extract(interrupted) }
    }
}
