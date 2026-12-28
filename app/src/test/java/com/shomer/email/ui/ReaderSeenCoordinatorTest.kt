package com.shomer.email.ui

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class ReaderSeenCoordinatorTest {
    private data class Key(val account: String, val folder: String, val generation: Long, val uid: Long)
    private val key = Key("test", "INBOX", 8L, 43L)
    private val confirmed = ReaderSeenCoordinator.Outcome(true)

    @Test fun acceptedUnreadRunsAfterBackEvenWhileAutomaticReadWasInFlight() {
        runBlocking {
            val owner = Job()
            val process = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val lane = ReaderSeenCoordinator<Key>(process)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val unreadRan = CompletableDeferred<Unit>()
                val writes = mutableListOf<Boolean>()
                val writer: suspend (Key, ReaderSeenQueue.Change) -> ReaderSeenCoordinator.Outcome = { exact, edit ->
                    assertEquals(key, exact)
                    writes += edit.seen
                    if (edit.seen) {
                        started.complete(Unit)
                        release.await()
                    } else unreadRan.complete(Unit)
                    confirmed
                }
                lane.offer(key, ReaderSeenQueue.Change(true, false, allowImplicit = { owner.isActive }), writer)
                withTimeout(1000) { started.await() }
                lane.offer(key, ReaderSeenQueue.Change(false, true), writer)
                owner.cancel()
                release.complete(Unit)
                withTimeout(1000) { unreadRan.await() }
                assertEquals(listOf(true, false), writes)
            } finally {
                process.cancel()
                owner.cancel()
            }
        }
    }

    @Test fun alreadyAcceptedSameFlagIsNotSentAgainEvenIfLocalConfirmationFailed() {
        runBlocking {
            val process = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val lane = ReaderSeenCoordinator<Key>(process)
                val release = CompletableDeferred<Unit>()
                val notified = CompletableDeferred<Throwable>()
                val reconcileFailure = IOException("cache failure")
                var writes = 0
                val writer: suspend (Key, ReaderSeenQueue.Change) -> ReaderSeenCoordinator.Outcome = { _, _ ->
                    writes++
                    release.await()
                    ReaderSeenCoordinator.Outcome(true, reconcileFailure)
                }
                lane.offer(key, ReaderSeenQueue.Change(true, false), writer)
                lane.offer(key, ReaderSeenQueue.Change(true, true, onFailure = { notified.complete(it) }), writer)
                release.complete(Unit)
                assertSame(reconcileFailure, withTimeout(1000) { notified.await() })
                assertEquals(1, writes)
            } finally {
                process.cancel()
            }
        }
    }

    @Test fun implicitReadNoOpPublishesActualUnreadAndCannotSwallowDeliberateRead() {
        runBlocking {
            val process = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val lane = ReaderSeenCoordinator<Key>(process)
                val release = CompletableDeferred<Unit>()
                val started = CompletableDeferred<Unit>()
                val completed = CompletableDeferred<Unit>()
                val committed = mutableListOf<Boolean>()
                val writes = mutableListOf<Boolean>()
                val writer: suspend (Key, ReaderSeenQueue.Change) -> ReaderSeenCoordinator.Outcome = { _, edit ->
                    writes += edit.explicit
                    if (!edit.explicit) {
                        started.complete(Unit)
                        release.await()
                        ReaderSeenCoordinator.Outcome(true, effectiveSeen = false)
                    } else ReaderSeenCoordinator.Outcome(true, effectiveSeen = true)
                }
                lane.offer(key, ReaderSeenQueue.Change(true, false, onCommitted = { committed += it }), writer)
                withTimeout(1000) { started.await() }
                lane.offer(key, ReaderSeenQueue.Change(true, true, onCommitted = {
                    committed += it
                    completed.complete(Unit)
                }), writer)
                release.complete(Unit)
                withTimeout(1000) { completed.await() }
                assertEquals(listOf(false, true), writes)
                assertEquals(listOf(false, true), committed)
            } finally { process.cancel() }
        }
    }

    @Test fun automaticWorkNotYetStartedIsDroppedAfterReaderLeaves() {
        runBlocking {
            val process = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val lane = ReaderSeenCoordinator<Key>(process)
                var readerPresent = true
                var writes = 0
                lane.offer(key, ReaderSeenQueue.Change(true, false, allowImplicit = { readerPresent })) { _, _ ->
                    writes++
                    confirmed
                }
                readerPresent = false
                yield()
                assertEquals(0, writes)
                assertFalse(lane.displayedSeen(key, cachedSeen = false))
            } finally {
                process.cancel()
            }
        }
    }

    @Test fun equalUidAcrossAnotherAccountFolderOrGenerationDoesNotShareWork() {
        runBlocking {
            val process = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val lane = ReaderSeenCoordinator<Key>(process)
                val release = CompletableDeferred<Unit>()
                val others = listOf(key.copy(account = "other"), key.copy(folder = "Archive"), key.copy(generation = 9))
                val writes = mutableListOf<Key>()
                val ready = CompletableDeferred<Unit>()
                val writer: suspend (Key, ReaderSeenQueue.Change) -> ReaderSeenCoordinator.Outcome = { exact, _ ->
                    writes += exact
                    if (writes.size == 4) ready.complete(Unit)
                    release.await()
                    confirmed
                }
                lane.offer(key, ReaderSeenQueue.Change(false, true), writer)
                others.forEach { lane.offer(it, ReaderSeenQueue.Change(true, true), writer) }
                withTimeout(1000) { ready.await() }
                assertEquals((listOf(key) + others).toSet(), writes.toSet())
                assertFalse(lane.displayedSeen(key, cachedSeen = true))
                assertTrue(others.all { lane.displayedSeen(it, cachedSeen = false) })
                release.complete(Unit)
            } finally {
                process.cancel()
            }
        }
    }

    @Test fun failureIsReportedOnceAndNotRetriedAutomatically() {
        runBlocking {
            val process = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val lane = ReaderSeenCoordinator<Key>(process)
                val notified = CompletableDeferred<Throwable>()
                val offline = IOException("offline fixture")
                var writes = 0
                lane.offer(key, ReaderSeenQueue.Change(false, true, onFailure = { notified.complete(it) })) { _, _ ->
                    writes++
                    ReaderSeenCoordinator.Outcome(false, offline)
                }
                assertSame(offline, withTimeout(1000) { notified.await() })
                yield()
                assertEquals(1, writes)
                assertTrue(lane.displayedSeen(key, cachedSeen = true))
            } finally {
                process.cancel()
            }
        }
    }
}
