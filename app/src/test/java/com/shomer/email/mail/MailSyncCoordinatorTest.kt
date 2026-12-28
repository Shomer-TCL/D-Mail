package com.shomer.email.mail

import com.shomer.email.mail.MailSyncCoordinator.CancelReason
import com.shomer.email.mail.MailSyncCoordinator.Identity
import com.shomer.email.mail.MailSyncCoordinator.Kind
import com.shomer.email.mail.MailSyncCoordinator.Outcome
import com.shomer.email.mail.MailSyncCoordinator.Parameters
import com.shomer.email.mail.MailSyncCoordinator.Priority
import com.shomer.email.mail.MailSyncCoordinator.RejectReason
import com.shomer.email.mail.MailSyncCoordinator.Request
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** No Android runtime, sockets, credentials, files, or wall-time sleeps. Gates establish ordering. */
class MailSyncCoordinatorTest {
    private val a = Identity("fixture-a", "configuration-a")
    private val b = Identity("fixture-b", "configuration-b")
    private val c = Identity("fixture-c", "configuration-c")
    private fun head(identity: Identity, scope: MailSyncCoordinator.ViewScope? = null,
        priority: Priority = Priority.VISIBLE, fresh: Boolean = false, timeout: Long = 60_000L) =
        Request(identity, "INBOX", Parameters.Head(50), priority, scope, fresh, timeout)
    private fun count(identity: Identity, days: Int = 7, zone: String = "UTC") =
        Request(identity, "INBOX", Parameters.Count(1000L, days, zone), Priority.BACKGROUND)

    private fun <T> successful(result: Outcome<T>): T = (result as Outcome.Success<T>).value

