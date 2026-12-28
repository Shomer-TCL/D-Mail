package com.shomer.email.mail

/** Limits apply before mail-derived strings enter the database or keypad UI. */
internal object MailboxLimits {
    const val NAME = 160
    const val SUBJECT = 500
    const val ADDRESS = 320
    const val ADDRESS_HEADER = 8 * 1024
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

    /** Preserve complete recent message identifiers in long References lists.
     * Never clip or synthesize an identifier. Keep the first complete root when
     * space permits; only common unambiguous RFC-style tokens are retained
     * from overlength input, not arbitrary header text. */
    fun threadChain(raw: String): String = threadChain(arrayOf(raw))

    fun threadChain(fields: Array<String>): String {
        if (fields.sumOf { it.length.toLong() } + (fields.size - 1).coerceAtLeast(0) <= THREAD_HEADER)
            return fields.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        val token = Regex("<[^<>\\s@]{1,497}@[^<>\\s@]{1,497}>")
        val newest = ArrayDeque<String>()
        var bytes = 0
        // The last IDs determine the immediate ancestry. Bound parsing even
        // when a malformed provider returns an abnormally large header.
        var remaining = 64 * 1024
        fieldLoop@ for (index in fields.indices.reversed()) {
            val field = fields[index]
            if (remaining <= 0) break
            val sample = field.takeLast(remaining)
            remaining -= sample.length
            val matches = token.findAll(sample).map { it.value }.filter { it.length <= THREAD_HEADER }.toList()
            for (id in matches.asReversed()) {
                if (id in newest) continue
                val size = id.length + if (newest.isEmpty()) 0 else 1
                if (bytes + size > THREAD_HEADER) break@fieldLoop
                newest.addFirst(id)
                bytes += size
            }
            if (bytes >= THREAD_HEADER) break
        }
        val root = fields.firstOrNull()?.take(4096)?.let { token.find(it)?.value }?.takeIf { it.length <= THREAD_HEADER }
        if (root != null && root !in newest && bytes + root.length + (if (newest.isEmpty()) 0 else 1) <= THREAD_HEADER)
            newest.addFirst(root)
        return newest.joinToString(" ")
    }
}
