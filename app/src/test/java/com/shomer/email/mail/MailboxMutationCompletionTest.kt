package com.shomer.email.mail

import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class MailboxMutationCompletionTest {
    @Test fun serverRejectionDoesNotReconcileLocally() {
        assertEquals(MailboxMutationCompletion.Outcome.REJECTED,
            MailboxMutationCompletion.finish(false) { fail("reject must not touch the cache"); false })
    }

    @Test fun serverAcceptanceRequiresLocalReconciliation() {
        var commits = 0
        assertEquals(MailboxMutationCompletion.Outcome.CONFIRMED,
            MailboxMutationCompletion.finish(true) { commits++; true })
        assertEquals(1, commits)
        assertEquals(MailboxMutationCompletion.Outcome.NEEDS_REFRESH,
            MailboxMutationCompletion.finish(true) { false })
    }

    @Test fun noStampAndReusedUidGenerationAreNotAuthority() {
        assertTrue(MailboxMutationCompletion.sameGeneration(109L, 109L))
        assertFalse(MailboxMutationCompletion.sameGeneration(109L, 110L))
        assertFalse(MailboxMutationCompletion.sameGeneration(109L, 0L))
        assertFalse(MailboxMutationCompletion.sameGeneration(0L, 0L))
    }

    @Test fun localWriteFailureIsRefreshRequiredNotRejectedOrSuccessful() {
        assertEquals(MailboxMutationCompletion.Outcome.NEEDS_REFRESH,
            MailboxMutationCompletion.finish(true) { throw IOException("cache unavailable") })
    }

    @Test fun cancellationPropagatesRatherThanConfirming() {
        assertThrows(CancellationException::class.java) {
            MailboxMutationCompletion.finish(true) { throw CancellationException() }
        }
    }
}
