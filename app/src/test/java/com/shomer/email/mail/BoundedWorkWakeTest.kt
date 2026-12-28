package com.shomer.email.mail

import androidx.work.WorkInfo.State
import org.junit.Assert.*
import org.junit.Test

class BoundedWorkWakeTest {
    @Test fun thousandsOfOfflineAndRunningWakesNeverQueueMoreThanOneSuccessor() {
        val states = mutableListOf(State.ENQUEUED)
        repeat(1000) {
            assertEquals(WorkWakePolicy.Decision.NONE, WorkWakePolicy.decide(states, true))
        }
        // The worker may be past its final journal read: one successor is necessary.
        states[0] = State.RUNNING
        assertEquals(WorkWakePolicy.Decision.NONE, WorkWakePolicy.decide(states, false))
        assertEquals(WorkWakePolicy.Decision.SUCCESSOR, WorkWakePolicy.decide(states, true))
        states.add(State.BLOCKED)
        repeat(1000) {
            assertEquals(WorkWakePolicy.Decision.NONE, WorkWakePolicy.decide(states, true))
        }
        // Once the preceding worker finishes, the successor will read the
        // already-durable journal; don't add an extra one merely because queued.
        states[0] = State.SUCCEEDED
        states[1] = State.ENQUEUED
        assertEquals(WorkWakePolicy.Decision.NONE, WorkWakePolicy.decide(states, true))
        states[1] = State.SUCCEEDED
        assertEquals(WorkWakePolicy.Decision.START, WorkWakePolicy.decide(states, true))
        assertEquals(WorkWakePolicy.Decision.START, WorkWakePolicy.decide(listOf(State.FAILED), false))
    }

    @Test fun executorAdmissionRetainsOnlyLatestPendingWakeAndNeverLosesFinalBoundary() {
        val wake = CoalescedWake<Int>()
        assertTrue(wake.offer(0))
        assertEquals(0, wake.take())
        repeat(1000) { assertFalse(wake.offer(it + 1)) }
        assertEquals(1000, wake.take())
        assertNull(wake.take())
        assertTrue(wake.offer(1001))
        assertEquals(1001, wake.take())
        assertNull(wake.take())
    }
}
