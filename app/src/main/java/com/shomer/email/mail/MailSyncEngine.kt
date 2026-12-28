package com.shomer.email.mail

import android.content.Context
import android.os.SystemClock
import com.shomer.email.Settings
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.db.MetadataHeadCheckpoint
import com.shomer.email.db.MetadataHeadScope
import com.shomer.email.db.UnreadSummaryScope
import com.shomer.email.db.UnreadSummaryView
import com.shomer.email.security.AccountDirectory
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/** Process-owned data/transport boundary; screens never acquire database or
 * credential-store monitors. The coordinator owns socket work and its lifetime,
 * not the Activity that awaits it. */
internal class MailSyncEngine(
    private val context: Context,
    private val coordinator: MailSyncCoordinator = MailSyncCoordinator(),
    private val transport: Transport = RealTransport,
    private val wallNow: () -> Long = System::currentTimeMillis,
    private val elapsedNow: () -> Long = SystemClock::elapsedRealtime
) {
    interface Transport {
        fun overview(account: MailAccount, cutoff: Long?, zone: TimeZone, pageSize: Int): ImapService.InboxOverview
        fun unread(account: MailAccount, cutoff: Long?, zone: TimeZone): ImapService.InboxUnreadTotal
        fun page(account: MailAccount, folder: String, before: Long?, size: Int, validity: Long?): ImapService.Page
        fun body(account: MailAccount, folder: String, validity: Long, uid: Long): ImapService.FullMessage?
        fun bodies(account: MailAccount, folder: String, validity: Long, uids: List<Long>,
                   shouldContinue: () -> Boolean, onBody: (ImapService.FullMessage) -> Unit) {
            for (uid in uids) {
                if (!shouldContinue()) break
                body(account, folder, validity, uid)?.takeIf { shouldContinue() }?.let(onBody)
            }
        }
    }

    private object RealTransport : Transport {
        override fun overview(account: MailAccount, cutoff: Long?, zone: TimeZone, pageSize: Int) =
            ImapService(account, "INBOX").inboxOverview(cutoff, zone, pageSize)
        override fun unread(account: MailAccount, cutoff: Long?, zone: TimeZone) =
            ImapService(account, "INBOX").inboxUnreadTotal(cutoff, zone)
        override fun page(account: MailAccount, folder: String, before: Long?, size: Int, validity: Long?) =
            ImapService(account, folder, validity).fetchPage(before, size)
        override fun body(account: MailAccount, folder: String, validity: Long, uid: Long) =
            ImapService(account, folder, validity).fetchMessage(uid, markSeen = false)
        override fun bodies(account: MailAccount, folder: String, validity: Long, uids: List<Long>,
                            shouldContinue: () -> Boolean, onBody: (ImapService.FullMessage) -> Unit) =
            ImapService(account, folder, validity).fetchBodies(uids, shouldContinue, onBody)
    }

    data class CountPeriod(val days: Int, val cutoff: Long?, val zoneId: String, val pageSize: Int)
    data class AccountRow(val account: AccountDirectory.Summary, val scope: UnreadSummaryScope,
                          val summary: UnreadSummaryView, val head: MetadataHeadCheckpoint?, val checking: Boolean = false,
                          val failed: Boolean = false) {
        val count: Int? get() = summary.displayCount
        fun fresh(now: Long): Boolean = coherentFresh(summary, head, now)
        // An evicted window is visibly stale, but must not cause an endless
        // background refresh storm when the global cache cannot hold all heads.
        fun recentlyVerified(now: Long): Boolean = verifiedTogether(summary, head, now) ||
            pendingHeadTime(summary, head)?.let { !AutoRefreshCadence.due(it, now, COUNT_FRESH_MS) } == true
    }
    data class AccountsSnapshot(val rosterRevision: Long, val period: CountPeriod, val rows: List<AccountRow>)
    data class HeadResult(val uidValidity: Long, val nextBeforeUid: Long?, val totalCount: Int,
                          val fetchedPage: ImapService.Page?, val verifiedAt: Long)
    private data class Retry(val nextAt: Long, val failures: Int)

    private val directory = AccountDirectory.get(context)
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Mutex()
    private val state = MutableStateFlow<AccountsSnapshot?>(null)
    val accounts: StateFlow<AccountsSnapshot?> = state
    data class HeadUpdate(val entry: AccountDirectory.Entry, val folder: String, val page: ImapService.Page)
    private val headEvents = MutableSharedFlow<HeadUpdate>(extraBufferCapacity = 8)
    val headUpdates = headEvents.asSharedFlow()
    private val retry = ConcurrentHashMap<UnreadSummaryScope, Retry>()
    private val scheduledCounts = ConcurrentHashMap<UnreadSummaryScope, Int>()
    private val scheduledFolders = ConcurrentHashMap<MetadataHeadScope, Long>()
    private val folderRetry = ConcurrentHashMap<MetadataHeadScope, Long>()
    private val headOp = coordinator.operation<HeadResult>(MailSyncCoordinator.Kind.HEAD)
    private val olderOp = coordinator.operation<ImapService.Page>(MailSyncCoordinator.Kind.OLDER)
    private val bodyOp = coordinator.operation<MailDb.CachedMessage?>(MailSyncCoordinator.Kind.BODY)
    private val prefetchOp = coordinator.operation<Unit>(MailSyncCoordinator.Kind.PREFETCH)
    private val noticeOp = coordinator.operation<Boolean>(MailSyncCoordinator.Kind.NOTICE)

    init {
        // Resolve the DB on IO; shared events carry IDs only, not mail data.
        applicationScope.launch {
            MailDb.get(context).unreadSummaryChanges.collect { id -> updateOne(id) }
        }
        applicationScope.launch {
            AccountStore.revisions.collect {
                // Do not trigger a network sweep merely because settings changed.
                // Drop the old roster view; a visible screen will request exact current rows.
                stateLock.withLock {
                    if (state.value?.rosterRevision != AccountStore.revision()) state.value = null
                }
                runCatching { loadRoster() }
            }
        }
    }

    private fun identity(entry: AccountDirectory.Entry) =
        MailSyncCoordinator.Identity(entry.account.id, entry.revision)

    suspend fun loadRoster(): AccountDirectory.Roster {
        repeat(4) {
            val roster = directory.load()
            // An overlapping account edit may publish a newer roster before
            // this caller reaches the coordinator. Retry only that stale snapshot.
            if (coordinator.replaceRoster(roster.storeRevision, roster.entries.map(::identity)) &&
                directory.current()?.storeRevision == roster.storeRevision) return roster
        }
        throw ImapService.MailboxChanged()
    }

    fun cachedRoster(): AccountDirectory.Roster? = directory.current()
    fun isFresh(row: AccountRow): Boolean = row.fresh(wallNow())
    fun isCurrent(entry: AccountDirectory.Entry): Boolean = directory.current()?.entry(entry.account.id)?.let {
        it.revision == entry.revision && it.mailboxRevision == entry.mailboxRevision
    } == true

    private fun period(): CountPeriod {
        val days = Settings.unreadCountDays(context)
        val zone = TimeZone.getDefault()
        return CountPeriod(days, UnreadCountPeriod.cutoff(days, wallNow(), zone), zone.id,
            Settings.pageSize(context).coerceIn(1, UidPaging.MAX_PAGE_SIZE))
    }

    private fun scope(entry: AccountDirectory.Entry, period: CountPeriod) =
        UnreadSummaryScope(entry.account.id, period.days, period.cutoff, period.zoneId,
            entry.revision, entry.mailboxRevision)

    private fun headScope(entry: AccountDirectory.Entry, size: Int) =
        MetadataHeadScope(entry.account.id, entry.revision, entry.mailboxRevision, "INBOX", size)

    /** Read-only UI cache. Reject a roster/settings/date-scope mismatch cheaply. */
    fun cachedAccounts(): AccountsSnapshot? = state.value?.takeIf {
        it.rosterRevision == AccountStore.revision() && it.period == period()
    }

    /** A mailbox opened directly (e.g. from a notice) does not require the Accounts
     * screen to have populated the process snapshot before showing its cached count. */
    internal fun cachedInboxRow(entry: AccountDirectory.Entry): AccountRow = withCache(entry) { db ->
        val requested = period()
        val key = scope(entry, requested)
        AccountRow(entry.summary, key, db.readUnreadSummary(key), db.readMetadataHead(headScope(entry, requested.pageSize)))
    }

    suspend fun loadAccounts(): AccountsSnapshot = withContext(Dispatchers.IO) {
        val currentPeriod = period()
        val roster = loadRoster()
        val db = MailDb.get(context)
        stateLock.withLock {
            val rows = roster.entries.map { entry ->
                AccountRemoval.withRosterRevision(roster.storeRevision) {
                    val key = scope(entry, currentPeriod)
                    check(db.ensureMailboxCacheScope(entry.account.id, entry.mailboxRevision))
                    AccountRow(entry.summary, key, db.readUnreadSummary(key),
                        db.readMetadataHead(headScope(entry, currentPeriod.pageSize)),
                        checking = scheduledCounts.containsKey(key), failed = retry[key]?.failures?.let { it > 0 } == true)
                } ?: throw ImapService.MailboxChanged()
            }
            val snapshot = AccountsSnapshot(roster.storeRevision, currentPeriod, rows)
            if (snapshot.rosterRevision != AccountStore.revision() || snapshot.period != period())
                throw ImapService.MailboxChanged()
            val active = rows.map { it.scope }.toSet()
            retry.keys.removeAll { it !in active }
            state.value = snapshot
            snapshot
        }
    }

    /** Commit under the short exact account/route ownership fence; no socket work inside. */
    private data class Guarded<T>(val value: T)
    private fun <T> withCache(entry: AccountDirectory.Entry, action: (MailDb) -> T): T {
        val result = AccountRemoval.withCurrentVersionedAccount(context, entry) {
            val db = MailDb.get(context)
            check(db.ensureMailboxCacheScope(entry.account.id, entry.mailboxRevision)) { "Mailbox cache scope changed" }
            Guarded(action(db))
        } ?: throw ImapService.MailboxChanged()
        return result.value
    }

    /** Cache navigation uses the already validated immutable directory, not a
     * new Keystore open on every row or reader visit. The revision is checked
     * under the same short account gate before reading/initial binding.
     * Network commits still use the stronger exact versioned-store guard. */
    private fun <T> readCache(entry: AccountDirectory.Entry, action: (MailDb) -> T): T {
        val roster = directory.current()?.takeIf { isCurrent(entry) } ?: throw ImapService.MailboxChanged()
        val result = AccountRemoval.withRosterRevision(roster.storeRevision) {
            if (!isCurrent(entry)) throw ImapService.MailboxChanged()
            val db = MailDb.get(context)
            check(db.ensureMailboxCacheScope(entry.account.id, entry.mailboxRevision)) { "Mailbox cache scope changed" }
            Guarded(action(db))
        } ?: throw ImapService.MailboxChanged()
        return result.value
    }

    /** Only a changed row is read and replaced; never decrypt all accounts for each result. */
    private suspend fun updateOne(id: String) = withContext(Dispatchers.IO) {
        stateLock.withLock {
            val old = state.value ?: return@withLock
            if (old.rosterRevision != AccountStore.revision() || old.period != period()) return@withLock
            val row = old.rows.firstOrNull { it.account.id == id } ?: return@withLock
            val view = runCatching {
                AccountRemoval.withRosterRevision(old.rosterRevision) {
                    val db = MailDb.get(context)
                    db.readUnreadSummary(row.scope) to db.readMetadataHead(MetadataHeadScope(
                        row.scope.accountId, row.scope.configurationRevision, row.scope.mailboxRevision,
                        "INBOX", old.period.pageSize))
                }
            }.getOrNull() ?: return@withLock
            if (old.rosterRevision != AccountStore.revision() || old.period != period()) return@withLock
            state.value = old.copy(rows = old.rows.map {
                if (it.account.id != id) it else it.copy(summary = view.first, head = view.second,
                    checking = scheduledCounts.containsKey(row.scope),
                    failed = retry[row.scope]?.failures?.let { n -> n > 0 } == true)
            })
        }
    }

    /** Account screen admissions are independent. Manual bypasses freshness/backoff.
     * Run in application scope so Back never cancels an already useful count. */
    fun requestCounts(snapshot: AccountsSnapshot, manualAccount: String? = null, focusedId: String? = null,
                      scheduledInterval: Long? = null): List<Job> {
        if (snapshot.rosterRevision != AccountStore.revision() || snapshot.period != period()) return emptyList()
        val jobs = mutableListOf<Job>()
        fun due(row: AccountRow): Boolean = if (scheduledInterval == null) !row.recentlyVerified(wallNow())
            else scheduledDue(row, scheduledInterval)
        val rows = snapshot.rows.sortedBy { if (it.account.id == focusedId) 0 else 1 }
        for (row in rows) {
            if (manualAccount != null && row.account.id != manualAccount) continue
            val manual = manualAccount != null
            if (!manual && (!due(row) || retry[row.scope]?.nextAt?.let { elapsedNow() < it } == true)) continue
            // The scheduler deduplicates exact work. This display-side set also
            // prevents accumulating one waiter for every repeated Back visit.
            val admitted = synchronized(scheduledCounts) {
                val latest = state.value?.takeIf {
                    it.rosterRevision == snapshot.rosterRevision && it.period == snapshot.period
                }?.rows?.firstOrNull { it.scope == row.scope }
                val n = scheduledCounts[row.scope] ?: 0
                // A queued UI collector may hold a pre-commit snapshot after
                // the worker has completed. Recheck the authoritative row while
                // serializing admission; it cannot schedule a duplicate count.
                if (latest == null || (!manual && (n > 0 || !due(latest) ||
                        retry[row.scope]?.nextAt?.let { elapsedNow() < it } == true))) false
                else { scheduledCounts[row.scope] = n + 1; true }
            }
            if (!admitted) continue
            jobs += applicationScope.launch {
                try {
                    val entry = runCatching { loadRoster().entry(row.account.id) }.getOrNull()
                        ?.takeIf { it.revision == row.scope.configurationRevision && it.mailboxRevision == row.scope.mailboxRevision }
                    updateOne(row.account.id)
                    if (entry == null || snapshot.period != period()) return@launch
                    val result = submitInbox(entry, snapshot.period, manual,
                        if (manual) MailSyncCoordinator.Priority.MANUAL else
                            if (row.account.id == focusedId && scheduledInterval == null) MailSyncCoordinator.Priority.VISIBLE else MailSyncCoordinator.Priority.BACKGROUND,
                        allowCached = scheduledInterval == null)
                    if (result is MailSyncCoordinator.Outcome.Success) retry.remove(row.scope)
                    else {
                        val n = ((retry[row.scope]?.failures ?: 0) + 1).coerceAtMost(3)
                        retry[row.scope] = Retry(elapsedNow() + 15_000L * (1L shl (n-1)), n)
                    }
                } finally {
                    // Publish the durable count (or failure/backoff) before
                    // opening admission again. A stale Back visit or StateFlow
                    // emission can otherwise start an unnecessary second poll.
                    try { updateOne(row.account.id) }
                    finally {
                        synchronized(scheduledCounts) {
                            val n = (scheduledCounts[row.scope] ?: 1) - 1
                            if (n <= 0) scheduledCounts.remove(row.scope) else scheduledCounts[row.scope] = n
                        }
                    }
                    updateOne(row.account.id)
                }
            }
        }
        return jobs
    }

    /** Tick from the process-level clock, not an Activity. Every account uses
     * its exact last verified overview; due work cannot be satisfied by an old
     * cached head. Existing visible/manual callers still join the same task. */
    private fun scheduledDue(row: AccountRow, interval: Long): Boolean {
        // A valid metadata observation still owns its deadline while pending
        // local STOREs deliberately prevent an exact authoritative unread total.
        // As soon as the last flag resolves, a dirty/missing count is due again.
        val baseline = pendingHeadTime(row.summary, row.head) ?: row.summary.verifiedAtWallMillis?.takeIf {
            !row.summary.dirty && row.head?.dirtySinceVerification == false &&
                row.summary.serverUidValidity == row.head?.uidValidity && row.head?.verifiedAtWallMillis == it
        }
        return AutoRefreshCadence.due(baseline, wallNow(), interval)
    }

    suspend fun scheduledAccounts(interval: Long, wait: Boolean = false): Boolean {
        val snapshot = cachedAccounts() ?: loadAccounts()
        val jobs = requestCounts(snapshot, scheduledInterval = interval)
        if (!wait) return true
        jobs.joinAll()
        // A worker must not claim successful sync on a rejected/stalled
        // account. Re-read exact durable checkpoints and retry within limits.
        return loadAccounts().rows.none { scheduledDue(it, interval) }
    }

    /** The current non-INBOX folder may also be refreshed in foreground,
     * independently of other account inboxes. No Activity retained. */
    suspend fun scheduledFolder(entry: AccountDirectory.Entry, folder: String, interval: Long) =
        withContext(Dispatchers.IO) {
            if (folder.equals("INBOX", true) || !isCurrent(entry)) return@withContext
            val key = MetadataHeadScope(entry.account.id, entry.revision, entry.mailboxRevision, folder, period().pageSize)
            if (folderRetry.size > 64) folderRetry.entries.removeAll { it.value <= elapsedNow() }
            val previous = readCache(entry) { it.readMetadataHead(key) }
            val now = elapsedNow()
            if (!AutoRefreshCadence.due(previous?.verifiedAtWallMillis, wallNow(), interval) ||
                (folderRetry[key] ?: 0L) > now || scheduledFolders.putIfAbsent(key, now) != null)
                return@withContext
            applicationScope.launch {
                try {
                    head(entry, folder, key.pageSize, manual = false, allowCached = false,
                        priority = MailSyncCoordinator.Priority.BACKGROUND)
                    folderRetry.remove(key)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { folderRetry[key] = elapsedNow() + 30_000L }
                finally { scheduledFolders.remove(key) }
            }
            Unit
        }

    /** One exact IO/cache gate for the reader's first paint. */
    data class ReaderCacheVisit(val entry: AccountDirectory.Entry, val database: MailDb,
                                val validity: Long, val row: MailDb.CachedMessage?)
    suspend fun readerCache(id: String?, folder: String, uid: Long,
                            expectedValidity: Long?, expectedMailboxRevision: String? = null): ReaderCacheVisit? = withContext(Dispatchers.IO) {
        val roster = directory.current() ?: loadRoster()
        val entry = (if (id == null) roster.entries.firstOrNull() else roster.entry(id)) ?: return@withContext null
        if (expectedMailboxRevision != null && entry.mailboxRevision != expectedMailboxRevision)
            throw ImapService.MailboxChanged()
        readCache(entry) { db ->
            val validity = db.mailboxUidValidity(entry.account.id, folder)
            if (expectedValidity != null && expectedValidity != validity) throw ImapService.MailboxChanged()
            ReaderCacheVisit(entry, db, validity, db.message(entry.account.id, folder, uid, validity))
        }
    }

    /** Prepare the disposable remote cache before any UI can read it. */
    suspend fun prepareEntry(id: String?): AccountDirectory.Entry? = withContext(Dispatchers.IO) {
        val roster = loadRoster()
        val entry = if (id == null) roster.entries.firstOrNull() else roster.entry(id)
        entry?.also { readCache(it) { Unit } }
    }

    private fun cachedInbox(entry: AccountDirectory.Entry, requested: CountPeriod): HeadResult? =
        readCache(entry) { db ->
            val count = db.readUnreadSummary(scope(entry, requested))
            val head = db.readMetadataHead(headScope(entry, requested.pageSize))
            if (head != null && (coherentFresh(count, head, wallNow()) ||
                    (head.cacheCoverageValid && pendingHeadTime(count, head)?.let {
                        !AutoRefreshCadence.due(it, wallNow(), COUNT_FRESH_MS)
                    } == true)))
                HeadResult(head.uidValidity, head.nextBeforeUid, head.totalCount, null, head.verifiedAtWallMillis)
            else null
        }

    /** Accounts and Inbox use the SAME typed task/key. A visible caller joins
     * an already running background sync and promotes queued work. An explicit
     * manual refresh requests a successor, not an unrelated count or page. */
    private suspend fun submitInbox(entry: AccountDirectory.Entry, requested: CountPeriod, manual: Boolean,
                                    priority: MailSyncCoordinator.Priority,
                                    allowCached: Boolean = true): MailSyncCoordinator.Outcome<HeadResult> =
        coordinator.submit(headOp, MailSyncCoordinator.Request(identity(entry), "INBOX",
            MailSyncCoordinator.Parameters.Head(requested.pageSize, cutoffMillis = requested.cutoff,
                periodDays = requested.days, zoneId = requested.zoneId), priority,
            forceFresh = manual, timeoutMillis = 120_000L)) { lease ->
            if (!manual && allowCached) cachedInbox(entry, requested)?.let { return@submit it }
            val countKey = scope(entry, requested)
            val headKey = headScope(entry, requested.pageSize)
            val ticket = withCache(entry) { it.beginInboxRefresh(countKey, headKey) }
                ?: throw ImapService.MailboxChanged()
            val overview = transport.overview(entry.account, requested.cutoff,
                TimeZone.getTimeZone(requested.zoneId), requested.pageSize)
            lease.ensureCurrent()
            val verifiedAt = wallNow()
            withCache(entry) {
                if (!it.commitInboxRefresh(ticket, overview.count.unread, overview.page,
                        verifiedAt, overview.count.uidValidity ?: throw ImapService.MailboxChanged())) throw ImapService.MailboxChanged()
                Settings.setLastRefresh(context, entry.account.id, "INBOX")
            }
            headEvents.tryEmit(HeadUpdate(entry, "INBOX", overview.page))
            HeadResult(overview.page.uidValidity, overview.page.nextBeforeUid, overview.page.totalCount,
                overview.page, verifiedAt)
        }

    /** Reuse only an exact, still-covered recent head; every manual call requests
     * a new server check. A real check reconciles the bounded visible UID range. */
    suspend fun head(entry: AccountDirectory.Entry, folder: String, size: Int, manual: Boolean,
                     allowCached: Boolean = true,
                     priority: MailSyncCoordinator.Priority = if (manual) MailSyncCoordinator.Priority.MANUAL else MailSyncCoordinator.Priority.VISIBLE): HeadResult = withContext(Dispatchers.IO) {
        loadRoster()
        val pageSize = size.coerceIn(1, UidPaging.MAX_PAGE_SIZE)
        if (folder.equals("INBOX", true)) {
            val requested = period().copy(pageSize = pageSize)
            if (!manual && allowCached) cachedInbox(entry, requested)?.let { return@withContext it }
            val outcome = submitInbox(entry, requested, manual,
                priority, allowCached)
            val key = scope(entry, requested)
            if (outcome is MailSyncCoordinator.Outcome.Success) retry.remove(key)
            else if (!scheduledCounts.containsKey(key)) {
                val n = ((retry[key]?.failures ?: 0) + 1).coerceAtMost(3)
                retry[key] = Retry(elapsedNow() + 15_000L * (1L shl (n-1)), n)
            }
            updateOne(entry.account.id)
            return@withContext requireResult(outcome)
        }
        val key = MetadataHeadScope(entry.account.id, entry.revision, entry.mailboxRevision, folder, pageSize)
        if (!manual && allowCached) {
            val old = readCache(entry) { it.readMetadataHead(key) }
            if (old != null && old.cacheCoverageValid && !old.dirtySinceVerification && wallNow() >= old.verifiedAtWallMillis &&
                wallNow() - old.verifiedAtWallMillis < HEAD_FRESH_MS)
                return@withContext HeadResult(old.uidValidity, old.nextBeforeUid, old.totalCount, null, old.verifiedAtWallMillis)
        }
        requireResult(coordinator.submit(headOp, MailSyncCoordinator.Request(identity(entry), folder,
            MailSyncCoordinator.Parameters.Head(pageSize),
            priority = priority,
            forceFresh = manual)) { lease ->
            val ticket = withCache(entry) { it.beginMetadataHead(key) } ?: throw ImapService.MailboxChanged()
            val page = transport.page(entry.account, folder, null, pageSize, null)
            lease.ensureCurrent()
            val verifiedAt = wallNow()
            withCache(entry) {
                if (!it.commitMetadataHead(ticket, page, verifiedAt)) throw ImapService.MailboxChanged()
                Settings.setLastRefresh(context, entry.account.id, folder)
            }
            headEvents.tryEmit(HeadUpdate(entry, folder, page))
            HeadResult(page.uidValidity, page.nextBeforeUid, page.totalCount, page, verifiedAt)
        })
    }

    suspend fun older(entry: AccountDirectory.Entry, folder: String, validity: Long,
                      beforeUid: Long, size: Int): ImapService.Page = withContext(Dispatchers.IO) {
        loadRoster()
        val pageSize = size.coerceIn(1, UidPaging.MAX_PAGE_SIZE)
        requireResult(coordinator.submit(olderOp, MailSyncCoordinator.Request(identity(entry), folder,
            MailSyncCoordinator.Parameters.Older(validity, beforeUid, pageSize), MailSyncCoordinator.Priority.VISIBLE)) { lease ->
            val page = transport.page(entry.account, folder, beforeUid, pageSize, validity)
            lease.ensureCurrent()
            withCache(entry) { db ->
                val current = db.mailboxUidValidity(entry.account.id, folder)
                if (OlderMailboxPage.Request(validity, beforeUid).verify(page.uidValidity, current, page.nextBeforeUid)
                    != OlderMailboxPage.Verdict.ACCEPT || !db.cachePage(entry.account.id, folder, page))
                    throw ImapService.MailboxChanged()
            }
            page
        })
    }

    suspend fun cachedHead(entry: AccountDirectory.Entry, folder: String, size: Int): HeadResult? =
        withContext(Dispatchers.IO) {
            val key = MetadataHeadScope(entry.account.id, entry.revision, entry.mailboxRevision, folder,
                size.coerceIn(1, UidPaging.MAX_PAGE_SIZE))
            val old = readCache(entry) { it.readMetadataHead(key) }
            old?.takeIf { it.cacheCoverageValid && !it.dirtySinceVerification }?.let {
                HeadResult(it.uidValidity, it.nextBeforeUid, it.totalCount, null, it.verifiedAtWallMillis)
            }
        }

    /** Existing notification cursor/eligibility logic stays inside its worker;
     * only its normal IMAP work is admitted by the same per-account scheduler.
     * The long-lived IDLE signal socket is separate and never occupies this lane. */
    suspend fun notice(entry: AccountDirectory.Entry, parameters: MailSyncCoordinator.Parameters.Notice,
                       work: suspend (MailSyncCoordinator.Lease) -> Boolean): Boolean = withContext(Dispatchers.IO) {
        loadRoster()
        requireResult(coordinator.submit(noticeOp, MailSyncCoordinator.Request(identity(entry), "INBOX",
            parameters, MailSyncCoordinator.Priority.BACKGROUND)) { lease ->
            withCache(entry) { Unit }
            lease.ensureCurrent()
            work(lease)
        })
    }

    suspend fun invalidateInbox(entry: AccountDirectory.Entry, validity: Long, newestUid: Long?): Boolean =
        withContext(Dispatchers.IO) {
            withCache(entry) { db ->
                // A joined refresh may have covered this exact notification
                // between the acknowledgement worker and our admission.
                synchronized(db) {
                    if (newestUid != null && db.mailboxUidValidity(entry.account.id, "INBOX") == validity &&
                        db.newestUid(entry.account.id, "INBOX", validity) >= newestUid) false
                    else {
                        if (!db.readUnreadSummary(scope(entry, period())).dirty)
                            db.markUnreadSummaryDirty(entry.account.id)
                        true
                    }
                }
            }
        }

    suspend fun cachedMailboxValidity(entry: AccountDirectory.Entry, folder: String): Long =
        withContext(Dispatchers.IO) { readCache(entry) { it.mailboxUidValidity(entry.account.id, folder) } }

    suspend fun cachedMessage(entry: AccountDirectory.Entry, folder: String, validity: Long, uid: Long): MailDb.CachedMessage? =
        withContext(Dispatchers.IO) {
            readCache(entry) { db ->
                if (db.mailboxUidValidity(entry.account.id, folder) != validity) throw ImapService.MailboxChanged()
                db.message(entry.account.id, folder, uid, validity)
            }
        }

    suspend fun body(entry: AccountDirectory.Entry, folder: String, validity: Long, uid: Long,
                     priority: MailSyncCoordinator.Priority = MailSyncCoordinator.Priority.VISIBLE): MailDb.CachedMessage? =
        withContext(Dispatchers.IO) {
            loadRoster()
            val cached = cachedMessage(entry, folder, validity, uid)
            if (cached?.bodyFetched == true && !cached.bodyTooLarge) return@withContext cached
            requireResult(coordinator.submit(bodyOp, MailSyncCoordinator.Request(identity(entry), folder,
                MailSyncCoordinator.Parameters.Body(validity, uid), priority)) { lease ->
                // Prefetch may have completed while the request was queued.
                val current = cachedMessage(entry, folder, validity, uid)
                if (current?.bodyFetched == true && !current.bodyTooLarge) return@submit current
                val full = transport.body(entry.account, folder, validity, uid) ?: return@submit null
                lease.ensureCurrent()
                storeBody(entry, folder, validity, uid, full)
            })
        }

    private fun storeBody(entry: AccountDirectory.Entry, folder: String, validity: Long, uid: Long,
                          full: ImapService.FullMessage): MailDb.CachedMessage? = withCache(entry) { db ->
        if (db.mailboxUidValidity(entry.account.id, folder) != validity || full.envelope.uid != uid ||
            full.envelope.uidValidity != validity) throw ImapService.MailboxChanged()
        db.upsertEnvelope(entry.account.id, folder, full.envelope)
        if (!db.saveBody(entry.account.id, folder, uid, full.body.plain, full.body.html,
                full.body.blockedParts, AttachmentOps.metasToJson(full.body.attachments), validity,
                full.body.plainPartial, full.body.htmlPartial, full.body.attachmentsPartial))
            throw ImapService.MailboxChanged()
        db.message(entry.account.id, folder, uid, validity)
    }

    /** Short read-only batches avoid a TLS login for every envelope. Yield at
     * each body boundary when an interactive request is waiting for this account.
     * No overlapping same-account socket or speculative body publication. */
    suspend fun prefetch(entry: AccountDirectory.Entry, folder: String, page: ImapService.Page, cap: Int) =
        withContext(Dispatchers.IO) {
            val caller = currentCoroutineContext()
            val pending = mutableListOf<Long>()
            for (uid in page.envelopes.map { it.uid }.distinct()) {
                if (pending.size >= cap.coerceIn(0, 25) || !caller.isActive) break
                val cached = cachedMessage(entry, folder, page.uidValidity, uid)
                if (cached == null || !cached.bodyFetched || cached.bodyTooLarge) pending.add(uid)
            }
            for (batch in pending.chunked(3)) {
                if (!caller.isActive) break
                try {
                    requireResult(coordinator.submit(prefetchOp, MailSyncCoordinator.Request(identity(entry), folder,
                        MailSyncCoordinator.Parameters.Prefetch(page.uidValidity, batch),
                        MailSyncCoordinator.Priority.BACKGROUND)) { lease ->
                        fun continuing() = caller.isActive && lease.isCurrent() &&
                            !coordinator.busy.value.items.any {
                                !it.running && it.identity.accountId == entry.account.id &&
                                    it.priority != MailSyncCoordinator.Priority.BACKGROUND
                            }
                        val missing = batch.filter { uid ->
                            val cached = cachedMessage(entry, folder, page.uidValidity, uid)
                            cached == null || !cached.bodyFetched || cached.bodyTooLarge
                        }
                        transport.bodies(entry.account, folder, page.uidValidity, missing, ::continuing) { full ->
                            if (continuing() && full.envelope.uid in missing) {
                                lease.ensureCurrent()
                                storeBody(entry, folder, page.uidValidity, full.envelope.uid, full)
                            }
                        }
                    })
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: BodyExtractor.LimitExceeded) { continue }
                catch (_: Exception) { break }
            }
        }

    private fun <T> requireResult(outcome: MailSyncCoordinator.Outcome<T>): T = when (outcome) {
        is MailSyncCoordinator.Outcome.Success -> outcome.value
        is MailSyncCoordinator.Outcome.Failed -> throw outcome.cause
        else -> throw java.io.IOException("Mail synchronization unavailable")
    }

    /** Test fixture owns its injected engine; the production process instance is never closed by an Activity. */
    internal fun closeForTests() { applicationScope.cancel() }

    companion object {
        const val COUNT_FRESH_MS = 60_000L
        const val HEAD_FRESH_MS = 30_000L
        private fun verifiedTogether(summary: UnreadSummaryView, head: MetadataHeadCheckpoint?, now: Long): Boolean =
            summary.fresh(now, COUNT_FRESH_MS) && head != null &&
                !head.dirtySinceVerification && summary.serverUidValidity == head.uidValidity &&
                summary.verifiedAtWallMillis == head.verifiedAtWallMillis
        private fun coherentFresh(summary: UnreadSummaryView, head: MetadataHeadCheckpoint?, now: Long): Boolean =
            verifiedTogether(summary, head, now) && head?.cacheCoverageValid == true

        /** This is metadata timing only, not unread-count verification. The
         * generation must match the pending journal's exact current mailbox. */
        private fun pendingHeadTime(summary: UnreadSummaryView, head: MetadataHeadCheckpoint?): Long? =
            head?.takeIf { it.uidValidity == summary.pendingSeenGeneration }?.verifiedAtWallMillis
        @Volatile private var instance: Pair<Context, MailSyncEngine>? = null
        fun get(context: Context): MailSyncEngine {
            val app = context.applicationContext
            instance?.takeIf { it.first === app }?.let { return it.second }
            return synchronized(this) {
                instance?.takeIf { it.first === app }?.second ?: run {
                    // A replacement application context (e.g. an isolated
                    // test process lifecycle) must not keep an older roster
                    // or background job alive in the new owner.
                    instance?.second?.let { old ->
                        old.applicationScope.cancel()
                        old.coordinator.shutdown()
                    }
                    MailSyncEngine(app).also { instance = app to it }
                }
            }
        }
    }
}
