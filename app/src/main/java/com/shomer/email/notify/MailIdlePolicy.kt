package com.shomer.email.notify

/** All timing is best effort; Android may defer timers or disconnect the radio in Doze. */
internal object MailIdlePolicy {
    const val MAX_ACCOUNTS = 4
    const val RENEW_MS = 25 * 60_000L
    const val UNSUPPORTED_MS = 30 * 60_000L
    const val STALE_RECONNECT_MS = 60_000L
    const val SIGNAL_TTL_MS = 5 * 60_000L

    fun pushPermitted(delivery: String, notifications: Boolean, channel: Boolean): Boolean =
        delivery == "push" && notifications && channel

    fun <T> eligibleAccounts(accounts: List<T>, eligible: (T) -> Boolean): List<T> =
        accounts.asSequence().filter(eligible).take(MAX_ACCOUNTS).toList()

    fun stale(lastSuccess: Long, now: Long, interval: Long): Boolean =
        lastSuccess <= 0 || now < lastSuccess || now - lastSuccess >= interval

    fun retryDelay(failures: Int): Long =
        (30_000L shl failures.coerceIn(0, 5)).coerceAtMost(15 * 60_000L)
}

/**
 * An IDLE change is not an authoritative arrival. Keep a bounded in-process hint until a
 * successful UID check started after it completes; a newer hint cannot be acknowledged by an
 * older worker. If a process dies or a hint expires, periodic WorkManager polling catches up.
 */
internal class MailIdleHints {
    private data class Hint(val token: Long, val deadline: Long)
    private val hints = mutableMapOf<String, Hint>()
    private var next = 0L

    @Synchronized fun signal(id: String, elapsed: Long): Long =
        (++next).also { hints[id] = Hint(it, elapsed + MailIdlePolicy.SIGNAL_TTL_MS) }

    @Synchronized fun pending(id: String, elapsed: Long): Long? {
        val hint = hints[id] ?: return null
        if (elapsed >= hint.deadline) {
            hints.remove(id)
            return null
        }
        return hint.token
    }

    @Synchronized fun complete(id: String, token: Long?) {
        if (token != null && hints[id]?.token == token) hints.remove(id)
    }

    @Synchronized fun clear(id: String) { hints.remove(id) }
}

internal val mailIdleHints = MailIdleHints()

/** A rapid service stop/restart must not overlap the same account's old transport. */
internal class MailIdleLeases {
    private val owners = mutableMapOf<String, Any>()
    @Synchronized fun claim(id: String, owner: Any): Boolean {
        if (id in owners || owners.size >= MailIdlePolicy.MAX_ACCOUNTS) return false
        owners[id] = owner
        return true
    }
    @Synchronized fun release(id: String, owner: Any) {
        if (owners[id] === owner) owners.remove(id)
    }
}
internal val mailIdleLeases = MailIdleLeases()
