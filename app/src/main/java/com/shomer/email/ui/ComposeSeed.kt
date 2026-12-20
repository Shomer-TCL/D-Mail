package com.shomer.email.ui

import android.content.Intent
import android.os.Parcel

/** Bounds the complete internal Reply/Forward launch, not only the unquoted MIME source. */
internal object ComposeSeed {
    const val MAX_INTENT_BYTES = 96 * 1024
    const val MAX_HEADER_CHARS = 8 * 1024
    private const val ENVELOPE_RESERVE = 1024

    data class Body(val text: String, val truncated: Boolean)

    private fun parcelSize(intent: Intent): Int {
        val parcel = Parcel.obtain()
        return try {
            intent.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    fun putBody(intent: Intent, prefix: String, source: String, quote: Boolean): Body? {
        // Extras written here are Strings (two bytes per UTF-16 unit), with
        // framing/alignment. Leave room for that framing, then measure again.
        val budget = (MAX_INTENT_BYTES - parcelSize(intent) - ENVELOPE_RESERVE) / 2
        if (budget < prefix.length || budget < 0) return null
        val body = formatBody(prefix, source, quote, budget)
        intent.putExtra(ComposeActivity.EXTRA_BODY, body.text)
        return body.takeIf { parcelSize(intent) <= MAX_INTENT_BYTES }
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
