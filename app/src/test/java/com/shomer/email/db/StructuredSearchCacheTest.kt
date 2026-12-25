package com.shomer.email.db

import android.app.Application
import com.shomer.email.mail.AttachmentState
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.SearchChoice
import com.shomer.email.mail.SearchCriteria
import com.shomer.email.mail.SearchOrigin
import com.shomer.email.mail.cacheSql
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class StructuredSearchCacheTest {
    private lateinit var db: MailDb

    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("dmail.db")
        db = MailDb(context)
    }

    @After fun close() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase("dmail.db")
    }

    private fun put(
        account: String = "a", folder: String = "INBOX", validity: Long = 11, uid: Long,
        from: String = "john@example.test", name: String = "John", subject: String = "quarterly report",
        to: String? = "Team <team@example.test>", cc: String? = "", date: Long = 1000,
        seen: Boolean = false, starred: Boolean = true, attachment: AttachmentState = AttachmentState.UNKNOWN,
        oldHint: Boolean = false
    ) {
        val envelope = ImapService.Envelope(uid, name, from, subject, date, seen, starred, oldHint,
            uidValidity = validity, mailboxObservation = ImapService.observationBarrier(),
            originalToAddresses = to, originalCcAddresses = cc, attachmentState = attachment)
        db.upsertEnvelope(account, folder, envelope)
    }

    private fun rows(criteria: SearchCriteria, account: String = "a", folder: String = "INBOX") =
        db.searchCached(account, folder, criteria).rows.map { it.uid }

    @Test fun andOfFiltersGeneralOrExactSenderAndRecipient() {
        put(uid = 1, attachment = AttachmentState.PRESENT)
        put(uid = 2, from = "other-john@example.test", attachment = AttachmentState.PRESENT)
        put(uid = 3, seen = true, attachment = AttachmentState.PRESENT)
        put(uid = 4, starred = false, attachment = AttachmentState.PRESENT)
        put(uid = 5, to = "other@example.test", attachment = AttachmentState.PRESENT)
        put(uid = 6, attachment = AttachmentState.UNKNOWN, oldHint = true)
        put(uid = 7, attachment = AttachmentState.ABSENT)
        put(uid = 8, subject = "unrelated", attachment = AttachmentState.PRESENT)
        val filters = SearchCriteria(general = "report", from = "JOHN@example.test", toCc = "team@example",
            subject = "quarterly", read = SearchChoice.NO, starred = SearchChoice.YES,
            attachment = SearchChoice.YES)
        assertEquals(listOf(1L), rows(filters))
        assertEquals(listOf(7L), rows(SearchCriteria(attachment = SearchChoice.NO)))
        assertFalse(rows(SearchCriteria(attachment = SearchChoice.YES)).contains(6L))
        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), rows(SearchCriteria(attachment = SearchChoice.YES, subject = "quarterly")))
    }

    @Test fun literalWildcardEscapingUnicodeAndDecodedHtmlOnlyCachedBody() {
        put(uid = 1, name = "ÉLÈVE", subject = "100%_literal \\ topic", to = null, cc = "Ångström <cc@example.test>")
        put(uid = 2, name = "Other", subject = "100XXliteral")
        put(uid = 3, subject = "no body")
        db.saveBody("a", "INBOX", 1, null, "<p>Hello&nbsp;<strong>World</strong></p>", 0, null, 11)
        assertEquals(listOf(1L), rows(SearchCriteria(from = "élève", toCc = "ångström")))
        assertEquals(listOf(1L), rows(SearchCriteria(subject = "%_literal \\")))
        assertEquals(listOf(1L), rows(SearchCriteria(body = "hello world", general = "WORLD")))
        assertTrue(rows(SearchCriteria(subject = "' OR 1=1 --")).isEmpty())
        assertTrue(db.searchCached("a", "INBOX", SearchCriteria(body = "not cached")).incomplete)
    }

    @Test fun distinctAccountFolderGenerationIdentityAndBoundedKeysetContinuation() {
        put(uid = 1, date = 1000)
        put(uid = 2, date = 1000)
        put(uid = 3, date = 2000)
        put(account = "b", uid = 1, date = 3000)
        put(account = "a", folder = "Archive", uid = 1, date = 4000)
        assertEquals(listOf("Archive", "INBOX"), db.cachedSearchFolders("a"))
        assertEquals(listOf("INBOX"), db.cachedSearchFolders("b"))
        val first = db.searchCached("a", "INBOX", SearchCriteria(), limit = 2)
        assertEquals(listOf(3L, 2L), first.rows.map { it.uid })
        val second = db.searchCached("a", "INBOX", SearchCriteria(), limit = 2, before = first.next!!)
        assertEquals(listOf(1L), second.rows.map { it.uid })
        assertNull(second.next)
        val origin = SearchOrigin("a", "Archive", 11, 1)
        assertEquals("Archive", db.searchResultRow(origin)?.folder)
        assertEquals("b", db.searchResultRow(SearchOrigin("b", "INBOX", 11, 1))?.accountId)
        put(validity = 12, uid = 1)
        assertNull(db.searchResultRow(SearchOrigin("a", "INBOX", 11, 1)))
        assertTrue(db.searchCached("a", "INBOX", SearchCriteria(), before = first.next).incomplete)
        assertEquals(listOf(1L), rows(SearchCriteria()))
    }

    @Test fun dateBoundsFlagsAndUnknownLocalServerEvidence() {
        put(uid = 1, date = 999)
        put(uid = 2, date = 1000)
        put(uid = 3, date = 2000)
        put(uid = 4, date = 0)
        assertEquals(listOf(2L), rows(SearchCriteria(fromMillis = 1000, toExclusiveMillis = 2000)))
        val origin = SearchOrigin("a", "INBOX", 11, 2)
        val f = SearchCriteria(body = "server-only text", read = SearchChoice.NO)
        assertNull(db.matchesCachedSearch(origin, f))
        assertTrue(db.searchResultRow(origin)?.bodyPlain == null)
        db.setSeen("a", "INBOX", 2, true, 11)
        assertEquals(false, db.matchesCachedSearch(origin, f))
        assertEquals(listOf(2L), rows(SearchCriteria(read = SearchChoice.YES)))
    }

    @Test fun definitiveAttachmentPersistsAcrossHeuristicRefreshButNotGenerationReset() {
        put(uid = 1, attachment = AttachmentState.PRESENT)
        put(uid = 1, attachment = AttachmentState.UNKNOWN, oldHint = false)
        val old = SearchOrigin("a", "INBOX", 11, 1)
        assertEquals(AttachmentState.PRESENT, db.searchResultRow(old)?.attachmentState)
        assertEquals(true, db.searchResultRow(old)?.hasAttachment)
        put(uid = 1, attachment = AttachmentState.ABSENT, oldHint = true)
        assertEquals(AttachmentState.ABSENT, db.searchResultRow(old)?.attachmentState)
        assertEquals(false, db.searchResultRow(old)?.hasAttachment)
        put(validity = 12, uid = 1, attachment = AttachmentState.UNKNOWN, oldHint = true)
        assertEquals(AttachmentState.UNKNOWN, db.searchResultRow(SearchOrigin("a", "INBOX", 12, 1))?.attachmentState)
        assertTrue(rows(SearchCriteria(attachment = SearchChoice.NO)).isEmpty())
    }

    @Test fun searchPageDoesNotDeleteNonmatchesAndStaleClassificationCannotUndoConfirmedFlag() {
        put(uid = 1)
        put(uid = 2)
        val stamp = ImapService.observationBarrier()
        val hit = ImapService.Envelope(1, "John", "john@example.test", "report", 1000, false, true, true,
            uidValidity = 11, mailboxObservation = stamp, attachmentState = AttachmentState.PRESENT)
        assertTrue(db.cachePage("a", "INBOX", ImapService.Page(listOf(hit), 2, null, 11, stamp)))
        assertEquals(listOf(2L, 1L), rows(SearchCriteria()))
        db.setSeen("a", "INBOX", 1, true, 11)
        assertFalse(db.cachePage("a", "INBOX", ImapService.Page(listOf(hit), 2, null, 11, stamp)))
        assertTrue(db.searchResultRow(SearchOrigin("a", "INBOX", 11, 1))!!.seen)
    }

    @Test fun criteriaRejectSimilarAddressesAndParameterizeText() {
        val q = SearchCriteria(from = "john@example.test", general = "%_\\foo")
        assertEquals("john@example.test", q.exactFromAddress())
        assertFalse(q.matchesFrom("john@example.test", "other-john@example.test"))
        assertTrue(q.matchesFrom("Other", "JOHN@example.test"))
        assertFalse(SearchCriteria(from = "bad@").matchesFrom("bad@", "bad@"))
        assertFalse(q.cacheSql().where.contains("john@example.test"))
        assertTrue(q.cacheSql().args.contains("%\\%\\_\\\\foo%"))
        assertEquals(null, SearchCriteria(attachment = SearchChoice.NO).matchesAttachment(AttachmentState.UNKNOWN))
    }
}
