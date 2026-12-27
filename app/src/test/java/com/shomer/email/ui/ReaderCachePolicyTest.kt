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
