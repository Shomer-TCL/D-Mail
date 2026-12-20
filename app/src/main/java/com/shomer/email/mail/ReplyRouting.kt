package com.shomer.email.mail

import java.util.Locale
import javax.mail.internet.InternetAddress

internal object ReplyRouting {
    data class Recipients(val to: String, val cc: String)

    fun pick(own: String, from: String, replyTo: String, to: String, cc: String, all: Boolean): Recipients? {
        fun key(address: InternetAddress) = address.address.trim().lowercase(Locale.ROOT)
        val self = own.trim().lowercase(Locale.ROOT)
        val fromList = addresses(from)
        val ours = fromList.any { key(it) == self }
        if ((!ours && replyTo == MailboxLimits.HEADER_TOO_LARGE) ||
            ((ours || all) && to == MailboxLimits.HEADER_TOO_LARGE) ||
            (all && cc == MailboxLimits.HEADER_TOO_LARGE)) return null
        val originalTo = addresses(to)
        val originalCc = addresses(cc)
        val destination = if (ours) originalTo else addresses(replyTo).ifEmpty { fromList }
        val used = mutableSetOf(self)
        val primary = destination.filter { used.add(key(it)) }.toMutableList()
        val extra = when {
            !all && (!ours || primary.isNotEmpty()) -> emptyList()
            ours -> originalCc
            else -> originalTo + originalCc
        }.filter { used.add(key(it)) }.toMutableList()
        if (primary.isEmpty() && extra.isNotEmpty()) primary.add(extra.removeAt(0))
        if (primary.isEmpty()) return null
        return Recipients(primary.joinToString(", ") { it.toUnicodeString() },
            extra.joinToString(", ") { it.toUnicodeString() })
    }

    private fun addresses(raw: String): List<InternetAddress> {
        if (raw.isBlank()) return emptyList()
        return runCatching { InternetAddress.parseHeader(raw, true).toList() }
            .getOrDefault(emptyList()).flatMap {
                if (it.isGroup) runCatching { it.getGroup(true)?.toList().orEmpty() }.getOrDefault(emptyList())
                else listOf(it)
            }.filter { addr ->
                !addr.isGroup && addr.address?.contains('@') == true && runCatching { addr.validate() }.isSuccess
            }
    }
}