    @Test fun repeatedNavigationSharesRunningExactWorkWithoutKillingItAndOtherAccountsProceed() = runBlocking {
        withTimeout(8_000L) {
            val lane = MailSyncCoordinator(Dispatchers.Default)
            try {
                assertTrue(lane.replaceRoster(1, listOf(a, b, c)))
                val head = lane.operation<String>(Kind.HEAD)
                val startedA = CompletableDeferred<Unit>()
                val startedB = CompletableDeferred<Unit>()
                val startedC = CompletableDeferred<Unit>()
                val releaseA = CompletableDeferred<Unit>()
                val releaseB = CompletableDeferred<Unit>()
                val starts = AtomicInteger()
                val firstScope = lane.newScope()
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a, firstScope)) { lease ->
                        starts.incrementAndGet()
                        startedA.complete(Unit)
                        releaseA.await()
                        lease.ensureCurrent()
                        "a"
                    }
                }
                startedA.await()
                // A new screen may attach to the same exact running observation.
                val returnedScope = lane.newScope()
                val repeated = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a, returnedScope)) { error("duplicate running request") }
                }
                lane.cancelScope(firstScope)
                assertEquals(Outcome.Cancelled(CancelReason.VIEW_SCOPE), first.await())
                assertEquals(1, lane.busy.value.items.count { it.running })

                val other = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(b)) {
                        startedB.complete(Unit)
                        releaseB.await()
                        "b"
                    }
                }
                startedB.await()
                val third = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(c)) { startedC.complete(Unit); "c" }
                }
                assertFalse(startedC.isCompleted)
                assertEquals(2, lane.busy.value.items.count { it.running })
                releaseB.complete(Unit)
                assertEquals("b", successful(other.await()))
                startedC.await()
                assertEquals("c", successful(third.await()))
                assertFalse(repeated.isCompleted) // slow A did not stop B or C.
                releaseA.complete(Unit)
                assertEquals("a", successful(repeated.await()))
                assertEquals(1, starts.get())
            } finally { lane.shutdown() }
        }
    }

    @Test fun freshManualQueuesOneSuccessorAndWinsOverOlderBackgroundWork() = runBlocking {
        withTimeout(8_000L) {
            val lane = MailSyncCoordinator(Dispatchers.Default, maxAccounts = 1)
            try {
                lane.replaceRoster(1, listOf(a, b))
                val head = lane.operation<Int>(Kind.HEAD)
                val count = lane.operation<Int>(Kind.COUNT)
                val firstStarted = CompletableDeferred<Unit>()
                val firstRelease = CompletableDeferred<Unit>()
                val manualStarted = CompletableDeferred<Unit>()
                val manualRelease = CompletableDeferred<Unit>()
                val backgroundStarted = CompletableDeferred<Unit>()
                val old = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a, priority = Priority.BACKGROUND)) {
                        firstStarted.complete(Unit)
                        firstRelease.await()
                        1
                    }
                }
                firstStarted.await()
                val oldBackground = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(count, count(b)) { backgroundStarted.complete(Unit); 3 }
                }
                val fresh = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a, priority = Priority.MANUAL, fresh = true)) {
                        manualStarted.complete(Unit)
                        manualRelease.await()
                        2
                    }
                }
                val anotherClick = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a, priority = Priority.MANUAL, fresh = true)) {
                        error("manual successor was not coalesced")
                    }
                }
                assertFalse(manualStarted.isCompleted)
                assertEquals(2, lane.busy.value.items.count { !it.running }) // one fresh successor + background
                firstRelease.complete(Unit)
                assertEquals(1, successful(old.await()))
                manualStarted.await()
                assertFalse(backgroundStarted.isCompleted)
                manualRelease.complete(Unit)
                assertEquals(2, successful(fresh.await()))
                assertEquals(2, successful(anotherClick.await()))
                backgroundStarted.await()
                assertEquals(3, successful(oldBackground.await()))
            } finally { lane.shutdown() }
        }
    }

    @Test fun agedBackgroundAccountCannotStarveBehindRepeatedManualWork() = runBlocking {
        withTimeout(8_000L) {
            val clock = AtomicLong(1L)
            val lane = MailSyncCoordinator(Dispatchers.Default, maxAccounts = 1, clockNanos = clock::get)
            try {
                lane.replaceRoster(1, listOf(a, b, c))
                val op = lane.operation<Int>(Kind.HEAD)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val agedStarted = CompletableDeferred<Unit>()
                val agedRelease = CompletableDeferred<Unit>()
                val manualStarted = CompletableDeferred<Unit>()
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(op, head(a, timeout = 300_000L)) {
                        started.complete(Unit); release.await(); 1
                    }
                }
                started.await()
                val aged = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(op, head(b, priority = Priority.BACKGROUND, timeout = 300_000L)) {
                        agedStarted.complete(Unit); agedRelease.await(); 2
                    }
                }
                clock.addAndGet(61_000_000_000L)
                val manual = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(op, head(c, priority = Priority.MANUAL, timeout = 300_000L)) {
                        manualStarted.complete(Unit); 3
                    }
                }
                release.complete(Unit)
                assertEquals(1, successful(first.await()))
                agedStarted.await()
                assertFalse(manualStarted.isCompleted)
                agedRelease.complete(Unit)
                assertEquals(2, successful(aged.await()))
                assertEquals(3, successful(manual.await()))
            } finally { lane.shutdown() }
        }
    }

    @Test fun queuedScopeCancellationDropsOnlyObsoleteWaitersAndExactParametersMatter() = runBlocking {
        withTimeout(8_000L) {
            val lane = MailSyncCoordinator(Dispatchers.Default, maxAccounts = 1)
            try {
                lane.replaceRoster(1, listOf(a))
                val head = lane.operation<Int>(Kind.HEAD)
                val count = lane.operation<Int>(Kind.COUNT)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val hold = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a)) { started.complete(Unit); release.await(); 1 }
                }
                started.await()
                val old = lane.newScope()
                val keep = lane.newScope()
                val abandoned = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(count, count(a).copy(scope = old)) { 7 }
                }
                val shared = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(count, count(a).copy(scope = keep)) { error("not deduplicated") }
                }
                val differentZone = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(count, count(a, zone = "America/New_York")) { 8 }
                }
                val obsolete = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(count, count(a, days = 30).copy(scope = old)) { error("obsolete work started") }
                }
                assertEquals(3, lane.busy.value.items.count { !it.running })
                lane.cancelScope(old)
                assertEquals(Outcome.Cancelled(CancelReason.VIEW_SCOPE), abandoned.await())
                assertEquals(Outcome.Cancelled(CancelReason.VIEW_SCOPE), obsolete.await())
                assertEquals(2, lane.busy.value.items.count { !it.running })
                assertEquals(Outcome.Rejected(RejectReason.INVALID_SCOPE),
                    lane.submit(count, count(a).copy(scope = old)) { error("closed scope reused") })
                release.complete(Unit)
                assertEquals(1, successful(hold.await()))
                assertEquals(7, successful(shared.await()))
                assertEquals(8, successful(differentZone.await()))
            } finally { lane.shutdown() }
        }
    }

    @Test fun changedAccountRetainsBlockingLaneUntilUnwindAndRejectsStaleRoster() = runBlocking {
        withTimeout(8_000L) {
            val lane = MailSyncCoordinator(Dispatchers.IO)
            val blocking = CountDownLatch(1)
            try {
                lane.replaceRoster(1, listOf(a, b))
                val head = lane.operation<String>(Kind.HEAD)
                val oldStarted = CompletableDeferred<Unit>()
                val invalidAtExit = CompletableDeferred<Boolean>()
                val newerStarted = CompletableDeferred<Unit>()
                val old = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a)) { lease ->
                        oldStarted.complete(Unit)
                        check(blocking.await(6, TimeUnit.SECONDS))
                        invalidAtExit.complete(!lease.isCurrent())
                        "stale"
                    }
                }
                oldStarted.await()
                val replacement = a.copy(revision = "configuration-a-new")
                assertTrue(lane.replaceRoster(2, listOf(replacement, b)))
                assertEquals(Outcome.Cancelled(CancelReason.ACCOUNT_CHANGED), old.await())
                assertFalse(lane.replaceRoster(1, listOf(a, b)))
                assertEquals(Outcome.Rejected(RejectReason.INACTIVE_ACCOUNT),
                    lane.submit(head, head(a)) { error("old revision admitted") })
                val new = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(replacement)) { newerStarted.complete(Unit); "new" }
                }
                assertFalse(newerStarted.isCompleted)
                assertTrue(lane.busy.value.items.any { it.identity == a && it.running && it.draining })
                assertEquals("other", successful(lane.submit(head, head(b)) { "other" }))
                assertFalse(newerStarted.isCompleted)
                blocking.countDown()
                assertTrue(invalidAtExit.await())
                newerStarted.await()
                assertEquals("new", successful(new.await()))
                assertTrue(lane.retire(replacement, 3))
                assertFalse(lane.retire(replacement, 4))
                assertEquals(Outcome.Rejected(RejectReason.INACTIVE_ACCOUNT),
                    lane.submit(head, head(replacement)) { error("retired account admitted") })
            } finally { blocking.countDown(); lane.shutdown() }
        }
    }

    @Test fun timeoutIsReportedButNonCooperativeWorkerStillOwnsItsSlot() = runBlocking {
        withTimeout(8_000L) {
            val clock = AtomicLong()
            val timer = CompletableDeferred<Unit>()
            val lane = MailSyncCoordinator(Dispatchers.IO, maxAccounts = 1,
                clockNanos = { clock.get() }, sleep = { millis ->
                    if (millis == 10L) timer.await() else CompletableDeferred<Unit>().await()
                })
            val blocking = CountDownLatch(1)
            try {
                lane.replaceRoster(1, listOf(a, b))
                val head = lane.operation<Int>(Kind.HEAD)
                val started = CompletableDeferred<Unit>()
                val nextStarted = CompletableDeferred<Unit>()
                val lateInvalid = CompletableDeferred<Boolean>()
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a, timeout = 10L)) { lease ->
                        started.complete(Unit)
                        check(blocking.await(6, TimeUnit.SECONDS))
                        lateInvalid.complete(!lease.isCurrent())
                        1
                    }
                }
                started.await()
                val next = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(b)) { nextStarted.complete(Unit); 2 }
                }
                clock.set(10_000_000L)
                timer.complete(Unit)
                assertEquals(Outcome.TimedOut, first.await())
                assertFalse(nextStarted.isCompleted)
                assertTrue(lane.busy.value.items.any { it.identity == a && it.draining })
                blocking.countDown()
                assertTrue(lateInvalid.await())
                nextStarted.await()
                assertEquals(2, successful(next.await()))
            } finally { blocking.countDown(); lane.shutdown() }
        }
    }

    @Test fun rejectionFailureAndCallerCancellationNeverSilentlyBecomeSuccess() = runBlocking {
        withTimeout(8_000L) {
            val lane = MailSyncCoordinator(Dispatchers.Default, maxAccounts = 1, maxQueued = 1, maxWaiters = 2)
            try {
                lane.replaceRoster(1, listOf(a, b, c))
                val head = lane.operation<Int>(Kind.HEAD)
                val starts = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a)) { starts.complete(Unit); release.await(); 1 }
                }
                starts.await()
                val shared = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a)) { error("duplicate") }
                }
                assertEquals(Outcome.Rejected(RejectReason.WAITER_LIMIT),
                    lane.submit(head, head(a)) { error("waiter limit ignored") })
                val background = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(b, priority = Priority.BACKGROUND)) { error("evicted work ran") }
                }
                assertEquals(Outcome.Rejected(RejectReason.QUEUE_FULL),
                    lane.submit(head, head(c, priority = Priority.BACKGROUND)) { error("queue limit ignored") })
                val urgent = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(c, priority = Priority.MANUAL)) { throw IllegalStateException("synthetic") }
                }
                assertEquals(Outcome.Rejected(RejectReason.QUEUE_FULL), background.await())
                release.complete(Unit)
                assertEquals(1, successful(first.await()))
                assertEquals(1, successful(shared.await()))
                assertTrue(urgent.await() is Outcome.Failed)
                assertEquals(4, successful(lane.submit(head, head(b)) { 4 }))
            } finally { lane.shutdown() }
        }
    }

    @Test fun cancelledCallerDetachesQueuedWorkButActiveWorkCanBeRejoined() = runBlocking {
        withTimeout(8_000L) {
            val lane = MailSyncCoordinator(Dispatchers.Default, maxAccounts = 1)
            try {
                lane.replaceRoster(1, listOf(a, b))
                val head = lane.operation<Int>(Kind.HEAD)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val caller = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a)) { started.complete(Unit); release.await(); 1 }
                }
                started.await()
                val queued = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(b)) { error("abandoned queued request ran") }
                }
                queued.cancelAndJoin()
                assertTrue(lane.busy.value.items.none { it.identity == b })
                caller.cancelAndJoin()
                assertTrue(lane.busy.value.items.any { it.identity == a && it.running })
                val rejoined = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a)) { error("active work was duplicated") }
                }
                release.complete(Unit)
                assertEquals(1, successful(rejoined.await()))
            } finally { lane.shutdown() }
        }
    }

    @Test fun parentCancellationResolvesQueueWithoutWaitingForBlockingWorker() = runBlocking {
        withTimeout(8_000L) {
            val parent = Job()
            val lane = MailSyncCoordinator(Dispatchers.IO, maxAccounts = 1, parent = parent)
            val blocking = CountDownLatch(1)
            try {
                lane.replaceRoster(1, listOf(a, b))
                val head = lane.operation<Int>(Kind.HEAD)
                val started = CompletableDeferred<Unit>()
                val active = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(a)) {
                        started.complete(Unit)
                        check(blocking.await(6, TimeUnit.SECONDS))
                        1
                    }
                }
                started.await()
                val queued = async(start = CoroutineStart.UNDISPATCHED) {
                    lane.submit(head, head(b)) { error("cancelled parent let queued work start") }
                }
                parent.cancel()
                assertEquals(Outcome.Cancelled(CancelReason.COORDINATOR_CLOSED), active.await())
                assertEquals(Outcome.Cancelled(CancelReason.COORDINATOR_CLOSED), queued.await())
                assertTrue(lane.busy.value.items.any { it.identity == a && it.draining })
                blocking.countDown()
                parent.join()
            } finally { blocking.countDown(); lane.shutdown(); parent.cancel() }
        }
    }

}
