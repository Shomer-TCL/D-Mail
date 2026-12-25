package com.shomer.email.mail

/** Bounded inbox list metadata (never message content). A window is not a complete mailbox page. */
internal object InboxMetadataWindow {
    const val MAX_MEMBERS = 128

    /** A known current generation and already-covered last UID need no additional folder open. */
    fun canSkip(cachedValidity: Long, cachedNewest: Long, validity: Long, nextUid: Long): Boolean =
        cachedValidity > 0 && cachedValidity == validity && cachedNewest in 1..UidPaging.MAX_UID &&
            nextUid in 1..(UidPaging.MAX_UID + 1) && nextUid - 1 == cachedNewest

    /** On an empty/changed cache, seed newest entries; otherwise fetch only newer UIDs. */
    fun range(cachedValidity: Long, cachedNewest: Long, validity: Long, count: Int, seedSize: Int,
              uidAt: (Int) -> Long): LongRange? {
        require(validity in 1..UidPaging.MAX_UID && count >= 0)
        if (count == 0) return null
        val currentCache = cachedValidity == validity && cachedNewest in 1..UidPaging.MAX_UID
        val covered = if (currentCache) UidPaging.lastBefore(count, cachedNewest + 1, uidAt) else 0
        if (covered >= count) return null
        val limit = if (currentCache) MAX_MEMBERS else seedSize.coerceIn(1, MAX_MEMBERS)
        val first = uidAt(maxOf(covered + 1, count - limit + 1))
        val last = uidAt(count)
        check(first in 1..UidPaging.MAX_UID && last in first..UidPaging.MAX_UID)
        if (currentCache) check(first > cachedNewest)
        return first..last
    }

    /** Notification discovery already proved the exact UIDs. Require a one-to-one metadata result. */
    fun <M : Any> exact(uids: List<Long>, resolve: (LongArray) -> List<M?>, uidOf: (M) -> Long): List<M> {
        if (uids.isEmpty()) return emptyList()
        require(uids.all { it in 1..UidPaging.MAX_UID })
        return UidPaging.verifiedMembers(
            uids.minOrNull()!!..uids.maxOrNull()!!, MAX_MEMBERS,
            authoritative = { uids.toLongArray() }, resolve = resolve, uidOf = uidOf
        )
    }
}
