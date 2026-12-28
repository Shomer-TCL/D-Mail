package com.shomer.email.ui

import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailText
import org.junit.Assert.*
import org.junit.Test

class ReaderCachePolicyTest {
    private val row = MailDb.CachedMessage(
        "account", "INBOX", 11L, "Synthetic sender", "sender@example.test", "Fixture",
        1L, true, false, false, "Exact reply\r\n> Quote", null, 0, true, "[]",
        uidValidity = 7L, replyToAddresses = "", originalToAddresses = "", originalCcAddresses = ""
    )

    @Test fun onlyExactAccountFolderGenerationAndUidCanReachReader() {
        assertTrue(ReaderCachePolicy.matches(row, "account", "INBOX", 7L, 11L))
        for (wrong in listOf(row.copy(accountId = "replacement"), row.copy(folder = "Archive"),
            row.copy(uidValidity = 8L), row.copy(uid = 12L))) {
            assertFalse(ReaderCachePolicy.matches(wrong, "account", "INBOX", 7L, 11L))
            assertEquals(ReaderBodyFailure.MAILBOX_CHANGED,
                ReaderCachePolicy.failure(Result.success(wrong), "account", "INBOX", 7L, 11L))
        }
        assertFalse(ReaderCachePolicy.matches(row.copy(uidValidity = 0L), "account", "INBOX", 0L, 11L))
    }

    @Test fun coordinatedBodyOutcomesRetainMissingTooLargeServerAndReplacedMailbox() {
        fun out(result: Result<MailDb.CachedMessage?>) =
            ReaderCachePolicy.failure(result, "account", "INBOX", 7L, 11L)
        assertNull(out(Result.success(row)))
        assertEquals(ReaderBodyFailure.MISSING, out(Result.success(null)))
        assertEquals(ReaderBodyFailure.TOO_LARGE, out(Result.success(row.copy(bodyTooLarge = true, bodyFetched = false))))
        assertEquals(ReaderBodyFailure.SERVER, out(Result.success(row.copy(bodyFetched = false))))
        assertEquals(ReaderBodyFailure.MAILBOX_CHANGED, out(Result.failure(ImapService.MailboxChanged())))
    }

    @Test fun composeUsesTheActualImmutableBodyAndExistingBoundedHtmlCopy() {
        val plain = ReaderCachePolicy.prepareCompose(row)
        assertSame(row, plain.message)
        assertEquals(row.bodyPlain, plain.bodyText)
        assertFalse(plain.shortened)
        val html = row.copy(bodyPlain = null, bodyHtml = "<p>First</p><blockquote>Earlier</blockquote>")
        val expected = MailText.htmlToPlainCopy(checkNotNull(html.bodyHtml))
        val prepared = ReaderCachePolicy.prepareCompose(html)
        assertSame(html, prepared.message)
        assertEquals(expected.text, prepared.bodyText)
        assertEquals(expected.truncated, prepared.shortened)
    }

    @Test fun selectedCompleteAlternateAndPartialPlainHaveTruthfulComposeCoverage() {
        val partial = row.copy(bodyPlainPartial = true)
        assertTrue(ReaderCachePolicy.prepareCompose(partial).shortened)
        assertEquals(row.bodyPlain, ReaderCachePolicy.prepareCompose(partial).bodyText)
        val completeHtml = partial.copy(bodyHtml = "<p>Complete alternate</p>")
        assertEquals("Complete alternate", ReaderCachePolicy.prepareCompose(completeHtml).bodyText)
        assertFalse(ReaderCachePolicy.prepareCompose(completeHtml).shortened)
        val partialHtml = completeHtml.copy(bodyHtmlPartial = true)
        assertEquals(row.bodyPlain, ReaderCachePolicy.prepareCompose(partialHtml).bodyText)
        assertTrue(ReaderCachePolicy.prepareCompose(partialHtml).shortened)
        val evicted = partial.copy(bodyPlain = null, bodyFetched = false, bodyPlainPartial = false, seen = false)
        val retained = ReaderCachePolicy.preserveDisplayedBody(evicted, partial)
        assertTrue(retained.bodyFetched)
        assertTrue(retained.bodyPlainPartial)
        assertFalse(retained.seen)
        assertEquals(partial.bodyPlain, retained.bodyPlain)
        assertEquals(evicted.copy(uid = 12L),
            ReaderCachePolicy.preserveDisplayedBody(evicted.copy(uid = 12L), partial))
    }

