package com.shomer.email.mail

import com.shomer.email.db.MailDb
import java.security.MessageDigest
import java.util.Locale

/** Non-secret reviewed outbound identity. A password refresh does not change the route. */
internal object SmtpRoute {
    fun legacy(account: MailAccount): String {
        val host = account.smtpHost.trim().lowercase(Locale.ROOT).trimEnd('.')
        val gmail = host in setOf("smtp.gmail.com", "smtp.googlemail.com")
        val values = listOf(account.email.trim(), account.smtpUsername.trim(), host, account.smtpPort.toString(), account.smtpSsl.toString())
        val hash = MessageDigest.getInstance("SHA-256")
        for (value in values) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            hash.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            hash.update(':'.code.toByte())
            hash.update(bytes)
        }
        return (if (gmail) "google:" else "smtp:") +
            hash.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    }

    // Prefix the new reviewed identity with the exact former route, preserving
    // already reviewed bare-address messages and Google's auto-filing marker.
    fun from(account: MailAccount): String {
        val name = SenderIdentity.effectiveName(account)
        val hash = MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8))
        return legacy(account) + ":sender:" +
            hash.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    }

    fun hasNamedSender(reviewed: String): Boolean = ":sender:" in reviewed

    fun matches(reviewed: String, current: String): Boolean =
        reviewed == current || (!hasNamedSender(reviewed) && reviewed == current.substringBefore(":sender:"))

    fun likelyGoogleAutoFiles(reviewed: String): Boolean = reviewed.startsWith("google:")
}

/** Leave plenty of room for Android's CursorWindow, including UTF-16 and file metadata. */
internal object PendingTextBudget {
    const val MAX_BODY_BYTES = 384 * 1024
    const val MAX_HEADER_BYTES = 32 * 1024
    const val MAX_FILE_METADATA_BYTES = 128 * 1024

    fun accepts(p: MailDb.Pending): Boolean = !p.tooLarge && p.responseOrigin.length <= 8192 &&
        p.body.fits(MAX_BODY_BYTES) &&
        listOf(p.to, p.cc, p.subject, p.inReplyTo, p.refs).let { values ->
            values.all { it.fits(MAX_HEADER_BYTES) } &&
                values.sumOf { it.toByteArray(Charsets.UTF_8).size } <= MAX_HEADER_BYTES
        }

    private fun String.fits(bytes: Int) = length <= bytes && toByteArray(Charsets.UTF_8).size <= bytes
}
