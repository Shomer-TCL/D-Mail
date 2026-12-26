package com.shomer.email.mail

/** Bounded mark-all orchestration. A partial failure never labels an unverified UID as read. */
internal object MarkMailboxRead {
    const val WINDOW_SIZE = 100
    private const val MAX_WINDOWS = 32

    internal fun run(
        ceiling: Long,
        window: (Long) -> LongRange?,
        unread: (LongRange) -> Set<Long>,
        mark: (Set<Long>) -> Unit,
        verify: (Set<Long>) -> Set<Long>,
        shouldContinue: () -> Boolean,
        onVerified: ((Set<Long>) -> Unit)? = null
    ): ImapService.SeenBatch {
        val confirmed = LinkedHashSet<Long>()
        var through = ceiling
        try {
            var windows = 0
            while (onVerified != null || windows++ < MAX_WINDOWS) {
                if (through == 0L) return ImapService.SeenBatch(confirmed, complete = true)
                if (!shouldContinue()) return ImapService.SeenBatch(confirmed, complete = false)
                val range = window(through) ?: return ImapService.SeenBatch(confirmed, complete = true)
                check(range.first in 1..through && range.last == through)
                val candidates = unread(range)
                check(candidates.size <= WINDOW_SIZE && candidates.all { it in range })
                if (candidates.isNotEmpty()) {
                    if (!shouldContinue()) return ImapService.SeenBatch(confirmed, complete = false)
                    // Tagged NO/failure can still follow a partial STORE. Verify the observed
                    // state when the connection remains usable; a broken connection confirms nothing.
                    val changed = runCatching { mark(candidates) }
                    val seen = verify(candidates)
                    check(seen.all { it in candidates })
                    // Stream each bounded verified batch to the process-owned local commit.
                    // Legacy callers keep the previous capped, materialized receipt.
                    if (onVerified == null) confirmed.addAll(seen) else if (seen.isNotEmpty()) onVerified(seen)
                    if (changed.isFailure || seen != candidates)
                        return ImapService.SeenBatch(confirmed, complete = false)
                }
                through = range.first - 1
            }
        } catch (e: Exception) {
            return ImapService.SeenBatch(confirmed, complete = false, failure = e)
        }
        return ImapService.SeenBatch(confirmed, complete = through == 0L)
    }
}
