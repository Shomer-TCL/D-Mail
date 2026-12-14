package com.shomer.email.mail

import java.util.concurrent.CancellationException

/** A tagged success and verified local reconciliation are two distinct facts.
 * A failed reconciliation is not authority to repeat an accepted server mutation. */
internal object MailboxMutationCompletion {
    enum class Outcome { REJECTED, CONFIRMED, NEEDS_REFRESH }

    fun sameGeneration(expected: Long, observed: Long) = expected > 0L && expected == observed

    fun finish(serverAccepted: Boolean, commitIfOwned: () -> Boolean): Outcome = when {
        !serverAccepted -> Outcome.REJECTED
        reconcile(commitIfOwned) -> Outcome.CONFIRMED
        else -> Outcome.NEEDS_REFRESH
    }

    /** Partial batches use the same local guard but keep their partial UI outcome. */
    fun reconcile(commitIfOwned: () -> Boolean): Boolean = try {
        commitIfOwned()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}
