package com.shomer.email.mail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Process-owned admission for ordinary mailbox sync. No Activity, database, credential or
 * transport dependency. Work must use the supplied exact account snapshot, perform all I/O
 * inside [submit], and recheck [Lease.ensureCurrent] plus its own account/mailbox write fence
 * immediately before publishing anything. Never capture an Activity in a work closure.
 *
 * A timeout/cancellation stops accepting the result immediately, not the underlying socket.
 * The reserved account/global slot stays occupied until the worker actually completes.
 */
internal class MailSyncCoordinator(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxAccounts: Int = 2,
    private val maxQueued: Int = 64,
    private val maxWaiters: Int = 64,
    private val clockNanos: () -> Long = System::nanoTime,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    parent: Job? = null
) {
    init {
        require(maxAccounts in 1..2 && maxQueued in 1..256 && maxWaiters in 1..256)
    }

    companion object {
        val application: MailSyncCoordinator by lazy { MailSyncCoordinator() }
    }

    data class Identity(val accountId: String, val revision: String) {
        init { require(accountId.isNotBlank() && accountId.length <= 128 &&
            revision.isNotBlank() && revision.length <= 128) }
        // Token is opaque local configuration identity, not an address or password.
        override fun toString() = "MailSyncIdentity"
    }

    enum class Kind { COUNT, HEAD, OLDER, BODY, PREFETCH, NOTICE }
    enum class Priority { BACKGROUND, VISIBLE, MANUAL }

    sealed interface Parameters {
        data object None : Parameters
        data class Count(val cutoffMillis: Long?, val periodDays: Int = 0, val zoneId: String = "") : Parameters {
            init { require(periodDays >= 0 && zoneId.length <= 128 &&
                (cutoffMillis == null || (periodDays > 0 && zoneId.isNotBlank()))) }
        }
        data class Head(val limit: Int, val knownValidity: Long = 0, val knownNewest: Long = 0,
            val cutoffMillis: Long? = null, val periodDays: Int = 0, val zoneId: String = "") : Parameters {
            init { require(limit in 1..600 && knownValidity >= 0 && knownNewest >= 0 &&
                periodDays >= 0 && zoneId.length <= 128 &&
                (cutoffMillis == null || (periodDays > 0 && zoneId.isNotBlank()))) }
        }
        data class Older(val validity: Long, val beforeUid: Long, val limit: Int) : Parameters {
            init { require(validity > 0 && beforeUid > 0 && limit in 1..600) }
        }
        data class Body(val validity: Long, val uid: Long) : Parameters {
            init { require(validity > 0 && uid > 0) }
        }
        class Notice(val validity: Long?, val through: Long?, previewUids: List<Long>,
            val preview: Boolean, val hint: Long? = null) : Parameters {
            val previewUids: List<Long> = java.util.Collections.unmodifiableList(previewUids.toList())
            init { require((validity == null) == (through == null) &&
                (validity == null || validity > 0L) && (through == null || through >= 0L) &&
                this.previewUids.size <= 128 && this.previewUids.all { it > 0L }) }
            override fun equals(other: Any?) = other is Notice && validity == other.validity &&
                through == other.through && previewUids == other.previewUids && preview == other.preview && hint == other.hint
            override fun hashCode() = listOf(validity, through, previewUids, preview, hint).hashCode()
            override fun toString() = "Notice(previews=${previewUids.size})"
        }
        /** Snapshot a possibly mutable caller collection before it can become an admission key. */
        class Prefetch(val validity: Long, uids: List<Long>) : Parameters {
            val uids: List<Long> = java.util.Collections.unmodifiableList(uids.toList())
            init { require(validity > 0 && this.uids.size in 1..100 && this.uids.all { it > 0 } &&
                this.uids.distinct().size == this.uids.size) }
            override fun equals(other: Any?) = other is Prefetch && validity == other.validity && uids == other.uids
            override fun hashCode() = 31 * validity.hashCode() + uids.hashCode()
            override fun toString() = "Prefetch(${uids.size})"
        }
    }

    class ViewScope internal constructor(internal val owner: MailSyncCoordinator) {
        internal var closed = false // coordinator lock only
    }

    data class Request(
        val identity: Identity,
        val folder: String,
        val parameters: Parameters,
        val priority: Priority = Priority.VISIBLE,
        val scope: ViewScope? = null,
        val forceFresh: Boolean = false,
        val timeoutMillis: Long = 60_000L
    ) {
        init { require(folder.isNotBlank() && folder.length <= 1024 && timeoutMillis in 1..300_000L) }
        override fun toString() = "MailSyncRequest(priority=$priority, forceFresh=$forceFresh)"
    }

    enum class CancelReason { VIEW_SCOPE, ACCOUNT_CHANGED, COORDINATOR_CLOSED, WORKER_CANCELLED }
    enum class RejectReason { QUEUE_FULL, WAITER_LIMIT, INACTIVE_ACCOUNT, INVALID_SCOPE, CLOSED, WRONG_OPERATION }

    sealed interface Outcome<out T> {
        data class Success<T>(val value: T) : Outcome<T> {
            override fun toString() = "MailSyncSuccess"
        }
        /** Transport exception is available for classification, never rendered/logged here. */
        class Failed(val cause: Throwable) : Outcome<Nothing> {
            override fun toString() = "MailSyncFailed"
        }
        data class Cancelled(val reason: CancelReason) : Outcome<Nothing>
        data class Rejected(val reason: RejectReason) : Outcome<Nothing>
        data object TimedOut : Outcome<Nothing>
    }

    data class Busy(
        val identity: Identity,
        val folder: String,
        val kind: Kind,
        val parameters: Parameters,
        val running: Boolean,
        val priority: Priority,
        /** True if the outcome was aborted but the actual I/O still owns its slot. */
        val draining: Boolean
    ) {
        override fun toString() = "MailSyncBusy(kind=$kind, running=$running, priority=$priority, draining=$draining)"
    }

    data class BusySnapshot(val sequence: Long, val items: List<Busy>)

    class Lease internal constructor(
        private val owner: MailSyncCoordinator,
        private val task: BaseTask
    ) {
        val identity: Identity get() = task.key.identity
        val folder: String get() = task.key.folder
        fun isCurrent(): Boolean = owner.leaseCurrent(task)
        /** Check immediately before side effects, in addition to the exact DB/account fence. */
        fun ensureCurrent() {
            if (!isCurrent()) throw CancellationException("Mailbox sync is no longer current")
        }
    }

    internal data class ExactKey(val identity: Identity, val folder: String,
        val parameters: Parameters, val timeoutMillis: Long)

    /**
     * One stable handle per *typed* operation/result contract, created once by the shared
     * account/inbox adapter. Different handles intentionally do not deduplicate each other.
     * Its typed registry avoids casts when joining a running request.
     */
    class Operation<T> internal constructor(internal val owner: MailSyncCoordinator, val kind: Kind) {
        internal val tasks = HashMap<ExactKey, MutableList<Task<T>>>()
    }

    fun <T> operation(kind: Kind): Operation<T> = Operation(this, kind)
    fun newScope(): ViewScope = ViewScope(this)

    private enum class State { QUEUED, RUNNING, DONE }

    internal abstract class BaseTask(
        val key: ExactKey,
        val kind: Kind,
        val sequence: Long,
        initialPriority: Priority
    ) {
        private var status = State.QUEUED
        internal val queued get() = status == State.QUEUED
        internal val running get() = status == State.RUNNING
        internal fun reserve() { check(queued); status = State.RUNNING }
        internal fun done() { status = State.DONE }
        var priority = initialPriority
        var queuedNanos: Long = 0L
        var startedNanos: Long = 0L
        var worker: Job? = null
        var watchdog: Job? = null
        abstract val terminal: Boolean
        abstract val waiterCount: Int
        abstract fun removeFromRegistry()
        abstract fun abort(outcome: Outcome<Nothing>, effects: Effects)
        abstract fun cancelWaiters(scope: ViewScope, effects: Effects)
        abstract suspend fun execute(owner: MailSyncCoordinator, lease: Lease)
        fun busy() = Busy(key.identity, key.folder, kind, key.parameters, running, priority, running && terminal)
    }

    internal data class Waiter<T>(val scope: ViewScope?, val priority: Priority,
        val outcome: CompletableDeferred<Outcome<T>> = CompletableDeferred())

    internal class Task<T>(
        private val operation: Operation<T>,
        key: ExactKey,
        sequence: Long,
        priority: Priority,
        private val work: suspend (Lease) -> T
    ) : BaseTask(key, operation.kind, sequence, priority) {
        private var result: Outcome<T>? = null
        private val waiters = mutableListOf<Waiter<T>>()
        override val terminal get() = result != null
        override val waiterCount get() = waiters.size

        fun add(waiter: Waiter<T>) {
            check(!terminal)
            waiters.add(waiter)
            if (waiter.priority > priority) priority = waiter.priority
        }

        fun detach(waiter: Waiter<T>) {
            waiters.remove(waiter)
            reprioritize()
        }

        private fun reprioritize() {
            if (queued) priority = waiters.maxOfOrNull { it.priority } ?: Priority.BACKGROUND
        }

        override fun cancelWaiters(scope: ViewScope, effects: Effects) {
            val removed = waiters.filter { it.scope === scope }
            waiters.removeAll(removed.toSet())
            removed.forEach { waiter ->
                effects.after { waiter.outcome.complete(Outcome.Cancelled(CancelReason.VIEW_SCOPE)) }
            }
            reprioritize()
        }

        fun finish(outcome: Outcome<T>, effects: Effects) {
            if (terminal) return
            result = outcome
            val ready = waiters.toList()
            waiters.clear()
            ready.forEach { waiter -> effects.after { waiter.outcome.complete(outcome) } }
        }

        override fun abort(outcome: Outcome<Nothing>, effects: Effects) = finish(outcome, effects)

        override fun removeFromRegistry() {
            val list = operation.tasks[key] ?: return
            list.remove(this)
            if (list.isEmpty()) operation.tasks.remove(key)
        }

        override suspend fun execute(owner: MailSyncCoordinator, lease: Lease) {
            val outcome = try {
                lease.ensureCurrent()
                val value = work(lease)
                lease.ensureCurrent()
                Outcome.Success(value)
            } catch (_: CancellationException) {
                Outcome.Cancelled(CancelReason.WORKER_CANCELLED)
            } catch (e: Exception) {
                Outcome.Failed(e)
            }
            owner.complete(this, outcome)
        }
    }

    /** Effects (including any waiter resume or StateFlow collector) always run outside admission lock. */
    internal class Effects {
        private val actions = mutableListOf<() -> Unit>()
        var snapshot: BusySnapshot? = null
        fun after(action: () -> Unit) { actions.add(action) }
        fun flush(owner: MailSyncCoordinator) {
            snapshot?.let { fresh -> owner.mutableBusy.update { old ->
                if (fresh.sequence > old.sequence) fresh else old
            } }
            actions.forEach { it() }
        }
    }

    private val lock = Any()
    private val supervisor = SupervisorJob(parent)
    private val workers = CoroutineScope(supervisor + dispatcher)
    private val accounts = HashMap<String, Identity>()
    private var rosterVersion = -1L
    private val waiting = mutableListOf<BaseTask>()
    /** Indexed by account ID, NOT folder or revision; obsolete I/O must unwind first. */
    private val running = LinkedHashMap<String, BaseTask>()
    private var nextSequence = 0L
    private var nextBusySequence = 0L
    private var closed = false
    private val mutableBusy = MutableStateFlow(BusySnapshot(0L, emptyList()))
    val busy: StateFlow<BusySnapshot> = mutableBusy.asStateFlow()

    init {
        // Parent cancellation must resolve queued waiters even if another child
        // is a blocking socket that prevents supervisor completion.
        workers.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { shutdown() }
        }
    }

    private fun <T> change(block: (Effects) -> T): T {
        val effects = Effects()
        val result = synchronized(lock) {
            val value = block(effects)
            effects.snapshot = BusySnapshot(++nextBusySequence, (running.values + waiting)
                .map { it.busy() })
            value
        }
        effects.flush(this)
        return result
    }

    /** Install only authoritative, ordered roster snapshots. A late UI snapshot cannot resurrect an ID. */
    fun replaceRoster(version: Long, identities: Collection<Identity>): Boolean {
        require(version >= 0L)
        val next = identities.associateBy { it.accountId }
        require(next.size == identities.size)
        return change { e ->
            if (closed || version < rosterVersion) return@change false
            if (version == rosterVersion) return@change next == accounts
            rosterVersion = version
            accounts.clear()
            accounts.putAll(next)
            invalidateStaleLocked(e)
            pumpLocked(e)
            true
        }
    }

    /** Explicit exact retirement; the caller must supply the next authoritative roster epoch. */
    fun retire(identity: Identity, version: Long): Boolean = change { e ->
        if (closed || version <= rosterVersion || accounts[identity.accountId] != identity)
            return@change false
        rosterVersion = version
        accounts.remove(identity.accountId)
        invalidateStaleLocked(e)
        pumpLocked(e)
        true
    }

    /** A departed view loses queued obligations and waiters, never useful running I/O. */
    fun cancelScope(scope: ViewScope) {
        if (scope.owner !== this) return
        change { e ->
            if (scope.closed) return@change
            scope.closed = true
            (waiting + running.values).forEach { task ->
                task.cancelWaiters(scope, e)
                if (task.queued && task.waiterCount == 0) discardQueuedLocked(task,
                    Outcome.Cancelled(CancelReason.VIEW_SCOPE), e)
            }
            pumpLocked(e)
        }
    }

    private fun compatible(kind: Kind, p: Parameters): Boolean = when (p) {
        Parameters.None -> true
        is Parameters.Count -> kind == Kind.COUNT
        is Parameters.Head -> kind == Kind.HEAD
        is Parameters.Older -> kind == Kind.OLDER
        is Parameters.Body -> kind == Kind.BODY
        is Parameters.Prefetch -> kind == Kind.PREFETCH
        is Parameters.Notice -> kind == Kind.NOTICE
    }

    private fun key(request: Request) = ExactKey(request.identity, request.folder,
        request.parameters, request.timeoutMillis)

    /**
     * Cancelling the caller's suspend wait detaches only that waiter. A queued operation
     * with no remaining interest is discarded; already-started work remains useful.
     */
    suspend fun <T> submit(operation: Operation<T>, request: Request,
        work: suspend (Lease) -> T): Outcome<T> {
        val waiter = Waiter<T>(request.scope, request.priority)
        var joined: Task<T>? = null
        val rejection = change { e ->
            val reason = when {
                closed || !supervisor.isActive -> RejectReason.CLOSED
                operation.owner !== this || !compatible(operation.kind, request.parameters) -> RejectReason.WRONG_OPERATION
                request.scope?.let { it.owner !== this || it.closed } == true -> RejectReason.INVALID_SCOPE
                accounts[request.identity.accountId] != request.identity -> RejectReason.INACTIVE_ACCOUNT
                else -> null
            }
            if (reason != null) return@change reason
            val exact = key(request)
            val matching = operation.tasks[exact].orEmpty()
            // A newer explicit refresh joins an existing not-yet-started successor,
            // not a request whose network observation may precede that refresh.
            val compatible = matching.firstOrNull { it.queued && !it.terminal }
                ?: if (!request.forceFresh) matching.firstOrNull { it.running && !it.terminal } else null
            if (compatible != null) {
                if (compatible.waiterCount >= maxWaiters) return@change RejectReason.WAITER_LIMIT
                compatible.add(waiter)
                joined = compatible
                pumpLocked(e)
                return@change null
            }

            // Give a newer visible/manual request a bounded opportunity over lower
            // priority queued work. Never preempt running sockets or equal priority work.
            val canStart = running.size < maxAccounts && request.identity.accountId !in running
            if (waiting.size >= maxQueued && !canStart) {
                val victim = waiting.filter { it.priority < request.priority }
                    .minWithOrNull(compareBy<BaseTask> { it.priority }.thenByDescending { it.sequence })
                    ?: return@change RejectReason.QUEUE_FULL
                discardQueuedLocked(victim, Outcome.Rejected(RejectReason.QUEUE_FULL), e)
            }
            val task = Task(operation, exact, ++nextSequence, request.priority, work)
            task.queuedNanos = clockNanos()
            task.add(waiter)
            operation.tasks.getOrPut(exact) { mutableListOf() }.add(task)
            waiting.add(task)
            joined = task
            pumpLocked(e)
            // A free slot could have been taken by higher priority existing work.
            if (waiting.size > maxQueued) {
                check(task.queued)
                discardQueuedLocked(task, Outcome.Rejected(RejectReason.QUEUE_FULL), e)
            }
            null
        }
        if (rejection != null) return Outcome.Rejected(rejection)
        val task = checkNotNull(joined)
        return try {
            waiter.outcome.await()
        } finally {
            change { e ->
                task.detach(waiter)
                if (task.queued && task.waiterCount == 0)
                    discardQueuedLocked(task, Outcome.Cancelled(CancelReason.WORKER_CANCELLED), e)
                pumpLocked(e)
            }
        }
    }

    private fun leaseCurrent(task: BaseTask): Boolean = synchronized(lock) {
        !closed && supervisor.isActive && task.running && !task.terminal &&
            task.worker?.isActive == true && running[task.key.identity.accountId] === task &&
            accounts[task.key.identity.accountId] == task.key.identity &&
            clockNanos() - task.startedNanos < task.key.timeoutMillis * 1_000_000L
    }

    private fun discardQueuedLocked(task: BaseTask, outcome: Outcome<Nothing>, e: Effects) {
        check(task.queued && waiting.remove(task))
        task.done()
        task.removeFromRegistry()
        task.abort(outcome, e)
    }

    private fun abortRunningLocked(task: BaseTask, outcome: Outcome<Nothing>, e: Effects) {
        if (task.terminal) return
        task.abort(outcome, e)
        task.worker?.let { worker -> e.after { worker.cancel() } }
        task.watchdog?.let { watchdog -> e.after { watchdog.cancel() } }
        // DO NOT release the slot: JavaMail can still be on a blocking I/O stack.
    }

    private fun invalidateStaleLocked(e: Effects) {
        val stale = Outcome.Cancelled(CancelReason.ACCOUNT_CHANGED)
        waiting.filter { accounts[it.key.identity.accountId] != it.key.identity }.forEach {
            discardQueuedLocked(it, stale, e)
        }
        running.values.filter { accounts[it.key.identity.accountId] != it.key.identity }.forEach {
            abortRunningLocked(it, stale, e)
        }
    }

    private fun pumpLocked(e: Effects) {
        if (closed || !supervisor.isActive) return
        while (running.size < maxAccounts) {
            val now = clockNanos()
            // A visible/body request wins promptly, but repeated foreground
            // work cannot indefinitely starve a due independent account.
            // Age only admission, never preempt an already-owned socket.
            fun effective(task: BaseTask): Int {
                val age = (now - task.queuedNanos).coerceAtLeast(0L)
                val bonus = (age / 30_000_000_000L).coerceAtMost(2L).toInt()
                return (task.priority.ordinal + bonus).coerceAtMost(Priority.MANUAL.ordinal)
            }
            val next = waiting.filter { it.key.identity.accountId !in running }
                .minWithOrNull(compareByDescending<BaseTask> { effective(it) }.thenBy { it.sequence })
                ?: return
            check(waiting.remove(next))
            next.reserve()
            next.startedNanos = clockNanos()
            running[next.key.identity.accountId] = next
            e.after { launchReserved(next) }
        }
    }

    private fun launchReserved(task: BaseTask) {
        val worker = workers.launch(start = CoroutineStart.LAZY) {
            task.execute(this@MailSyncCoordinator, Lease(this@MailSyncCoordinator, task))
        }
        // Completion fires even for a lazy job canceled before it begins; only it
        // releases the slot, after the blocking stack and all child work unwind.
        worker.invokeOnCompletion { cause -> workerFinished(task, cause) }
        val start = change { _ ->
            if (!task.running || task.terminal || closed) false
            else {
                task.worker = worker
                true
            }
        }
        if (!start) {
            worker.cancel()
            return
        }
        val timer = workers.launch(start = CoroutineStart.LAZY) {
            sleep(task.key.timeoutMillis)
            change { e ->
                if (task.running && !task.terminal) abortRunningLocked(task, Outcome.TimedOut, e)
            }
        }
        val startTimer = change { _ ->
            if (!task.running || task.terminal || closed) false
            else {
                task.watchdog = timer
                true
            }
        }
        if (startTimer) timer.start() else timer.cancel()
        worker.start()
    }

    private fun <T> complete(task: Task<T>, outcome: Outcome<T>) {
        change { e ->
            if (!task.running || task.terminal) return@change
            val resolved = when {
                closed -> Outcome.Cancelled(CancelReason.COORDINATOR_CLOSED)
                accounts[task.key.identity.accountId] != task.key.identity ->
                    Outcome.Cancelled(CancelReason.ACCOUNT_CHANGED)
                clockNanos() - task.startedNanos >= task.key.timeoutMillis * 1_000_000L -> Outcome.TimedOut
                else -> outcome
            }
            task.finish(resolved, e)
            task.watchdog?.let { timer -> e.after { timer.cancel() } }
        }
    }

    private fun workerFinished(task: BaseTask, cause: Throwable?) {
        change { e ->
            if (running[task.key.identity.accountId] !== task || !task.running) return@change
            if (!task.terminal) task.abort(when {
                closed || !supervisor.isActive -> Outcome.Cancelled(CancelReason.COORDINATOR_CLOSED)
                cause != null && cause !is CancellationException -> Outcome.Failed(cause)
                else -> Outcome.Cancelled(CancelReason.WORKER_CANCELLED)
            }, e)
            task.watchdog?.let { timer -> e.after { timer.cancel() } }
            running.remove(task.key.identity.accountId)
            task.removeFromRegistry()
            task.done()
            pumpLocked(e)
        }
    }

    /** Explicit process/test shutdown. Running network calls remain accounted for until they return. */
    fun shutdown() {
        change { e ->
            if (closed) return@change
            closed = true
            accounts.clear()
            waiting.toList().forEach { discardQueuedLocked(it,
                Outcome.Cancelled(CancelReason.COORDINATOR_CLOSED), e) }
            running.values.toList().forEach { abortRunningLocked(it,
                Outcome.Cancelled(CancelReason.COORDINATOR_CLOSED), e) }
            e.after { supervisor.cancel() }
        }
    }
}
