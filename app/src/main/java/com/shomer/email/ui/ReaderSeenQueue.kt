package com.shomer.email.ui

/** Main-thread FIFO handoff, with one latest explicit intent per message. */
internal class ReaderSeenQueue {
    data class Change(val seen: Boolean, val explicit: Boolean)
    private data class Entry(var running: Change, var latest: Change? = null)
    private val changes = HashMap<Long, Entry>()

    /** Return the first operation only; an existing worker will drain later decisions. */
    fun offer(uid: Long, change: Change): Change? {
        val entry = changes[uid]
        if (entry == null) {
            changes[uid] = Entry(change)
            return change
        }
        if (change.explicit) entry.latest = change
        return null
    }

    fun displayedSeen(uid: Long, cachedSeen: Boolean): Boolean =
        changes[uid]?.let { (it.latest ?: it.running).seen } ?: cachedSeen

    fun complete(uid: Long): Change? {
        val entry = changes[uid] ?: return null
        val next = entry.latest
        if (next == null) changes.remove(uid)
        else {
            entry.running = next
            entry.latest = null
        }
        return next
    }

    fun discard(uid: Long) {
        changes.remove(uid)
    }
}
