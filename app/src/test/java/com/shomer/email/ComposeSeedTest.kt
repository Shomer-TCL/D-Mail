package com.shomer.email

import com.shomer.email.ui.ComposeSeed
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class ComposeSeedTest {
    @Test fun lineHeavyReplyUsesTrueBodyBudgetNotParcelSize() {
        val input = "\n".repeat(256 * 1024)
        val body = checkNotNull(ComposeSeed.formatForDraft("\n\n", input, true, "Signature"))
        assertTrue(body.second)
        assertTrue(body.first.quote.orEmpty().startsWith("\n\n> \n> "))
        assertTrue(body.first.full.toByteArray(Charsets.UTF_8).size >
            96 * 1024) // old Binder cap was unrelated to the actual draft capacity
        assertTrue(body.first.full.toByteArray(Charsets.UTF_8).size <= com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES)
    }

    @Test fun formattingPreservesSmallQuotesAndNeverSplitsAnEmoji() {
        assertEquals(ComposeSeed.Body("\n\n> A\n> B\n> C\n> ", false),
            ComposeSeed.formatBody("\n\n", "A\r\nB\rC\n", quote = true, budget = 100))
        assertEquals(ComposeSeed.Body("header\n\na", true),
            ComposeSeed.formatBody("header\n\n", "a😀b", quote = false, budget = 10))
        assertEquals(ComposeSeed.Body("> a", true),
            ComposeSeed.formatBody("", "a😀b", quote = true, budget = 4))
        assertEquals(ComposeSeed.Body("> 😀", false),
            ComposeSeed.formatBody("", "😀", quote = true, budget = 4))
    }

    @Test fun defaultKeepsCurrentAndNewestThreeExactBlocksMoreOrNoneExplicitly() {
        val source = buildString {
            append("Current 😀\r\n")
            for (depth in 1..6) append(">".repeat(depth)).append(" History-").append(depth).append("\r\n")
        }
        val plan = checkNotNull(com.shomer.email.ui.ReaderQuotes.plain(source))
        assertEquals(6, plan.plainHistoryStarts.size)
        for ((index, start) in plan.plainHistoryStarts.withIndex())
            assertTrue(source.substring(start).startsWith(">".repeat(index + 1) + " History-"))
        val normal = checkNotNull(ComposeSeed.prepare("\n\n", source, true, "Signature"))
        assertEquals(3, normal.retainedOlder)
        assertEquals(6, normal.knownOlder)
        assertTrue(normal.shortened)
        assertFalse(normal.currentShortened)
        val expectedPrefix = source.substring(0, plan.plainHistoryStarts[3])
        val expected = com.shomer.email.ui.ReplyQuote.seed(
            ComposeSeed.formatBody("\n\n", expectedPrefix, true, 4096).text, "Signature", true, true)
        assertEquals(expected.full, normal.split.full)
        val all = checkNotNull(ComposeSeed.prepare("\n\n", source, true, "Signature", history = ComposeSeed.History.MORE))
        assertEquals(6, all.retainedOlder)
        assertFalse(all.shortened)
        assertTrue(all.split.full.contains("History-6"))
        val current = checkNotNull(ComposeSeed.prepare("\n\n", source, true, "Signature", history = ComposeSeed.History.CURRENT_ONLY))
        assertEquals(0, current.retainedOlder)
        assertTrue(current.split.full.contains("Current 😀"))
        assertFalse(current.split.full.contains("History-1"))
    }

    @Test fun budgetDropsWholeOldestBeforeCurrentAndReservesRealUtf8ReplySpace() {
        val source = "Current 😀\n" + "> First\n" + ">> Second\n" + ">>> " +
            "x".repeat(com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES) + "\n"
        val prepared = checkNotNull(ComposeSeed.prepare("\n\n", source, true, "Signature"))
        assertEquals(2, prepared.retainedOlder)
        assertFalse(prepared.currentShortened)
        assertTrue(prepared.split.full.contains("Current 😀"))
        assertTrue(prepared.split.full.contains("Second"))
        assertFalse(prepared.split.full.contains("xxx"))
        assertTrue(prepared.split.full.toByteArray(Charsets.UTF_8).size + ComposeSeed.REPLY_ROOM_BYTES <=
            com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES)
        val hugeCurrent = checkNotNull(ComposeSeed.prepare("\n\n", "😀".repeat(120_000), true, "Signature"))
        assertTrue(hugeCurrent.currentShortened)
        assertTrue(hugeCurrent.split.full.toByteArray(Charsets.UTF_8).size + ComposeSeed.REPLY_ROOM_BYTES <=
            com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES)
        assertFalse(hugeCurrent.split.full.last().isHighSurrogate())
    }

    @Test fun ambiguousSourceNeverClaimsVerifiedSuffixAndPartialUsesOnlyAvailableCertifiedBlocks() {
        val inline = "Current\n> Previous\nMy inline reply\n>> prior\n"
        val full = checkNotNull(ComposeSeed.prepare("\n\n", inline, true, ""))
        assertEquals(0, full.knownOlder)
        assertFalse(full.shortened)
        assertTrue(full.split.full.contains("My inline reply"))
        val partial = checkNotNull(ComposeSeed.prepare("\n\n",
            "Current\n> One\n>> Two\n>>> Three\n>>>> Four\n", true, "", completeSource = false))
        assertEquals(4, partial.knownOlder)
        assertEquals(3, partial.retainedOlder)
        assertTrue(partial.split.full.contains("Current"))
        assertTrue(partial.split.full.contains("Three"))
        assertFalse(partial.split.full.contains("Four"))
        val partialInline = checkNotNull(ComposeSeed.prepare("\n\n", inline, true, "", completeSource = false))
        assertEquals(0, partialInline.knownOlder)
        assertTrue(partialInline.split.full.contains("My inline reply"))
    }

    @Test fun genuineOversizedPrefixIsRejectedWithoutDroppingIt() {
        val large = "a".repeat(com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES + 1)
        assertNull(ComposeSeed.formatForDraft(large, "text", false, ""))
    }
}
