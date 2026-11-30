package io.github.theonionsarewatching.shtigletz.util

import java.text.Normalizer

/**
 * T9 matching for the keypad: 2=abc 3=def 4=ghi 5=jkl 6=mno 7=pqrs 8=tuv
 * 9=wxyz, 0 (or 1) = gap between words. A digit query matches when any word
 * of the text starts with it ("4653" finds "Goldberg"; "4663" finds "home").
 * Type 0 between words to match across them. English letters only; digits
 * match themselves.
 */
object T9 {
    private val keys: Map<Char, Char> = buildMap {
        val groups = listOf("abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz")
        groups.forEachIndexed { i, g -> g.forEach { put(it, '2' + i) } }
    }

    private fun plain(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase()

    /** Text -> digits; anything that is not a letter or digit becomes a gap '0'. */
    fun encode(s: String): String = buildString {
        for (c in plain(s)) {
            when {
                c in 'a'..'z' -> append(keys[c])
                c in '0'..'9' -> append(c)
                else -> append('0')
            }
        }
    }

    fun matches(text: String, digits: String): Boolean {
        if (digits.isEmpty()) return true
        val query = digits.replace('1', '0')
        val enc = encode(text)
        if (enc.startsWith(query)) return true
        // Word starts: after every gap (or each segment of an email address).
        var i = 0
        while (i < enc.length) {
            val atStart = i == 0 || enc[i - 1] == '0'
            if (atStart && enc[i] != '0' && enc.startsWith(query, i)) return true
            i++
        }
        return false
    }

    /** Any of several fields matching. */
    fun matchesAny(digits: String, vararg fields: String?): Boolean =
        fields.any { it != null && matches(it, digits) }
}
