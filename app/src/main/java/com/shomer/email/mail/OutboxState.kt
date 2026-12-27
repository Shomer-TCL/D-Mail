package com.shomer.email.mail

/** Nonnegative values preserve existing retry counters; negative phases require their own explicit transition. */
internal object OutboxState {
    const val LIMIT = 8
    const val UNCERTAIN = -30
    const val ACCEPTED = -31
    // An explicit, one-attempt retry of a possibly delivered message. Never
    // convert it into a normal automatically retryable/definitely-unsent row.
    const val MANUAL_RETRY = -32
    const val MANUAL_CLAIM = -33
    const val MANUAL_HANDOFF = -34
    // A durable read-only request and proven Sent copy, respectively. Neither
    // state may start SMTP or append to Sent.
    const val VERIFY_PENDING = -35
    const val VERIFIED_SENT = -36
    const val ACCEPTED_RETRY = -37
    const val CANCELED = LIMIT + 1

    fun cancelable(value: Int) = value in 0 until LIMIT || value in -LIMIT..-1 ||
        value == MANUAL_RETRY || value == MANUAL_CLAIM
    fun canceled(value: Int): Int? = when {
        value == MANUAL_RETRY || value == MANUAL_CLAIM -> UNCERTAIN
        cancelable(value) -> CANCELED
        else -> null
    }
    fun claim(attempts: Int) = if (attempts == MANUAL_RETRY) MANUAL_CLAIM else -(attempts + 1)
    fun handoff(attempts: Int) = if (attempts == MANUAL_RETRY) MANUAL_HANDOFF else -(attempts + 11)
    fun unsent(value: Int) = value >= 0
    fun ready(value: Int) = value in 0 until LIMIT || value == MANUAL_RETRY
    fun isManual(value: Int) = value == MANUAL_RETRY
    fun handoffPhase(value: Int) = value in -(LIMIT + 10)..-11 || value == MANUAL_HANDOFF
    fun failed(value: Int, permanent: Boolean): Int =
        if (isManual(value)) UNCERTAIN else if (permanent) LIMIT else value + 1
    fun blocked(value: Int) = if (isManual(value)) UNCERTAIN else LIMIT
    fun restore(value: Int) = when (value) {
        MANUAL_CLAIM, MANUAL_HANDOFF -> UNCERTAIN
        in -LIMIT..-1 -> -value - 1
        in -(LIMIT + 10)..-11 -> UNCERTAIN
        else -> value
    }
    fun schedule(value: Int) = ready(restore(value)) || value in listOf(ACCEPTED, VERIFY_PENDING, VERIFIED_SENT, ACCEPTED_RETRY) || handoffPhase(value) || value == MANUAL_CLAIM
}
