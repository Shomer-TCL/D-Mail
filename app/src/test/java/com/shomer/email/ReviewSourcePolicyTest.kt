package com.shomer.email

import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.MailText
import com.shomer.email.ui.shouldReadSavedDrafts
import com.shomer.email.ui.reviewedDraftAdmission
import org.junit.Assert.*
import org.junit.Test

class ReviewSourcePolicyTest {
    @Test fun declaredEncodingRespectsKnownValuesAndFallsBackForUnknownLabels() {
        assertEquals(Charsets.ISO_8859_1, BodyExtractor.declaredTextEncoding("ISO-8859-1"))
        assertEquals(Charsets.US_ASCII, BodyExtractor.declaredTextEncoding(null))
        assertEquals(Charsets.US_ASCII, BodyExtractor.declaredTextEncoding(" "))
        assertEquals(Charsets.UTF_8, BodyExtractor.declaredTextEncoding("unknown-text-encoding"))
    }

    @Test fun recoveredContinuationDoesNotReadSavedDraftsAgain() {
        assertTrue(shouldReadSavedDrafts(recoveryOffset = 0))
        assertFalse(shouldReadSavedDrafts(recoveryOffset = 24))
    }

    @Test fun staleReviewedDraftCannotOpenButExistingRecoveryStillCan() {
        assertTrue(reviewedDraftAdmission(30L, 30L, recovered = false))
        assertFalse(reviewedDraftAdmission(30L, 31L, recovered = false))
        assertFalse(reviewedDraftAdmission(30L, null, recovered = false))
        assertTrue(reviewedDraftAdmission(null, 31L, recovered = false))
        assertTrue(reviewedDraftAdmission(30L, 31L, recovered = true))
    }

    @Test fun htmlQuoteReportsWalkerShorteningWithoutConfusingHiddenMarkupWithLoss() {
        val complete = MailText.htmlToPlainCopy("<p>Hello</p><script>not part of a quote</script>")
        assertEquals("Hello", complete.text)
        assertFalse(complete.truncated)
        val longQuote = MailText.htmlToPlainCopy("<p>Line</p>".repeat(3000))
        assertTrue(longQuote.truncated)
        assertTrue(longQuote.text.lines().size in 1..2999)
        assertFalse(MailText.htmlToPlainCopy("").truncated)
    }
}
