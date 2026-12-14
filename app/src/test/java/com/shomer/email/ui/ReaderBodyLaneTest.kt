package com.shomer.email.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ReaderBodyLaneTest {
    private fun request(uid: Long, token: Long = uid) = ReaderBodyLane.Target(uid, token)
    private val lane = ReaderBodyLane<String?>()

    @Test fun rapidPagingKeepsOneActiveAndOnlyTheLatestWaiting() {
        val initial = request(1)
        lane.want(initial)
        assertSame(initial, lane.start())
        for (uid in 2L..500L) {
            lane.want(request(uid))
            assertNull(lane.start())
        }
        lane.finish(initial, "old failure")
        assertNull(lane.take(initial))
        val final = lane.start()!!
        assertEquals(request(500), final)
        lane.finish(final, "latest failure")
        assertSame(final, lane.take(final)?.target)
        assertNull(lane.start())
    }

    @Test fun returningToActiveUidReusesItsResultWithTheLatestDisplayToken() {
        val initial = request(1)
        lane.want(initial)
        lane.start()
        lane.want(request(2))
        val returned = request(1, 3)
        lane.want(returned)
        assertNull(lane.start())
        lane.finish(initial, "failure")
        assertNull(lane.take(initial))
        assertSame(returned, lane.take(returned)?.target)
        assertNull(lane.start())
    }

    @Test fun cachedSelectionOrNavigationClearsWaitingWorkAndSuppressesLateDelivery() {
        val initial = request(1)
        lane.want(initial)
        lane.start()
        lane.want(request(2))
        lane.clear()
        assertNull(lane.start())
        lane.finish(initial, "failure")
        assertNull(lane.take(initial))
        assertNull(lane.start())
    }

    @Test fun resumeBeforeTheOldSocketReturnsDoesNotStartAnotherFetch() {
        val initial = request(1)
        lane.want(initial)
        lane.start()
        lane.want(request(2))
        assertNull(lane.start())
        lane.finish(initial, "old failure")
        val resumed = lane.start()!!
        assertEquals(request(2), resumed)
        lane.finish(initial, "duplicate completion")
        assertNull(lane.start())
        lane.finish(resumed, "retryable failure")
        assertSame(resumed, lane.take(resumed)?.target)
    }

    @Test fun pausedFailureIsDeliveredOnceInsteadOfStartingAnotherFetch() {
        val visible = request(5, 12)
        lane.want(visible)
        assertSame(visible, lane.start())
        // The Activity is paused and leaves the matching result unconsumed.
        lane.finish(visible, "message no longer exists")
        lane.abandon(visible)
        lane.want(visible) // Merely resuming the same visit is not explicit retry.
        assertNull(lane.start())
        assertEquals("message no longer exists", lane.take(visible)?.result)
        assertNull(lane.take(visible))
        assertNull(lane.start())
    }

    @Test fun pausedSuccessCanBeConsumedEvenWhenResultValueIsNull() {
        val visible = request(5, 12)
        lane.want(visible)
        lane.start()
        lane.finish(visible, null)
        val completed = checkNotNull(lane.take(visible))
        assertEquals(visible, completed.target)
        assertNull(completed.result)
    }

    @Test fun deferredFailureDoesNotReachAReplacementVisitOrSurviveAnExplicitRetry() {
        val visible = request(5, 12)
        lane.want(visible)
        lane.start()
        lane.finish(visible, "network failure")

        lane.clear()
        val retried = request(5, 13)
        lane.want(retried)
        assertNull(lane.take(visible))
        assertNull(lane.take(retried))
        assertSame(retried, lane.start())
    }
}
