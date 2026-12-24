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
    val smtpUsername: String = email,
    val senderName: String = ""  // optional outgoing From name, separate from the app label
) {
    // Never include credentials (including login names) in logs/assertion diagnostics.
    override fun toString(): String = "MailAccount(id=$id)"
}

/** Outgoing personal name and mailbox; no changes to the authenticated login. */
internal object SenderIdentity {
    fun validName(name: String): Boolean = name.length <= 256 &&
        name.none { Character.isISOControl(it) || it == '\u2028' || it == '\u2029' }

    fun effectiveName(account: MailAccount): String =
        account.senderName.trim().ifBlank { account.email.substringBeforeLast('@') }

    fun address(account: MailAccount, includeName: Boolean = true): javax.mail.internet.InternetAddress {
        val address = javax.mail.internet.InternetAddress(account.email, true)
        address.validate()
        require(address.personal == null && address.address == account.email && !address.isGroup)
        if (includeName) {
            val name = effectiveName(account)
            require(validName(account.senderName) && validName(name) && name.isNotBlank())
            address.setPersonal(name, "UTF-8")
        }
        return address
    }
}
