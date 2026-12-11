package com.shomer.email.notify

/** Tracks the highest accounted-for UID, including holes and already-read mail. */
internal object NotificationCatchUp {
    data class Cursor(val validity: Long, val through: Long)
    data class Window(val through: Long, val fetch: Boolean, val more: Boolean)
    private const val WINDOW = 512L

    fun window(prior: Cursor?, validity: Long, ceiling: Long): Window {
        require(validity > 0 && ceiling in 0..0xffff_ffffL)
        if (prior == null || prior.validity != validity) return Window(ceiling, false, false)
        if (prior.through >= ceiling) return Window(prior.through, false, false)
        val through = minOf(prior.through + WINDOW, ceiling)
        return Window(through, true, through < ceiling)
    }

    fun commitIfHandled(unread: Int, post: () -> Boolean, commit: () -> Boolean): Boolean =
        (unread == 0 || post()) && commit()
}
