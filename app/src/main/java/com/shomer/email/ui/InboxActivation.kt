package com.shomer.email.ui

/** Scroll identity and activation identity differ: a conversation can keep its
 * oldest UID while the displayed head and actionable membership change. */
internal enum class InboxActivationScope { MAILBOX, SEARCH, CONVERSATION, SELECTION }

internal data class InboxAction<T>(
    val representative: T,
    val members: List<T>,
    val scope: InboxActivationScope,
    val marked: Boolean
)

/** Keeps only one bounded adapter snapshot. Removing, changing, or ambiguously
 * repeating a key retires the old token, even if the original value later returns. */
internal class InboxActivationTokens<K, T> {
    private data class Entry<T>(val action: T, val token: Long)
    private var entries: Map<K, Entry<T>> = emptyMap()
    private var next = 1L

    fun publish(rows: List<Pair<K, T>>): List<Long?> {
        val counts = rows.groupingBy { it.first }.eachCount()
        val updated = HashMap<K, Entry<T>>(rows.size)
        val tokens = rows.map { (key, action) ->
            if (counts[key] != 1) null
            else {
                val current = entries[key]?.takeIf { it.action == action } ?: Entry(action, next++)
                updated[key] = current
                current.token
            }
        }
        entries = updated
        return tokens
    }
}
