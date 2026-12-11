package com.shomer.email.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ReaderBodyLaneTest {
    private fun request(uid: Long, token: Long = uid) = ReaderBodyLane.Target(uid, token)
    private val lane = ReaderBodyLane()

    @Test fun rapidPagingKeepsOneActiveAndOnlyTheLatestWaiting() {
        val initial = request(1)
        lane.want(initial)
        assertSame(initial, lane.start())
        for (uid in 2L..500L) {
            lane.want(request(uid))
            assertNull(lane.start())
        }
        assertNull(lane.finish(initial))
        val final = lane.start()!!
        assertEquals(request(500), final)
        assertSame(final, lane.finish(final))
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
        assertSame(returned, lane.finish(initial))
        assertNull(lane.start())
    }

    @Test fun cachedSelectionOrPauseClearsWaitingWorkAndSuppressesLateDelivery() {
        val initial = request(1)
        lane.want(initial)
        lane.start()
        lane.want(request(2))
        lane.clear()
        assertNull(lane.start())
        assertNull(lane.finish(initial))
        assertNull(lane.start())
    }

    @Test fun resumeBeforeTheOldSocketReturnsDoesNotStartAnotherFetch() {
        val initial = request(1)
        lane.want(initial)
        lane.start()
        lane.clear()
        lane.want(request(2))
        assertNull(lane.finish(initial))
        val resumed = lane.start()!!
        assertEquals(request(2), resumed)
        assertNull(lane.finish(initial))
        assertNull(lane.start())
        assertSame(resumed, lane.finish(resumed))
    }
}
