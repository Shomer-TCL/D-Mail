package com.shomer.email.mail

import com.sun.mail.iap.ProtocolException
import com.sun.mail.iap.Response
import com.sun.mail.imap.protocol.FetchResponse
import com.sun.mail.imap.protocol.IMAPResponse
import javax.mail.search.AndTerm
import javax.mail.search.BodyTerm
import javax.mail.search.FlagTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.OrTerm
import javax.mail.search.ReceivedDateTerm
import javax.mail.search.SubjectTerm
import org.junit.Assert.*
import org.junit.Test

class StructuredServerSearchTest {
    @Test fun combinedNativePredicatesUseAndWithGeneralOrAndNoAttachmentSearchKey() {
        val criteria = SearchCriteria(general = "שלום", from = "a@example.test", toCc = "sales",
            subject = "invoice", body = "order", read = SearchChoice.NO, starred = SearchChoice.YES,
            attachment = SearchChoice.YES, fromMillis = 1_700_000_000_000L, toExclusiveMillis = 1_700_086_400_000L)
        val terms = (StructuredServerSearch.term(criteria) as AndTerm).terms.toList()
        assertEquals(9, terms.size)
        assertEquals(4, (terms[0] as OrTerm).terms.size)
        assertTrue(terms[1] is FromStringTerm)
        assertEquals(2, (terms[2] as OrTerm).terms.size)
        assertTrue(terms[3] is SubjectTerm)
        assertTrue(terms[4] is BodyTerm)
        assertTrue(terms[5] is FlagTerm)
        assertTrue(terms[6] is FlagTerm)
        assertTrue(terms[7] is ReceivedDateTerm)
        assertTrue(terms[8] is ReceivedDateTerm)
        assertNull(StructuredServerSearch.term(SearchCriteria(attachment = SearchChoice.YES)))
    }

    @Test fun exactDateAndFlagsDistinguishUnknownAndExclusiveEnd() {
        val criteria = SearchCriteria(fromMillis = 100L, toExclusiveMillis = 200L,
            read = SearchChoice.NO, starred = SearchChoice.YES)
        fun match(date: Long, seen: Boolean = false, flagged: Boolean = true) =
            StructuredServerSearch.dateAndFlags(criteria, date, seen, flagged)
        assertEquals(StructuredServerSearch.Match.YES, match(100L))
        assertEquals(StructuredServerSearch.Match.YES, match(199L))
        assertEquals(StructuredServerSearch.Match.NO, match(200L))
        assertEquals(StructuredServerSearch.Match.NO, match(99L))
        assertEquals(StructuredServerSearch.Match.NO, match(150L, seen = true))
        assertEquals(StructuredServerSearch.Match.NO, match(150L, flagged = false))
        assertEquals(StructuredServerSearch.Match.UNKNOWN, match(0L))
    }

    @Test fun pagingBoundsAndSparseUidRangesDoNotSkipOlderSearchHits() {
        fun uid(position: Int): Long = position * 10_000L
        val range = StructuredServerSearch.window(2500, null, uidAt = ::uid)!!
        assertEquals(14_770_000L..25_000_000L, range)
        val page = ServerSearch.Result(longArrayOf(25_000_000L, 24_000_000L), true)
        assertEquals(24_000_000L, StructuredServerSearch.nextBoundary(range, page))
        val older = StructuredServerSearch.window(2500, 24_000_000L, uidAt = ::uid)!!
        assertEquals(23_990_000L, older.last)
        assertEquals(range.first, StructuredServerSearch.nextBoundary(range, ServerSearch.Result(longArrayOf(), false)))
        assertNull(StructuredServerSearch.nextBoundary(1L..10L, ServerSearch.Result(longArrayOf(), false)))
        assertNull(StructuredServerSearch.window(0, null, uidAt = ::uid))
        assertThrows(IllegalStateException::class.java) {
            StructuredServerSearch.nextBoundary(range, ServerSearch.Result(longArrayOf(1), false))
        }
    }

