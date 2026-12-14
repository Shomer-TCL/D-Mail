package com.shomer.email.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Main-thread intake and one worker per exact message. The provided scope
 * belongs to the app process, not to the reader that accepted the action. */
internal class ReaderSeenCoordinator<K>(private val scope: CoroutineScope) {
    data class Outcome(val serverAccepted: Boolean, val failure: Throwable? = null)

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
                    if (next == null) {
                        drained = true
                        if (current.explicit) result?.failure?.let(current.onFailure)
                        break
                    }
                    // The latest explicit intent is already satisfied on the
                    // server. A failed local reconciliation does not authorize
                    // another STORE, but it still needs honest feedback.
                    if (result?.serverAccepted == true && next.seen == current.seen) {
                        queue.complete(key)
                        drained = true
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
