package com.shomer.email.util

import java.text.Normalizer
import java.util.Locale

/**
 * Word-prefix keypad search. Latin uses the standard phone layout; Hebrew and Yiddish
 * use the same layout as Traditional T9. Mixed-script fields work without a mode toggle.
 * 0 and 1 still find word gaps, but also match their own literal digits.
 */
object T9 {
    // Keep actual zero/one distinct from separators; otherwise "shop1" and "shop0"
    // are indistinguishable from each other and from "shop" followed by punctuation.
    private const val GAP = ' '
    private val latin = "22233344455566677778889999"
    private val hebrew = buildMap {
        listOf("דהו", "אבג", "מםנן", "יכךל", "זחט", "רשת", "צץק", "סעפף")
            .forEachIndexed { i, group -> group.forEach { put(it, '2' + i) } }
    }

    private fun indexedField(text: String): String = buildString {
        // Compatibility decomposition handles Hebrew presentation forms such as שׁ
        // and full-width ASCII; remove pointing/accents without adding word gaps.
        val plain = Normalizer.normalize(text, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
        for (c in plain) {
            when {
                c in 'a'..'z' -> append(latin[c - 'a'])
                c in '0'..'9' -> append(c)
                c == 'װ' -> append("22") // double vav
                c == 'ױ' -> append("25") // vav yod
                c == 'ײ' -> append("55") // double yod
                c in hebrew -> append(hebrew.getValue(c))
                Character.getType(c) == Character.NON_SPACING_MARK.toInt() -> Unit
                lastOrNull() != GAP -> append(GAP)
            }
        }
    }

    class Index internal constructor(private val fields: List<String>) {
        fun matches(digits: String): Boolean =
            digits.isEmpty() || fields.any { matchesField(it, digits) }

        private fun matchesField(field: String, digits: String): Boolean {
            // Scan beginning of the field and each word/email segment. Do not
            // allocate substrings or normalize again for each keypress.
            for (start in 0..(field.length - digits.length)) {
                if (start != 0 && (field[start - 1] != GAP || field[start] == GAP)) continue
                var matched = true
                for (offset in digits.indices) {
                    val needle = digits[offset]
                    val actual = field[start + offset]
                    if (actual != needle && !(actual == GAP && (needle == '0' || needle == '1'))) {
                        matched = false
                        break
                    }
                }
                if (matched) return true
            }
            return false
        }
    }

    fun index(vararg fields: String?): Index = Index(fields.mapNotNull { it?.let(::indexedField) })

    /** Legacy display form; separators are represented as zero. */
    fun encode(s: String): String = indexedField(s).replace(GAP, '0')

    fun matches(text: String, digits: String): Boolean = index(text).matches(digits)

    fun matchesAny(digits: String, vararg fields: String?): Boolean = index(*fields).matches(digits)
}
