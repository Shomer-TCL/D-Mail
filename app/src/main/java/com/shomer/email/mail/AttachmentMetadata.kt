package com.shomer.email.mail

import java.util.Locale

internal object AttachmentMetadata {
    private val mediaType = Regex("[A-Za-z0-9!#$&^_.+%-]{1,63}/[A-Za-z0-9!#$&^_.+%-]{1,63}")
    fun type(raw: String?): String = raw?.takeIf { mediaType.matches(it) }
        ?.lowercase(Locale.ROOT) ?: "application/octet-stream"

    fun name(raw: String?): String {
        val result = StringBuilder()
        var bytes = 0
        val source = raw.orEmpty()
        var i = 0
        while (i < source.length && bytes < 120) {
            val cp = source.codePointAt(i)
            i += Character.charCount(cp)
            val clean = if (Character.isISOControl(cp) ||
                Character.getType(cp) in setOf(Character.FORMAT.toInt(), Character.SURROGATE.toInt()) ||
                (cp <= 127 && cp.toChar() in "/\\:*?\"<>|")) '_'.code else cp
            val size = when {
                clean <= 0x7f -> 1
                clean <= 0x7ff -> 2
                clean <= 0xffff -> 3
                else -> 4
            }
            if (bytes + size > 120) break
            result.appendCodePoint(clean)
            bytes += size
        }
        return result.toString().trim().takeUnless { it.isBlank() || it in setOf(".", "..") } ?: "attachment"
    }
}
