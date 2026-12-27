package com.shomer.email.ui

/** Display-only split. The sending/draft body remains the exact old concatenation. */
internal object ReplyQuote {
    const val PAGE = 3
    const val PREVIEW_CHARS = 1800
    const val NO_QUOTE = -1
    const val MAX_PAGE_END = ((ReaderQuotes.MAX_PARTS + PAGE - 1) / PAGE) * PAGE

    /** A page end is a nominal multiple of three, not a clamped item count:
     * the final short page must not repeat part of the previous page. */
    fun pageLimit(olderCount: Int): Int =
        ((olderCount.coerceIn(0, ReaderQuotes.MAX_PARTS) + PAGE - 1) / PAGE) * PAGE

    fun normalizePage(page: Int, olderCount: Int): Int =
        (((page.coerceIn(0, MAX_PAGE_END) + PAGE - 1) / PAGE) * PAGE).coerceAtMost(pageLimit(olderCount))

    fun nextPage(page: Int, olderCount: Int): Int =
        (normalizePage(page, olderCount) + PAGE).coerceAtMost(pageLimit(olderCount))

    fun previousPage(page: Int, olderCount: Int): Int =
        (normalizePage(page, olderCount) - PAGE).coerceAtLeast(0)

    fun pageRange(page: Int, olderCount: Int): IntRange {
        val nominal = normalizePage(page, olderCount)
        return (nominal - PAGE).coerceAtLeast(0).coerceAtMost(olderCount.coerceAtLeast(0)) until
            nominal.coerceAtMost(olderCount.coerceAtLeast(0))
    }
    private const val MAX_PREVIEW_INPUT = com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES
    data class Split(val editable: String, val quote: String?) {
        val full get() = editable + quote.orEmpty()
        val offset get() = if (quote == null) NO_QUOTE else editable.length
    }

    fun seed(given: String, signature: String, addSignature: Boolean, reply: Boolean): Split {
        val signed = signature.isNotBlank() && addSignature
        val full = if (signed) "\n\n-- \n$signature" +
            (if (given.isEmpty()) "" else "\n\n" + given.trimStart('\n')) else given
        if (!reply || !given.startsWith("\n\n> ")) return Split(full, null)
        val editable = if (signed) "\n\n-- \n$signature" else ""
        return Split(editable, full.substring(editable.length))
    }

    fun restore(full: String, offset: Int): Split =
        if (offset in 0..full.length && !(offset in 1 until full.length &&
                full[offset - 1].isHighSurrogate() && full[offset].isLowSurrogate()))
            Split(full.substring(0, offset), full.substring(offset))
        else Split(full, null)

    data class Preview(val immediate: String, val older: List<ReaderQuotes.Part<String>>, val ambiguous: Boolean)
    fun preview(quoted: String, checkActive: () -> Unit = {}): Preview {
        // Strip exactly the outer markers added by ComposeSeed. This is a preview only;
        // the original UTF-16 text, including separators/line endings, is never replaced.
        val original = quoted.removePrefix("\n\n")
        // Edited drafts may be far larger than a normal bounded reply seed.
        // The worker accepts the real bounded draft size; retain the structural line cap.
        if (original.length > MAX_PREVIEW_INPUT || original.count { it == '\n' } > 12_000)
            return Preview(original, emptyList(), true)
        val lines = original.split('\n')
        if (lines.any { it.isNotEmpty() && !it.startsWith("> ") })
            return Preview(original, emptyList(), true)
        val unquoted = lines.joinToString("\n") { it.removePrefix("> ") }
        val plan = ReaderQuotes.plain(unquoted, checkActive)
        return if (plan != null) Preview(plan.current, plan.prior, false)
            else Preview(unquoted, emptyList(), ReaderQuotes.mayHaveHistory(unquoted, checkActive))
    }

    fun clipPreview(text: String): Pair<String, Boolean> {
        if (text.length <= PREVIEW_CHARS) return text to false
        val end = if (text[PREVIEW_CHARS - 1].isHighSurrogate()) PREVIEW_CHARS - 1 else PREVIEW_CHARS
        return text.substring(0, end) to true
    }
}
