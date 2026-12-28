package com.shomer.email.mail

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future

/** Durable admission for an already-committed journal/cursor.
 * A queued/blocked job starts after the intent was committed and can observe
 * it. A running job may have passed its final drain; give it ONE successor.
 * A finished chain starts afresh. Never replace/cancel a running transport. */
internal object WorkWakePolicy {
    enum class Decision { NONE, START, SUCCESSOR }

    fun decide(states: Collection<WorkInfo.State>, afterRunning: Boolean): Decision {
        if (states.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED }) return Decision.NONE
        if (states.any { it == WorkInfo.State.RUNNING })
            return if (afterRunning) Decision.SUCCESSOR else Decision.NONE
        return Decision.START
    }
}

/** Process-local serialization around WorkManager's persisted state transitions.
 * All callers are worker threads; network work is never done under this lock.
 * A timed-out enqueue remains tracked until its operation actually finishes,
 * so another kick cannot race an unknown pending insertion. */
internal object BoundedWorkWake {
    private val stripes = Array(16) { Any() }
    private val enqueuing = ConcurrentHashMap<String, Future<*>>()

    fun admit(wm: WorkManager, name: String, afterRunning: Boolean, request: () -> OneTimeWorkRequest) {
        synchronized(stripes[(name.hashCode() and Int.MAX_VALUE) % stripes.size]) {
            // A previous Operation may have timed out locally but still be
            // waiting on WorkManager's database. Never insert around it.
            enqueuing[name]?.let { previous ->
                try { previous.get(10, TimeUnit.SECONDS) }
                finally { if (previous.isDone) enqueuing.remove(name, previous) }
            }
            val states = wm.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).map { it.state }
            val decision = WorkWakePolicy.decide(states, afterRunning)
            if (decision == WorkWakePolicy.Decision.NONE) return
            val policy = if (decision == WorkWakePolicy.Decision.START) ExistingWorkPolicy.KEEP
                else ExistingWorkPolicy.APPEND_OR_REPLACE
            val operation = wm.enqueueUniqueWork(name, policy, request()).result
            enqueuing[name] = operation
            try { operation.get(10, TimeUnit.SECONDS) }
            finally { if (operation.isDone) enqueuing.remove(name, operation) }
        }
    }
}

/** At most one executor task and one pending wake; no recall of mail contents.
 * Offer and take/finish share a lock so the final-empty boundary cannot lose
 * a concurrent signal. The durable journal still handles process loss. */
internal class CoalescedWake<T : Any> {
    private var running = false
    private var pending: T? = null

    @Synchronized fun offer(value: T): Boolean {
        pending = value
        if (running) return false
        running = true
        return true
    }

    @Synchronized fun take(): T? {
        val next = pending
        pending = null
        if (next == null) running = false
        return next
    }
}
