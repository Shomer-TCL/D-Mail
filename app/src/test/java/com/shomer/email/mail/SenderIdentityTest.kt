package com.shomer.email.mail

import com.shomer.email.db.MailDb
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Properties
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.shomer.email.TestDMailApp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class SenderIdentityTest {
    private val account = MailAccount("a", "Local label", "some.user@example.test", "fixture",
        "imap.example.test", 993, true, "smtp.example.test", 465, true,
        smtpUsername = "different-login")

    private fun roundTrip(message: MimeMessage): InternetAddress {
        val bytes = ByteArrayOutputStream().also(message::writeTo).toByteArray()
        val parsed = MimeMessage(Session.getInstance(Properties()), ByteArrayInputStream(bytes))
        assertNull(parsed.getHeader("Bcc"))
        return parsed.from.single() as InternetAddress
    }

    @Test fun blankSenderNameUsesLocalPartNotAppLabelOrLogin() {
        for (name in listOf("", "   ")) {
            val from = roundTrip(SmtpService(account.copy(senderName = name))
                .buildMessage("to@example.test", "", "Subject", "Body"))
            assertEquals(account.email, from.address)
            assertEquals("some.user", from.personal)
        }
    }

    @Test fun unicodeCommasQuotesAndSpacingRoundTripAsOneFromAddress() {
        val name = "Renée, \"Sender\" יעקב"
        val from = roundTrip(SmtpService(account.copy(senderName = "  " + name + "  "))
            .buildMessage("to@example.test", "", "Subject", "Body"))
        assertEquals(account.email, from.address)
        assertEquals(name, from.personal)
    }

    @Test fun rejectsInjectedOrOverlongNames() {
        for (name in listOf("a\r\nBcc: extra@example.test", "a\nBcc:", "a\u0000", "a\u2028b", "x".repeat(257))) {
            assertFalse(SenderIdentity.validName(name))
            assertThrows(IllegalArgumentException::class.java) {
                SmtpService(account.copy(senderName = name)).buildMessage("to@example.test", "", "S", "B")
            }
        }
    }

    @Test fun reviewedNameIsBoundButOldQueuedMimeAndRouteStayCompatible() {
        val named = account.copy(senderName = "New sender")
        val former = SmtpRoute.legacy(account)
        val reviewed = SmtpRoute.from(named)
        assertTrue(SmtpRoute.matches(former, reviewed))
        assertFalse(SmtpRoute.matches(reviewed, SmtpRoute.from(named.copy(senderName = "Changed"))))
        assertFalse(SmtpRoute.matches(former, SmtpRoute.from(named.copy(smtpUsername = "changed"))))
        assertEquals(reviewed, SmtpRoute.from(named.copy(password = "refresh", displayName = "Local label edit")))
        val legacy = MailDb.Pending(accountId = account.id, to = "to@example.test", cc = "",
            subject = "S", body = "B", smtpRoute = former)
        val legacyFrom = roundTrip(PendingMail.toMessage(named, legacy))
        assertEquals(account.email, legacyFrom.address)
        assertNull(legacyFrom.personal)
        assertEquals("New sender", roundTrip(PendingMail.toMessage(named, legacy.copy(smtpRoute = reviewed))).personal)
        assertEquals("New sender", roundTrip(PendingMail.toMessage(named, legacy.copy(smtpRoute = ""))).personal)
    }
}
