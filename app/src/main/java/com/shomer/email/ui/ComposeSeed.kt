package com.shomer.email.ui

/** Canonical bounded Reply/Forward text formatting; launch payloads use private seeds. */
internal object ComposeSeed {
    const val MAX_HEADER_CHARS = 8 * 1024

    data class Body(val text: String, val truncated: Boolean)

    /** Keep real editable space in newly prepared replies/forwards. Saved drafts
     * and already queued MIME never travel through this new-source policy. */
    const val REPLY_ROOM_BYTES = 32 * 1024
    const val DEFAULT_OLDER_MESSAGES = 3
    enum class History { LATEST, MORE, CURRENT_ONLY, NONE }
    data class Prepared(val split: ReplyQuote.Split, val shortened: Boolean,
                        val knownOlder: Int = 0, val retainedOlder: Int = 0,
                        val currentShortened: Boolean = false)

    fun formatForDraft(prefix: String, source: String, quote: Boolean, signature: String,
                       splitForward: Boolean = false): Pair<ReplyQuote.Split, Boolean>? =
        prepare(prefix, source, quote, signature, splitForward)?.let { it.split to it.shortened }

    /** Preserve the exact raw current text and complete newest historical blocks.
     * For a partial source only completely parsed available history can be
     * shortened. We never make claims about the unseen remainder; the caller
     * separately discloses the partial source. Ambiguous inline text is unchanged
     * except for the explicitly disclosed byte-limit fallback. */
    fun prepare(prefix: String, source: String, quote: Boolean, signature: String,
                splitForward: Boolean = false, history: History = History.LATEST,
                completeSource: Boolean = true): Prepared? {
        val limit = com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES -
            if (quote || splitForward) REPLY_ROOM_BYTES else 0
        if (history == History.NONE) {
            if (!quote || splitForward) return null
            val signed = ReplyQuote.seed("", signature, true, false)
            if (signed.full.toByteArray(Charsets.UTF_8).size > limit) return null
            return Prepared(signed, false)
        }
        val plan = if (quote || splitForward)
            ReaderQuotes.plain(source)?.takeIf {
                it.plainHistoryStarts.size == it.prior.size &&
                    (completeSource || it.prior.none { part -> part.uncompacted })
            } else null
        val starts = plan?.plainHistoryStarts.orEmpty()
        val known = starts.size
        fun sourceWith(count: Int) = if (count < known) source.substring(0, starts[count]) else source
        fun fit(count: Int) = fitSource(prefix, sourceWith(count), quote, signature, splitForward, limit)
        val want = when (history) {
            History.LATEST -> minOf(DEFAULT_OLDER_MESSAGES, known)
            History.CURRENT_ONLY -> 0
            History.MORE -> known
            History.NONE -> error("Handled above")
        }
        var retained = want
        var result = fit(retained) ?: return null
        if (result.second && retained > 0) {
            // Search only proved raw message boundaries. A whole oldest block
            // is preferable to clipping the newest author's actual text.
            var lo = 0
            var hi = retained - 1
            while (lo < hi) {
                val mid = lo + (hi - lo + 1) / 2
                if (fit(mid)?.second == false) lo = mid else hi = mid - 1
            }
            retained = lo
            result = fit(retained) ?: return null
        }
        return Prepared(result.first, retained < known || result.second, known, retained, result.second)
    }

    /** Canonical formatting, bounded by the actual UTF-8 pending body limit,
     * rather than the UTF-16 size of the launch Intent. Never split a codepoint. */
    private fun fitSource(prefix: String, source: String, quote: Boolean, signature: String,
                          splitForward: Boolean, limit: Int): Pair<ReplyQuote.Split, Boolean>? {
        if (prefix.length > limit) return null
        val raw = formatBody(prefix, source, quote, limit)
        fun split(text: String): ReplyQuote.Split {
            val base = ReplyQuote.seed(text, signature, true, quote)
            if (!splitForward) return base
            val editable = if (signature.isNotBlank()) "\n\n-- \n$signature" else ""
            return ReplyQuote.Split(editable, base.full.substring(editable.length))
        }
        val whole = split(raw.text)
        if (whole.full.toByteArray(Charsets.UTF_8).size <= limit) return whole to raw.truncated
        // Binary search UTF-16 prefixes by actual encoded size; find a complete
        // unicode codepoint boundary. Preserve the unchanged canonical prefix.
        if (split(prefix).full.toByteArray(Charsets.UTF_8).size > limit) return null
        var lo = prefix.length
        var hi = raw.text.length
        while (lo < hi) {
            val mid = lo + (hi - lo + 1) / 2
            if (split(raw.text.substring(0, mid)).full.toByteArray(Charsets.UTF_8).size <= limit) lo = mid
            else hi = mid - 1
        }
        if (lo in 1 until raw.text.length && raw.text[lo - 1].isHighSurrogate() && raw.text[lo].isLowSurrogate()) lo--
        var result = split(raw.text.substring(0, lo))
        while (result.full.toByteArray(Charsets.UTF_8).size > limit && lo > prefix.length) {
            lo--
            if (lo in 1 until raw.text.length && raw.text[lo - 1].isHighSurrogate() && raw.text[lo].isLowSurrogate()) lo--
            result = split(raw.text.substring(0, lo))
        }
        return result.takeIf { it.full.toByteArray(Charsets.UTF_8).size <= limit }?.let { it to true }
    }

    fun formatBody(prefix: String, source: String, quote: Boolean, budget: Int): Body {
        require(prefix.length <= budget)
        if (!quote) {
            val end = minOf(budget - prefix.length, source.length).let {
                if (it in 1 until source.length &&
                    source[it - 1].isHighSurrogate() && source[it].isLowSurrogate()) it - 1 else it
            }
            return Body(prefix + source.substring(0, end), end < source.length)
        }
        val output = StringBuilder(prefix)
        var offset = 0
        // Repeat for the empty line after a trailing newline as String.lines() does.
        while (true) {
            if (budget - output.length < 2) return Body(output.toString(), true)
            output.append("> ")
            while (offset < source.length) {
                val c = source[offset]
                if (c == '\r' || c == '\n') {
                    if (output.length == budget) return Body(output.toString(), true)
                    output.append('\n')
                    offset++
                    if (c == '\r' && source.getOrNull(offset) == '\n') offset++
                    break
                }
                val length = if (c.isHighSurrogate() &&
                    source.getOrNull(offset + 1)?.isLowSurrogate() == true) 2 else 1
                if (budget - output.length < length) return Body(output.toString(), true)
                output.append(source, offset, offset + length)
                offset += length
            }
            if (offset == source.length && !output.endsWith('\n')) return Body(output.toString(), false)
        }
    }
}
