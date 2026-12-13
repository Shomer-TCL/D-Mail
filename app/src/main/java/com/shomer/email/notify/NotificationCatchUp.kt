package com.shomer.email.notify

import com.shomer.email.mail.UidPaging

/** Tracks the highest accounted-for UID, including holes and already-read mail. */
internal object NotificationCatchUp {
    data class Cursor(val validity: Long, val through: Long)
    data class Window(val through: Long, val fetch: Boolean, val more: Boolean)
    const val MAX_MEMBERS = 128

    /**
     * Bound the window by number of existing messages, not numerical UID width.
     * The sequence positions are only probes for a candidate upper bound; the
     * caller must verify the *whole* candidate UID interval before advancing.
     */
    fun window(
        prior: Cursor?, validity: Long, ceiling: Long, count: Int, uidAt: (Int) -> Long
    ): Window {
        require(validity in 1..UidPaging.MAX_UID && ceiling in 0..UidPaging.MAX_UID && count >= 0)
        if (prior == null || prior.validity != validity) return Window(ceiling, false, false)
        val after = prior.through
        require(after in 0..UidPaging.MAX_UID)
        if (after >= ceiling) return Window(after, false, false)
        val covered = UidPaging.lastBefore(count, after + 1, uidAt)
        val through = if (count - covered <= MAX_MEMBERS) ceiling else {
            uidAt(covered + MAX_MEMBERS).also { check(it in (after + 1)..ceiling) }
        }
        return Window(through, true, through < ceiling)
    }
}
