package com.shomer.email.mail

/** Nonnegative values preserve existing retry counters; negative phases cannot be manually reset. */
internal object OutboxState {
    const val LIMIT = 8
    const val UNCERTAIN = -30
    const val ACCEPTED = -31
    fun claim(attempts: Int) = -(attempts + 1)
    fun handoff(attempts: Int) = -(attempts + 11)
    fun unsent(value: Int) = value >= 0
    fun ready(value: Int) = value in 0 until LIMIT
    fun restore(value: Int) = when (value) {
        in -LIMIT..-1 -> -value - 1
        in -(LIMIT + 10)..-11 -> UNCERTAIN
        else -> value
    }
    fun schedule(value: Int) = ready(restore(value)) || value == ACCEPTED || value in -(LIMIT + 10)..-11
}
