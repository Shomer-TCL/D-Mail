package com.shomer.email.mail

import java.net.IDN
import java.util.Locale
import java.util.Properties
import java.util.UUID
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.SendFailedException
import com.sun.mail.smtp.SMTPSendFailedException
import com.sun.mail.smtp.SMTPAddressFailedException
import javax.activation.DataHandler
import javax.activation.FileDataSource
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

/** Generate RFC dot-atom Message-IDs without depending on the handset's hostname. */
internal object OutgoingMessageId {
    private const val FALLBACK_DOMAIN = "dmail.invalid"
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    fun domain(mailbox: String): String {
        val original = mailbox.substringAfterLast('@', "")
        if (original.isBlank() || original.any { it.isWhitespace() || Character.isISOControl(it) })
            return FALLBACK_DOMAIN
        val ascii = runCatching { IDN.toASCII(original.removeSuffix("."), IDN.USE_STD3_ASCII_RULES) }
            .getOrNull()?.lowercase(Locale.ROOT) ?: return FALLBACK_DOMAIN
        return ascii.takeIf { it.length in 1..253 && it.split('.').all(label::matches) } ?: FALLBACK_DOMAIN
    }

    fun create(mailbox: String): String = "<${UUID.randomUUID()}@${domain(mailbox)}>"
}

class SmtpService(private val account: MailAccount) {

    private fun session(): Session {
        val props = Properties()
        props["mail.transport.protocol"] = "smtp"
        props["mail.smtp.host"] = account.smtpHost
        props["mail.smtp.port"] = account.smtpPort.toString()
        props["mail.smtp.auth"] = "true"
        props["mail.smtp.ssl.checkserveridentity"] = "true"
        props["mail.smtp.sendpartial"] = "false"
        props["mail.smtp.quitwait"] = "false"
        props["mail.smtp.writetimeout"] = "30000"
        if (account.smtpSsl) {
            props["mail.smtp.ssl.enable"] = "true"
        } else {
            props["mail.smtp.starttls.enable"] = "true"
            props["mail.smtp.starttls.required"] = "true"
        }
        props["mail.smtp.connectiontimeout"] = "15000"
        props["mail.smtp.timeout"] = "30000"
        return Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() =
                PasswordAuthentication(account.smtpUsername, account.password)
        })
    }

    fun testConnection() {
        val t = session().getTransport("smtp")
        t.connect(account.smtpHost, account.smtpUsername, account.password)
        t.close()
    }

    data class Attachment(val file: java.io.File, val name: String, val mime: String)

    /** Connect/authenticate first. The callback durably authorizes handoff of these MIME bytes. */
    fun submit(raw: java.io.File, beforeSubmit: () -> Boolean): Boolean {
        val session = session()
        return javax.mail.util.SharedFileInputStream(raw).use { input ->
            val message = MimeMessage(session, input)
            val recipients = message.allRecipients
            require(!recipients.isNullOrEmpty())
            val transport = session.getTransport("smtp")
            try {
                transport.connect(account.smtpHost, account.smtpUsername, account.password)
                if (!beforeSubmit()) return@use false
                transport.sendMessage(message, recipients)
                true
            } finally {
                // A QUIT failure after 250 is not a failed delivery.
                runCatching { transport.close() }
            }
        }
    }

    companion object {
        fun validateRecipients(to: String, cc: String) {
            require(to.isNotBlank())
            for (entry in listOf(to, cc).filter { it.isNotBlank() }) {
                val addresses = InternetAddress.parse(entry.trim().trimEnd(','))
                require(addresses.isNotEmpty())
                addresses.forEach { it.validate() }
            }
        }

        /** Explicit rejection before acceptance is the only reason to retry after handoff. */
        internal fun rejection(error: Exception): Int? {
            val failure = error as? SendFailedException ?: return null
            if (!failure.validSentAddresses.isNullOrEmpty()) return null
            if (failure is SMTPSendFailedException) {
                val cmd = failure.command?.uppercase(java.util.Locale.ROOT) ?: return null
                if (cmd != "." && cmd != "DATA" && !cmd.startsWith("MAIL FROM:") && !cmd.startsWith("RCPT TO:")) return null
                return failure.returnCode.takeIf { it in 400..599 }
            }
            var next = failure.nextException
            val codes = mutableListOf<Int>()
            while (next != null && codes.size < 1024) {
                val address = next as? SMTPAddressFailedException ?: return null
                if (address.command?.startsWith("RCPT TO:", ignoreCase = true) != true || address.returnCode !in 400..599)
                    return null
                codes.add(address.returnCode)
                next = address.nextException
            }
            return if (next == null) codes.maxOrNull() else null
        }
    }

    /** The outgoing message; also used to store a draft (empty To allowed then). */
    fun buildMessage(
        to: String,
        cc: String,
        subject: String,
        body: String,
        attachments: List<Attachment> = emptyList(),
        inReplyTo: String = "",
        references: String = "",
        includeSenderName: Boolean = true
    ): MimeMessage {
        MailPartLimits.requireOutgoingCount(attachments.size)
        val msg = object : MimeMessage(session()) {
            override fun updateMessageID() {
                // JavaMail normally chooses the local hostname in saveChanges().
                // Once assigned, keep the ID through later saves, including the
                // separate explicit ID used by the durable draft mirror.
                if (getHeader("Message-ID") == null)
                    setHeader("Message-ID", OutgoingMessageId.create(account.email))
            }
        }
        // The app label stays local. The separately configured personal name is
        // MIME encoded; the address and SMTP authentication remain unchanged.
        msg.setFrom(SenderIdentity.address(account, includeSenderName))
        if (to.isNotBlank()) {
            msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to.trim().trimEnd(',')))
        }
        if (cc.isNotBlank()) {
            msg.setRecipients(Message.RecipientType.CC, InternetAddress.parse(cc.trim().trimEnd(',')))
        }
        msg.setSubject(subject, "utf-8")
        // Threading headers so replies stay in the same conversation.
        if (inReplyTo.isNotBlank()) msg.setHeader("In-Reply-To", inReplyTo.trim())
        if (references.isNotBlank()) msg.setHeader("References", references.trim())
        if (attachments.isEmpty()) {
            msg.setText(body, "utf-8")
        } else {
            val multipart = MimeMultipart()
            val textPart = MimeBodyPart()
            textPart.setText(body, "utf-8")
            multipart.addBodyPart(textPart)
            for (a in attachments) {
                val p = MimeBodyPart()
                p.dataHandler = DataHandler(FileDataSource(a.file))
                p.fileName = AttachmentMetadata.name(a.name)
                p.setHeader("Content-Type", AttachmentMetadata.type(a.mime))
                multipart.addBodyPart(p)
            }
            msg.setContent(multipart)
        }
        msg.saveChanges()
        return msg
    }
}
