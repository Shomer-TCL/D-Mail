package com.shomer.email.mail

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import javax.mail.internet.InternetAddress

/** Email-only RFC 2369 List-Unsubscribe with a deliberately restricted RFC 6068 mailto. */
internal object ListUnsubscribe {
    const val MAX_HEADER_LENGTH = 8192

    data class Request(val recipient: String, val subject: String, val body: String)

    /** Null means the header was not fetched; empty means absent or unsupported. */
    fun cachedHeader(fields: Array<String>?): String =
        fields?.singleOrNull()?.takeIf { it.length <= MAX_HEADER_LENGTH && parse(it) != null }.orEmpty()

    fun parse(header: String?): Request? = runCatching { parseHeader(header ?: "") }.getOrNull()

    private fun parseHeader(raw: String): Request? {
        require(raw.length in 1..MAX_HEADER_LENGTH)
        // Only syntactically valid folding; reject bare newlines and non-ASCII header bytes.
        val header = raw.replace(Regex("\\r\\n[ \\t]+"), " ")
        require(header.all { it == '\t' || it.code in 32..126 })
        var p = 0
        fun skipCommentsAndSpace() {
            while (p < header.length) when (header[p]) {
                ' ', '\t' -> p++
                '(' -> {
                    var depth = 1
                    p++
                    while (depth > 0 && p < header.length) {
                        when (header[p++]) {
                            '(' -> { depth++; require(depth <= 8) }
                            ')' -> depth--
                            '\\' -> { require(p < header.length); p++ }
                        }
                    }
                    require(depth == 0)
                }
                else -> return
            }
        }
        var first: Request? = null
        var alternatives = 0
        while (true) {
            skipCommentsAndSpace()
            require(p < header.length && header[p++] == '<' && ++alternatives <= 32)
            val end = header.indexOf('>', p)
            require(end > p)
            val uri = header.substring(p, end)
            require('<' !in uri)
            if (first == null && uri.startsWith("mailto:", ignoreCase = true))
                first = runCatching { mailto(uri) }.getOrNull()
            p = end + 1
            skipCommentsAndSpace()
            if (p == header.length) return first
            require(header[p++] == ',')
        }
    }

    private fun mailto(uri: String): Request {
        // Never allow an authority, fragment, raw spaces or ambiguous URL punctuation.
        require(uri.all { it.code in 33..126 && it !in "#<>\"\\[]^`{|}" })
        val target = uri.substring(7)
        val recipient = decode(target.substringBefore('?'))
        // Single, unambiguous ASCII dot-atom mailbox. No address list, display name,
        // group, comments, quoted local part, domain literal or encoded separators.
        require(recipient.length in 3..254 && recipient.count { it == '@' } == 1)
        val local = recipient.substringBefore('@')
        val domain = recipient.substringAfter('@')
        require(local.length in 1..64 && LOCAL.matches(local))
        require(domain.length in 1..253 && domain.split('.').all { DOMAIN_LABEL.matches(it) })
        val address = InternetAddress(recipient, true)
        address.validate()
        require(!address.isGroup && address.personal == null && address.address == recipient)
        var subject: String? = null
        var body: String? = null
        if ('?' in target) {
            val params = target.substringAfter('?').split('&')
            require(params.size in 1..2)
            for (param in params) {
                require(param.count { it == '=' } == 1 && '?' !in param)
                val name = decode(param.substringBefore('=')).lowercase(Locale.ROOT)
                val value = decode(param.substringAfter('='))
                when (name) {
                    "subject" -> {
                        require(subject == null && value.length <= 512 && value.none { forbidden(it) })
                        subject = value
                    }
                    "body" -> {
                        require(body == null && value.length <= 4096 &&
                            value.none { forbidden(it) && it !in "\r\n\t" })
                        body = value.replace("\r\n", "\n")
                        require('\r' !in body)
                    }
                    else -> error("Unsupported mailto field")
                }
            }
        }
        return Request(recipient, subject.orEmpty(), body.orEmpty())
    }

    private fun forbidden(ch: Char) = ch.isISOControl() || ch == '\u2028' || ch == '\u2029' ||
        Character.getType(ch) == Character.FORMAT.toInt()

    private fun decode(raw: String): String {
        val bytes = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i++]
            if (ch == '%') {
                require(i + 1 < raw.length)
                val hi = raw[i++].digitToIntOrNull(16) ?: error("Invalid escape")
                val lo = raw[i++].digitToIntOrNull(16) ?: error("Invalid escape")
                bytes.write((hi shl 4) or lo)
            } else {
                // A mailto is not form data: preserve literal plus.
                require(ch.code in 33..126)
                bytes.write(ch.code)
            }
        }
        return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    }

    private val LOCAL = Regex("[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*")
    private val DOMAIN_LABEL = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
}
