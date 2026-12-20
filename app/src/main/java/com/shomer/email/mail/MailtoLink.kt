package com.shomer.email.mail

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import javax.mail.internet.InternetAddress

/** Bounded RFC 6068 subset: only visible To, Cc, subject and plain text body. */
internal object MailtoLink {
    data class Draft(val to: String, val cc: String, val subject: String?, val body: String?)

    /** For bare addresses automatically detected by the reader. */
    fun fromBareAddress(address: String): String = "mailto:" + address.replace("%", "%25")

    fun parse(uri: String): Draft? = runCatching { parseChecked(uri) }.getOrNull()

    private fun parseChecked(uri: String): Draft {
        require(uri.length <= 8192 && uri.startsWith("mailto:", ignoreCase = true) && '#' !in uri)
        val target = uri.substring(7)
        val to = mutableListOf<String>()
        val cc = mutableListOf<String>()
        decode(target.substringBefore('?')).takeIf { it.isNotEmpty() }?.let { to += addresses(it) }
        var subject: String? = null
        var body: String? = null
        val query = target.substringAfter('?', "")
        if (query.isNotEmpty()) for (parameter in query.split('&', limit = 33)) {
            require('=' in parameter)
            val name = decode(parameter.substringBefore('=')).lowercase(Locale.ROOT)
            val value = decode(parameter.substringAfter('='))
            when (name) {
                "to" -> to += addresses(value)
                "cc" -> cc += addresses(value)
                "subject" -> {
                    require(subject == null && value.length <= 512 && value.none { it.isISOControl() })
                    subject = value
                }
                "body" -> {
                    require(body == null && value.length <= 4096 &&
                        value.none { it.isISOControl() && it !in "\r\n\t" })
                    body = value.replace("\r\n", "\n")
                    require('\r' !in body)
                }
                else -> error("Unsupported mailto header")
            }
        }
        require(to.isNotEmpty() && to.size + cc.size <= 32)
        val used = mutableSetOf<String>()
        fun unique(address: String) = used.add(address.lowercase(Locale.ROOT))
        return Draft(to.filter(::unique).joinToString(", "), cc.filter(::unique).joinToString(", "), subject, body)
    }

    private fun addresses(value: String): List<String> {
        require(value.isNotBlank() && value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
        require(!value.startsWith(',') && !value.endsWith(','))
        return InternetAddress.parse(value, true).map { address ->
            require(!address.isGroup && address.personal == null && '@' in address.address)
            address.validate()
            address.address
        }
    }

    private fun decode(raw: String): String {
        val bytes = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            require(c.code in 33..126)
            if (c == '%') {
                require(i + 1 < raw.length)
                val hi = raw[i++].digitToIntOrNull(16) ?: error("Invalid escape")
                val lo = raw[i++].digitToIntOrNull(16) ?: error("Invalid escape")
                bytes.write(hi * 16 + lo)
            } else {
                // '+' is the literal address/subject character, not encoded space.
                bytes.write(c.code)
            }
        }
        return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    }
}
