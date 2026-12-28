package com.shomer.email.ui

/** Main-thread FIFO handoff, with one latest explicit intent per message. */
internal class ReaderSeenQueue<K> {
    data class Change(
        val seen: Boolean,
        val explicit: Boolean,
        val allowImplicit: () -> Boolean = ALWAYS,
        val onFailure: (Throwable) -> Unit = IGNORE,
        val onCommitted: (Boolean) -> Unit = IGNORE_COMMIT
    )

    private companion object {
        val ALWAYS: () -> Boolean = { true }
        val IGNORE: (Throwable) -> Unit = {}
        val IGNORE_COMMIT: (Boolean) -> Unit = {}
    }
    private data class Entry(var running: Change, var latest: Change? = null)
    private val changes = HashMap<K, Entry>()

    /** Return the first operation only; an existing worker will drain later decisions. */
    fun offer(uid: K, change: Change): Change? {
        val entry = changes[uid]
        if (entry == null) {
            changes[uid] = Entry(change)
            return change
        }
        if (change.explicit) entry.latest = change
        return null
    }

    fun displayedSeen(uid: K, cachedSeen: Boolean): Boolean =
        changes[uid]?.let { (it.latest ?: it.running).seen } ?: cachedSeen

    fun complete(uid: K): Change? {
        val entry = changes[uid] ?: return null
        val next = entry.latest
        if (next == null) changes.remove(uid)
        else {
            entry.running = next
            entry.latest = null
        }
        return next
    }

    fun discard(uid: K) {
        changes.remove(uid)
    }
}
