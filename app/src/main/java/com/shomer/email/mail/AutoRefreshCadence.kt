package com.shomer.email.mail

/** A last successful server observation, not a screen visit, owns each deadline.
 * Wall-clock rollback cannot defer a check indefinitely. Android background timing is best effort. */
internal object AutoRefreshCadence {
    const val TICK_MS = 10_000L
    fun interval(minutes: Int): Long? = minutes.takeIf { it in setOf(1, 5, 15, 30, 60, 1440) }
        ?.times(60_000L)
    fun due(last: Long?, now: Long, interval: Long): Boolean =
        last == null || last <= 0L || now < last || now - last >= interval
    fun backgroundMinutes(minutes: Int): Long? = interval(minutes)?.let { maxOf(15L, minutes.toLong()) }
}