    @Test fun partialQuotedHistoryRendersCurrentAndThreeNewestWithoutPretendingComplete() {
        val text = "Current reply\n\nOn Monday, One wrote:\n> newest\n" +
            "> On Sunday, Two wrote:\n>> second\n" +
            ">> On Saturday, Three wrote:\n>>> third\n" +
            ">>> On Friday, Four wrote:\n>>>> HIDDEN_OLDEST " + "x".repeat(200_000)
        val first = ReaderMarkup.prepare(text, null, SafeWebView.RenderMode.TEXT, false, false, emptyMap(),
            plainPartial = true)
        assertTrue(first.body.contains("Current reply"))
        assertTrue(first.body.contains("newest"))
        assertTrue(first.body.contains("second"))
        assertTrue(first.body.contains("third"))
        assertFalse(first.body.contains("HIDDEN_OLDEST"))
        assertEquals(4, first.quoteCount)
        assertEquals(ReaderMarkup.Action.MoreQuotes(3), first.actions.values.single())
        assertNotNull(first.sourceNotice)
        // Both MIME alternatives may be partial: formatted editions must
        // not choose a one-character HTML remainder instead of compaction.
        for (mode in SafeWebView.RenderMode.entries) {
            val both = ReaderMarkup.prepare(text, "<", mode, false, false, emptyMap(),
                plainPartial = true, htmlPartial = true)
            assertTrue(both.body.contains("Current reply"))
            assertEquals(4, both.quoteCount)
            assertFalse(both.body.contains("HIDDEN_OLDEST"))
            assertNotNull(both.sourceNotice)
        }
        val next = ReaderMarkup.prepare(text, null, SafeWebView.RenderMode.TEXT, false, false, emptyMap(),
            quoteLimit = 6, plainPartial = true)
        assertTrue(next.body.contains("HIDDEN_OLDEST"))
        assertNotNull(next.sourceNotice)
        val inline = ReaderMarkup.prepare("Current\n> prior\nInline current response", null,
            SafeWebView.RenderMode.TEXT, false, false, emptyMap(), plainPartial = true)
        assertTrue(inline.body.contains("Inline current response"))
        assertNotNull(inline.sourceNotice)
    }

    @Test fun oversizedPreferredHtmlDoesNotReplaceCompletePlainInAnyReaderMode() {
        for (mode in SafeWebView.RenderMode.entries) {
            val prepared = ReaderMarkup.prepare("Complete plain reply", "<p>Unreliable clipped HTML</p>", mode,
                false, false, emptyMap(), htmlPartial = true)
            assertTrue(prepared.body.contains("Complete plain reply"))
            assertFalse(prepared.body.contains("Unreliable clipped HTML"))
            if (mode.images) assertNotNull(prepared.sourceNotice)
        }
        val inverse = ReaderMarkup.prepare("Incomplete plain", "<p>Complete alternate</p>",
            SafeWebView.RenderMode.TEXT, false, false, emptyMap(), plainPartial = true)
        assertTrue(inverse.body.contains("Complete alternate"))
        assertFalse(inverse.body.contains("Incomplete plain"))
    }

    @Test fun oldBodyLaneCannotReplaceACachedVisitAndLatestTargetStillGetsItsOwnResult() {
        val lane = ReaderBodyLane<Result<MailDb.CachedMessage?>>()
        val first = ReaderBodyLane.Target(11L, 1L)
        lane.want(first)
        val running = checkNotNull(lane.start())
        // A different visit can paint directly from cache while the old body
        // socket remains active; clearing the wanted target is not socket release.
        lane.clear()
        assertNull(lane.start())
        val latest = ReaderBodyLane.Target(12L, 3L)
        lane.want(latest)
        lane.finish(running, Result.success(row))
        assertNull(lane.take(latest))
        val fresh = checkNotNull(lane.start())
        assertEquals(latest, fresh)
        val next = row.copy(uid = 12L, bodyPlain = "New exact text")
        lane.finish(fresh, Result.success(next))
        assertEquals(next, lane.take(latest)?.result?.getOrNull())
    }
}
