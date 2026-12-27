package com.shomer.email.ui

import org.junit.Assert.*
import org.junit.Test

class ReplyQuoteTest {
    @Test fun preservesExactOldSeedAndDelimitersForEveryComposeKind() {
        val source = "First\r\n> Previous\n>> Older\r\n\n🙂"
        val given = ComposeSeed.formatBody("\n\n", source, true, 4096).text
        for (seed in listOf("", given, "\n\nforward unchanged", "literal")) {
            for (signature in listOf("", " ", "Signature\nline", "\n🙂")) {
                for (add in listOf(false, true)) {
                    for (reply in listOf(false, true)) {
                        val old = if (signature.isNotBlank() && add) "\n\n-- \n$signature" +
                            (if (seed.isEmpty()) "" else "\n\n" + seed.trimStart('\n')) else seed
                        val split = ReplyQuote.seed(seed, signature, add, reply)
                        assertEquals(old, split.full)
                        assertEquals(split, ReplyQuote.restore(split.full, split.offset))
                        if (!reply || seed != given) assertNull(split.quote)
                    }
                }
            }
        }
    }

    @Test fun twentyNestedMessagesAreReadOnlyCompactAndNeverRewritten() {
        val original = buildString {
            append("Immediate previous")
            (1..22).forEach { append('\n').append("> ".repeat(it)).append("Older $it") }
        }
        val given = ComposeSeed.formatBody("\n\n", original, true, 16_384).text
        val split = ReplyQuote.seed(given, "Sig", true, true)
        val preview = ReplyQuote.preview(checkNotNull(split.quote))
        assertEquals("Immediate previous", preview.immediate.trim())
        assertEquals(22, preview.older.size)
        assertEquals("Older 1", preview.older.first().body.trim())
        assertEquals("Older 22", preview.older.last().body.trim())
        assertEquals("\n\n-- \nSig$given", split.full)
        val edited = ReplyQuote.Split("New response" + split.editable, split.quote.replace("Older 22", "Manual edit"))
        assertEquals(edited, ReplyQuote.restore(edited.full, edited.offset))
        assertTrue(edited.full.endsWith("Manual edit"))
    }

    @Test fun deepHistoryPagesReachFinalShortPageWithoutRepeatingOrLosingText() {
        val original = buildString {
            append("Immediate previous")
            for (depth in 1..70) append('\n').append("> ".repeat(depth)).append("Exact older $depth")
        }
        val given = ComposeSeed.formatBody("\n\n", original, true, 32768).text
        val split = ReplyQuote.seed(given, "", false, true)
        val preview = ReplyQuote.preview(checkNotNull(split.quote))
        assertEquals(70, preview.older.size)
        val indices = ArrayList<Int>()
        var page = 0
        while (page < ReplyQuote.pageLimit(preview.older.size)) {
            page = ReplyQuote.nextPage(page, preview.older.size)
            indices.addAll(ReplyQuote.pageRange(page, preview.older.size))
        }
        assertEquals((0 until 70).toList(), indices)
        assertEquals(listOf(69), ReplyQuote.pageRange(page, 70).toList())
        assertEquals(listOf(66, 67, 68), ReplyQuote.pageRange(ReplyQuote.previousPage(page, 70), 70).toList())
        assertEquals(66, ReplyQuote.normalizePage(64, 70))
        assertEquals(given, split.full)
        assertEquals(split, ReplyQuote.restore(split.full, split.offset))
    }

    @Test fun flattenedProviderReplyUsesDisplayOnlySharedParser() {
        val source = "Immediate previous\n\nFrom: David\nSent: Dec 25, 2026\nSubject: Report\n\nOlder body"
        val given = ComposeSeed.formatBody("\n\n", source, true, 8192).text
        val split = ReplyQuote.seed(given, "", false, true)
        val preview = ReplyQuote.preview(checkNotNull(split.quote))
        assertEquals("Immediate previous", preview.immediate.trim())
        assertEquals("Older body", preview.older.single().body)
        assertEquals(given, split.full)
    }

    @Test fun ambiguousOrLegacyTextNeverGuessesAStorageBoundary() {
        val legacy = "My draft\n\n> Text"
        assertEquals(ReplyQuote.Split(legacy, null), ReplyQuote.restore(legacy, -1))
        assertEquals(ReplyQuote.Split(legacy, null), ReplyQuote.restore(legacy, 100))
        assertEquals(ReplyQuote.Split("🙂", null), ReplyQuote.restore("🙂", 1))
        val ambiguous = ReplyQuote.preview("\n\n> Previous\nManual unquoted edit")
        assertTrue(ambiguous.ambiguous)
        assertTrue(ambiguous.immediate.contains("Manual unquoted edit"))
        val clipped = ReplyQuote.clipPreview("x".repeat(ReplyQuote.PREVIEW_CHARS - 1) + "🙂")
        assertTrue(clipped.second)
        assertFalse(clipped.first.last().isHighSurrogate())
    }
}
