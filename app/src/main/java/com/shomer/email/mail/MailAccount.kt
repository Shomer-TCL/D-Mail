package com.shomer.email.mail

data class MailAccount(
    val id: String,             // stable UUID; DB rows and intents reference this
    val displayName: String,
    val email: String,          // visible mailbox address; default login for both protocols
    val password: String,       // app password recommended
    val imapHost: String,
    val imapPort: Int,
    val imapSsl: Boolean,       // true = implicit SSL/TLS, false = STARTTLS
    val smtpHost: String,
    val smtpPort: Int,
    val smtpSsl: Boolean,       // true = implicit SSL/TLS, false = STARTTLS
    val imapUsername: String = email,
    val smtpUsername: String = email
) {
    // Never include credentials (including login names) in logs/assertion diagnostics.
    override fun toString(): String = "MailAccount(id=$id)"
}
