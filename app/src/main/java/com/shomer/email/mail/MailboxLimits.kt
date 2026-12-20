package com.shomer.email.mail

/** Limits apply before mail-derived strings enter the database or keypad UI. */
internal object MailboxLimits {
    const val NAME = 160
    const val SUBJECT = 500
    const val ADDRESS = 320
    const val ADDRESS_HEADER = 1800
    const val THREAD_HEADER = 500
    const val FOLDER_NAME = 512
    const val FOLDERS = 400
    const val SEARCH_QUERY = 256
    const val HEADER_TOO_LARGE = "[Address header exceeds safe size]"

    fun text(raw: String, limit: Int): String {
        if (raw.length <= limit) return raw
        // Don't carry an orphan UTF-16 high surrogate into a UI/database string.
        return raw.take(if (raw[limit - 1].isHighSurrogate()) limit - 1 else limit)
    }

    fun optionalAddress(raw: String?): String? =
        raw?.let { if (it.length > ADDRESS_HEADER) HEADER_TOO_LARGE else it }

    fun addressHeader(values: Array<String>?): String {
        if (values == null) return ""
        val out = StringBuilder()
        for (value in values) {
            val separator = if (out.isEmpty()) 0 else 2
            if (value.length > ADDRESS_HEADER - out.length - separator) return HEADER_TOO_LARGE
            if (separator != 0) out.append(", ")
            for (ch in value) out.append(if (ch == '\r' || ch == '\n') ' ' else ch)
        }
        return out.toString()
    }

    /** Truncated tokens can be interpreted as different Message-IDs. Drop the field instead. */
    fun thread(raw: String): String = raw.takeIf { it.length <= THREAD_HEADER }.orEmpty()
}
