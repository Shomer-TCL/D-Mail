package com.shomer.email.mail

/** IMAP UIDs are strictly increasing within a mailbox generation. Sequence
 * positions are used only to find a fresh page window in the current snapshot. */
internal object UidPaging {
    const val MAX_UID = 0xffffffffL
    const val MAX_PAGE_SIZE = 200
    const val MAX_SEARCH_HITS = 100

    /**
     * A tagged-OK UID listing defines membership, not JavaMail's range lookup,
     * which may silently omit results it cannot map to its sequence cache.
     * Fail the whole interval if its membership cannot be proved.
     */
    fun <M : Any> verifiedMembers(
        range: LongRange,
        max: Int,
        authoritative: () -> LongArray,
        resolve: (LongArray) -> List<M?>,
        uidOf: (M) -> Long
    ): List<M> {
        val live = authoritative()
        val expected = live.toSet()
        check(live.size <= max && expected.size == live.size && expected.all { it in range }) {
            "Could not verify mailbox UID membership"
        }
        if (live.isEmpty()) return emptyList()
        val messages = resolve(live).filterNotNull()
        check(messages.size == live.size && messages.map(uidOf).toSet() == expected) {
            "Could not verify mailbox UID membership"
        }
        return messages
    }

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
