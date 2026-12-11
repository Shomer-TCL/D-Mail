package com.shomer.email.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class T9IndexTest {
    @Test fun englishWordPrefixesAndSegmentsStillMatch() {
        val index = T9.index("Sarah   Goldberg", "sarah.goldberg@example.com", null)
        assertTrue(index.matches("4653"))
        assertTrue(index.matches("7272404653"))
        assertTrue(index.matches("7272414653")) // legacy separator
        assertTrue(index.matches("3926")) // example
        assertFalse(index.matches("653")) // middle of Goldberg
        assertFalse(index.matches("99999999999999999999999999999999"))
        assertTrue(index.matches(""))
    }

    @Test fun literalOneAndZeroStayDistinct() {
        val one = T9.index("shop1@example.com")
        val zero = T9.index("shop0@example.com")
        assertTrue(one.matches("74671"))
        assertFalse(zero.matches("74671"))
        assertTrue(zero.matches("74670"))
        assertFalse(one.matches("74670"))
        assertTrue(one.matches("7467103926"))
        assertTrue(T9.matches("mail-1@host.com", "624501"))
    }

    @Test fun hebrewUsesPhoneLayoutIncludingFinalLettersAndPointerMarks() {
        assertTrue(T9.matches("שָׁלוֹם", "7524"))
        assertTrue(T9.matches("שׁלום", "7524"))
        assertTrue(T9.matches("שלום ברוך", "752403725"))
        assertTrue(T9.matches("מלכ", "455"))
        assertTrue(T9.matches("מלך", "455"))
        assertFalse(T9.matches("שלום", "524"))
    }

    @Test fun yiddishLigaturesAndDigraphsMatchTheSameKeys() {
        val indexed = T9.index("ייִדיש װײן", "שלום1@example.com")
        assertTrue(indexed.matches("55257"))
        assertTrue(indexed.matches("22554"))
        assertTrue(indexed.matches("75241"))
        assertTrue(T9.matches("ווייַן", "22554"))
        assertTrue(T9.matches("ױ", "25"))
    }

    @Test fun latinCaseFoldingDoesNotDependOnDeviceLocale() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertTrue(T9.matches("ISRAËL", "477235"))
        } finally {
            Locale.setDefault(old)
        }
    }
}