    @Test fun allFolderVisitsPrioritizeUnvisitedAndDoNotStarveOlderPages() {
        val names = listOf("A", "C", "B", "Archive", "INBOX", "Sent", "D")
        val first = StructuredServerSearch.foldersForVisit(names, emptyMap())
        assertEquals(listOf("INBOX", "A", "Archive", "B"), first)
        val cursors = first.associateWith { StructuredSearchCursor(7, 100, done = it == "B", round = 1) }
        assertEquals(listOf("C", "D", "Sent", "INBOX"), StructuredServerSearch.foldersForVisit(names, cursors))
        assertTrue(isTrashJunkFolderName("[Gmail]/Trash"))
        assertTrue(isTrashJunkFolderName("INBOX.Junk E-mail"))
        assertTrue(StructuredServerSearch.excludedFolder("Localized special folder", listOf("\\Junk")))
        assertFalse(StructuredServerSearch.excludedFolder("Archive", listOf("\\Archive")))
        assertFalse(isTrashJunkFolderName("Spam complaints"))
    }

    private fun fetch(uid: Long, structure: String): Response =
        FetchResponse(IMAPResponse("* 1 FETCH (UID $uid BODYSTRUCTURE $structure)"))

    private val plain = """("TEXT" "PLAIN" ("CHARSET" "UTF-8") NIL NIL "7BIT" 20 1 NIL NIL NIL NIL)"""
    private val html = """("TEXT" "HTML" ("CHARSET" "UTF-8") NIL NIL "7BIT" 20 1 NIL NIL NIL NIL)"""
    private val pdf = """("APPLICATION" "PDF" ("NAME" "report.pdf") NIL NIL "BASE64" 200 NIL ("ATTACHMENT" ("FILENAME" "report.pdf")) NIL NIL)"""
    private val inlineImage = """("IMAGE" "PNG" ("NAME" "inline.png") "<cid>" NIL "BASE64" 200 NIL ("INLINE" ("FILENAME" "inline.png")) NIL NIL)"""
    private val ambiguous = """("APPLICATION" "OCTET-STREAM" NIL NIL NIL "BASE64" 200 NIL NIL NIL NIL)"""

    @Test fun rawBodystructureDistinguishesBodyInlineResourcesAttachmentsAndUnknown() {
        val withAttachment = """($plain$pdf "MIXED" NIL NIL NIL NIL)"""
        val withInline = """($html$inlineImage "RELATED" NIL NIL NIL NIL)"""
        val alternative = """($plain$html "ALTERNATIVE" NIL NIL NIL NIL)"""
        val results = StructuredServerSearch.structureResponses(arrayOf(
            fetch(1, plain), fetch(2, withAttachment), fetch(3, withInline),
            fetch(4, alternative), fetch(5, ambiguous), fetch(7, pdf), fetch(7, pdf),
            fetch(88, pdf)
        ), setOf(1L, 2L, 3L, 4L, 5L, 6L, 7L))
        val states = results.mapValues { it.value.state }
        assertEquals(AttachmentState.ABSENT, states[1L])
        assertEquals(AttachmentState.PRESENT, states[2L])
        assertTrue(results.getValue(2L).legacyIndicator)
        assertEquals(AttachmentState.ABSENT, states[3L])
        assertEquals(AttachmentState.ABSENT, states[4L])
        assertEquals(AttachmentState.UNKNOWN, states[5L])
        assertEquals(AttachmentState.UNKNOWN, states[6L])
        assertEquals(AttachmentState.UNKNOWN, states[7L])
        assertFalse(88L in states)
        assertEquals(StructuredServerSearch.Match.UNKNOWN,
            StructuredServerSearch.attachmentMatch(SearchChoice.NO, AttachmentState.UNKNOWN))
        assertEquals(StructuredServerSearch.Match.UNKNOWN,
            StructuredServerSearch.attachmentMatch(SearchChoice.YES, AttachmentState.UNKNOWN))
        assertEquals(StructuredServerSearch.Match.YES,
            StructuredServerSearch.attachmentMatch(SearchChoice.NO, AttachmentState.ABSENT))
        assertEquals(StructuredServerSearch.Match.NO,
            StructuredServerSearch.attachmentMatch(SearchChoice.NO, AttachmentState.PRESENT))
    }

    @Test fun scopedSearchRejectsOutOfRangeUidEvenWhenCapWouldDiscardIt() {
        val responses: Array<Response?> = arrayOf(IMAPResponse("* SEARCH 1 8 9"), IMAPResponse("A1 OK done"))
        assertThrows(ProtocolException::class.java) { ServerSearch.collect(responses, 1, 7L..9L) }
    }
}
