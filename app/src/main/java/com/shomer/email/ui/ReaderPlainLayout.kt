package com.shomer.email.ui

/** Display-only spacing. MIME/cache/compose and quote recognition keep the original text. */
internal object ReaderPlainLayout {
    /** One deliberate line break remains one; an arbitrarily long run of empty
     * lines becomes one empty paragraph. Never trim meaningful indentation or
     * text, and never merge adjacent nonempty lines. */
    fun plain(value: String): String {
        val out = StringBuilder(value.length)
        var start = 0
        var previousBlank = false
        while (start < value.length) {
            var end = start
            while (end < value.length && value[end] != '\n' && value[end] != '\r') end++
            var next = end
            if (next < value.length) {
                next++
                if (value[end] == '\r' && value.getOrNull(next) == '\n') next++
            }
            var blank = true
            for (i in start until end) if (!value[i].isWhitespace()) { blank = false; break }
            if (!blank) out.append(value, start, next)
            else if (!previousBlank) out.append(value, end, next)
            previousBlank = blank
            start = next
        }
        return out.toString()
    }

    /** The generated <pre> needs real line breaks, but HTML's source formatting
     * isn't visible layout. Track pending boundaries independently of generated
     * tags/anchors. Nested divs don't accumulate line breaks, ordinary HTML
     * whitespace collapses, explicit <br> lines and paragraph breaks remain. */
    class Flow(private val whitespace: (String) -> Unit) {
        private var hasContent = false
        private var pendingBreak = 0
        private var pendingSpace = false

        fun boundary(lines: Int = 1) {
            if (!hasContent) return
            pendingBreak = maxOf(pendingBreak, lines.coerceIn(1, 2))
            pendingSpace = false
        }

        fun hardBreak() {
            if (!hasContent) return
            pendingBreak = (pendingBreak + 1).coerceAtMost(2)
            pendingSpace = false
        }

        private fun flush() {
            if (hasContent) {
                if (pendingBreak > 0) whitespace("\n".repeat(pendingBreak))
                else if (pendingSpace) whitespace(" ")
            }
            pendingBreak = 0
            pendingSpace = false
        }

        fun text(raw: String, preserve: Boolean, emit: (String) -> Unit) {
            if (raw.isEmpty()) return
            if (preserve) {
                // Sender-specified preformatted text can carry code/columns.
                // Keep its internal line breaks and indentation verbatim.
                flush()
                emit(raw.replace("\r\n", "\n").replace('\r', '\n'))
                hasContent = true
                return
            }
            if (raw.all { it.isWhitespace() || it == '\u00a0' }) {
                if (hasContent && pendingBreak == 0) pendingSpace = true
                return
            }
            val normalized = HTML_SPACE.replace(raw, " ")
            if (normalized.startsWith(' ') && hasContent && pendingBreak == 0) pendingSpace = true
            flush()
            val value = normalized.trim(' ')
            if (value.isNotEmpty()) {
                emit(value)
                hasContent = true
            }
            if (normalized.endsWith(' ') && hasContent) pendingSpace = true
        }

        /** A generated raster/placeholder is content too in Text + Images. */
        fun atomic(emit: () -> Boolean) {
            flush()
            if (emit()) hasContent = true
        }

        private companion object {
            val HTML_SPACE = Regex("[\\t\\n\\r\\f ]+")
        }
    }
}
