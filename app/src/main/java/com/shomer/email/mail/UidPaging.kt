package com.shomer.email.mail

/** IMAP UIDs are strictly increasing within a mailbox generation. Sequence
 * positions are used only to find a fresh page window in the current snapshot. */
internal object UidPaging {
    const val MAX_UID = 0xffffffffL
    const val MAX_PAGE_SIZE = 200
    const val MAX_SEARCH_HITS = 100

    fun lastBefore(count: Int, exclusive: Long, uidAt: (Int) -> Long): Int {
        var lo = 1
        var hi = count
        var last = 0
        while (lo <= hi) {
            val mid = lo + (hi - lo) / 2
            val uid = uidAt(mid)
            check(uid in 1..MAX_UID) { "Invalid mailbox UID" }
            if (uid < exclusive) {
                last = mid
                if (mid == count) break
                lo = mid + 1
            } else hi = mid - 1
        }
        return last
    }
}
