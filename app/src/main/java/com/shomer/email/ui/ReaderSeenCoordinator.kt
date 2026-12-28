package com.shomer.email.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Main-thread intake and one worker per exact message. The provided scope
 * belongs to the app process, not to the reader that accepted the action. */
internal class ReaderSeenCoordinator<K>(private val scope: CoroutineScope) {
    /** [effectiveSeen] is the actual committed cache flag; acceptance is
     * distinct from a requested flag overridden by an earlier explicit intent. */
    data class Outcome(val serverAccepted: Boolean, val failure: Throwable? = null,
                       val effectiveSeen: Boolean? = null)

    private val queue = ReaderSeenQueue<K>()

    fun displayedSeen(key: K, cachedSeen: Boolean) = queue.displayedSeen(key, cachedSeen)

    fun offer(
        key: K,
        change: ReaderSeenQueue.Change,
        write: suspend (K, ReaderSeenQueue.Change) -> Outcome?
    ) {
        val first = queue.offer(key, change) ?: return
        scope.launch {
            var current = first
            var drained = false
            try {
                while (true) {
                    val result = if (current.explicit || current.allowImplicit()) try {
                        write(key, current)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Outcome(false, e)
                    } else null
                    val next = queue.complete(key)
                    result?.effectiveSeen?.let(current.onCommitted)
                    if (next == null) {
                        drained = true
                        if (current.explicit) result?.failure?.let(current.onFailure)
                        break
                    }
                    // A local admission may be a no-op, because an earlier
                    // deliberate unread owns the flag. Deduplicate a matching
                    // newer explicit action only if the effective flag agrees.
                    if (result?.serverAccepted == true && next.seen == current.seen &&
                        (result.effectiveSeen == null || result.effectiveSeen == next.seen)) {
                        queue.complete(key)
                        drained = true
                        result.effectiveSeen?.let(next.onCommitted)
                        result.failure?.let(next.onFailure)
                        break
                    }
                    current = next
                }
            } finally {
                if (!drained) queue.discard(key)
            }
        }
    }
}
