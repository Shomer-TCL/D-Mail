package com.shomer.email.db

import com.shomer.email.mail.ImapService
import com.shomer.email.mail.UidPaging

/**
 * Structural proof of an accepted initial fetchPage(null, pageSize) observation.
 * It does not prove a page from an older-page request is an initial head; the caller
 * must supply only the actual accepted initial-head response. The verified range
 * may extend past the highest live UID (UIDNEXT covers deleted top messages).
 */
internal data class MetadataHeadProof private constructor(
    val validity: Long,
    val newestUid: Long,
    val verifiedRange: LongRange?,
    val nextBeforeUid: Long?,
    val uids: List<Long>,
    val totalCount: Int
) {
    companion object {
        fun from(page: ImapService.Page, pageSize: Int): MetadataHeadProof? {
            if (pageSize !in 1..UidPaging.MAX_PAGE_SIZE || page.uidValidity !in 1..UidPaging.MAX_UID ||
                page.mailboxObservation <= 0L || page.totalCount < 0 ||
                page.searchIncomplete || page.searchTruncated) return null

            val range = page.verifiedRange
            val cursor = page.nextBeforeUid
            if (range != null && (range.isEmpty() || range.first !in 1..UidPaging.MAX_UID ||
                    range.last !in range.first..UidPaging.MAX_UID)) return null

            if (page.envelopes.size != minOf(page.totalCount, pageSize)) return null
            if (page.totalCount == 0) {
                // An initial empty mailbox may have UIDNEXT==1 (no range), or an
                // historical UID ceiling after deletion (verified empty 1..ceiling).
                if (cursor != null || (range != null && range.first != 1L)) return null
                return MetadataHeadProof(page.uidValidity, 0L, range, null, emptyList(), 0)
            }
            if (range == null) return null

            val ids = page.envelopes.map { envelope ->
                if (envelope.uid !in range || envelope.uidValidity != page.uidValidity ||
                    envelope.mailboxObservation != page.mailboxObservation) return null
                envelope.uid
            }.sortedDescending()
            if (ids.distinct().size != ids.size) return null

            if (page.totalCount <= pageSize) {
                // Full coverage starts at UID 1, even if the lowest extant UID is larger.
                if (cursor != null || range.first != 1L) return null
            } else {
                // A bounded initial page starts at the lowest UID actually returned.
                if (cursor == null || cursor <= 1L || cursor != range.first || cursor != ids.last()) return null
            }
            return MetadataHeadProof(page.uidValidity, ids.first(), range, cursor, ids, page.totalCount)
        }
    }
}
