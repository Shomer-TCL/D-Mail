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

    @Test fun genuineOversizedPrefixIsRejectedWithoutDroppingIt() {
        val large = "a".repeat(com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES + 1)
        assertNull(ComposeSeed.formatForDraft(large, "text", false, ""))
    }
}
