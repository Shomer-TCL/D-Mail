package com.shomer.email.notify

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.net.Uri
import com.shomer.email.db.MailDb
import com.shomer.email.notify.MailCheckStatus.success
import com.shomer.email.notify.MailCheckStatus.failedWrite
import com.shomer.email.security.AccountStore
import java.util.concurrent.Executors
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.BoundedWorkWake
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.security.AccountDirectory
import android.os.SystemClock
import com.shomer.email.ui.MessageListActivity
import java.util.concurrent.TimeUnit

object Notifier {

    private const val CHANNEL_ID = "new_mail"
    private const val WORK_NAME = "dmail-mail-check"

    fun init(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notify_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        // On process restart Android may retain the previous shade surface.
        // Memory-only previews have not been revalidated in this process.
        val ctx = context.applicationContext
        acknowledgements.execute {
            runCatching {
                synchronized(lock) {
                    for (account in AccountStore.list(ctx)) {
                        val state = pending(ctx, account.id) ?: continue
                        if (verifiedHeaders[account.id] == null && !render(ctx, account, state, alert = false)) {
                            cancelSurface(ctx, account.id)
                        }
                    }
                }
            }
        }
        ensureScheduled(context)
    }

    /** Keep ordinary polling in both modes; Android can defer any interval. */
    fun ensureScheduled(context: Context) {
        val wm = WorkManager.getInstance(context)
        if (Settings.notifyMode(context) == "off") {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<MailCheckWorker>(Settings.notifyPollMinutes(context).toLong(), TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    private val deliveryExecutor = Executors.newSingleThreadExecutor()
    private val deliveryMain = Handler(Looper.getMainLooper())
    private val recentDueAdmissions = mutableMapOf<String, Long>()

    /** Foreground cadence is independent of which screen is open. A transition
     * to background also requests due work; WorkManager remains durable fallback. */
    internal fun enqueueDueChecks(context: Context) {
        if (Settings.notifyMode(context) == "off" || !canPost(context)) return
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val interval = Settings.notifyPollMinutes(context) * 60_000L
        val accounts = (AccountDirectory.get(context).current()?.entries?.map { it.account }
            ?: AccountStore.list(context)).filter { Settings.accountNotifiable(context, it.id) }
        synchronized(recentDueAdmissions) {
            recentDueAdmissions.keys.retainAll(accounts.map { it.id }.toSet())
            for (account in accounts) {
                if (!MailIdlePolicy.stale(MailCheckStatus.read(context, account.id).lastSuccess, now, interval)) continue
                val last = recentDueAdmissions[account.id]
                if (last != null && elapsed >= last && elapsed - last < 60_000L) continue
                if (runCatching { enqueueAccountCheck(context, account.id) }.isSuccess)
                    recentDueAdmissions[account.id] = elapsed
            }
        }
    }

    /**
     * Only an actual visible activity may start the optional foreground service. Application
     * startup from WorkManager and polling workers never start a push connection.
     */
    fun applyDeliverySettings(context: Context, fromVisibleUi: Boolean = false) {
        val ctx = context.applicationContext
        ensureScheduled(ctx)
        if (Settings.notifyDeliveryMode(ctx) == "push") MailIdleService.createChannel(ctx)
        if (!MailIdleService.permitted(ctx)) {
            ctx.stopService(Intent(ctx, MailIdleService::class.java))
        }
        MailIdleService.refreshIfRunning()
        val activity = context as? Activity ?: return
        if (!fromVisibleUi || Settings.notifyMode(ctx) == "off" || !canPost(ctx)) return
        // Account decryption and stale-account scans stay off the UI thread.
        deliveryExecutor.execute {
            val accounts = runCatching {
                AccountStore.list(ctx).filter { Settings.accountNotifiable(ctx, it.id) }
            }.getOrDefault(emptyList())
            val now = System.currentTimeMillis()
            val interval = Settings.notifyPollMinutes(ctx) * 60_000L
            for (account in accounts) {
                if (Settings.accountNotifiable(ctx, account.id) && canPost(ctx) &&
                    MailIdlePolicy.stale(MailCheckStatus.read(ctx, account.id).lastSuccess, now, interval)) {
                    runCatching { enqueueAccountCheck(ctx, account.id) }
                }
            }
            deliveryMain.post {
                // Android 12+ prohibits ordinary background starts. An activity can finish
                // while accounts load, and the user can switch modes while we wait.
                val visible = (activity as? LifecycleOwner)?.lifecycle?.currentState
                    ?.isAtLeast(Lifecycle.State.STARTED) == true
                if (visible && !activity.isFinishing && !activity.isDestroyed &&
                    accounts.any { Settings.accountNotifiable(ctx, it.id) } && MailIdleService.permitted(ctx)) {
                    runCatching {
                        ContextCompat.startForegroundService(activity, Intent(ctx, MailIdleService::class.java))
                    }
                }
            }
        }
    }

    internal fun enqueueAccountCheck(context: Context, id: String, continuation: Boolean = false) {
        // Ordinary polling joins existing work. A new IDLE signal or
        // incomplete cursor may need one successor after an active worker.
        // If any unstarted job already covers it, never extend the chain.
        BoundedWorkWake.admit(WorkManager.getInstance(context), accountWork(id), afterRunning = continuation) {
            OneTimeWorkRequestBuilder<MailNoticeBatchWorker>()
                .setInputData(workDataOf(MailNoticeBatchWorker.ACCOUNT_ID to id))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
        }
    }

    private fun accountWork(id: String) = "$WORK_NAME-account-$id"

    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = manager?.getNotificationChannel(CHANNEL_ID) ?: return false
            if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
            if (Build.VERSION.SDK_INT >= 28 && channel.group != null &&
                manager.getNotificationChannelGroup(channel.group)?.isBlocked == true) return false
        }
        return true
    }

    // Callers holding AccountRemoval's local commit gate may acquire this lock.
    // Do not enter that gate from this lock or do network I/O here.
    private val lock = Any()
    private var selectionRevision = 0L
    private val headerRevisions = mutableMapOf<String, Long>()
    private val verifiedHeaders = mutableMapOf<String, Map<Long, ImapService.NoticeHeader>>()
    private val acknowledgements = Executors.newSingleThreadExecutor()
    private fun pendingKey(id: String) = "pendingNotice_$id"

    internal data class Ticket(
        val cursor: NotificationCatchUp.Cursor?, val revision: Long,
        val headerRevision: Long, val showPreviews: Boolean, val previewUids: List<Long>
    )
    private fun cursor(context: Context, id: String): NotificationCatchUp.Cursor? {
        val prefs = MailCheckStatus.state(context)
        val validity = prefs.getLong("uidValidity_$id", 0)
        val uid = prefs.getLong("lastUid_$id", 0)
        return if (validity in 1..0xffff_ffffL && uid in 0..0xffff_ffffL)
            NotificationCatchUp.Cursor(validity, uid) else null
    }

    internal fun begin(context: Context, id: String): Ticket = synchronized(lock) {
        val show = Settings.notifyShowHeader(context)
        val cursor = cursor(context, id)
        val previews = if (show) pending(context, id)?.takeIf { it.validity == cursor?.validity }
            ?.previews.orEmpty() else emptyList()
        Ticket(cursor, selectionRevision, headerRevisions[id] ?: 0L, show, previews)
    }

    private fun pending(context: Context, id: String) =
        PendingMailNotice.decode(MailCheckStatus.state(context).getString(pendingKey(id), null))

    internal fun acceptBatch(
        context: Context, account: MailAccount, ticket: Ticket, batch: ImapService.NotificationBatch,
        persist: (android.content.SharedPreferences.Editor) -> Boolean = { it.commit() },
        current: () -> Boolean
    ): Boolean = synchronized(lock) {
        val id = account.id
        if (ticket.revision != selectionRevision || ticket.cursor != cursor(context, id) || !current()) return false

        val prior = ticket.cursor
        val generationChanged = prior?.validity != batch.uidValidity
        val old = pending(context, id)?.takeIf { !generationChanged && it.validity == batch.uidValidity }
            ?: PendingMailNotice.empty(batch.uidValidity)
        val shown = shownThrough(context, id, batch.uidValidity)
        val candidates = if (generationChanged) emptyList() else batch.unreadUids
            .filter { it > prior!!.through && it <= batch.through && it > shown }
        val locallySeen = MailDb.get(context).notificationLocallySeenUids(id, batch.uidValidity, candidates)
        val newUids = candidates.filterNot { it in locallySeen }
        val next = old.add(newUids)
        val outcome = when {
            generationChanged -> MailCheckStatus.Outcome.READY
            batch.hasMore -> MailCheckStatus.Outcome.CATCHING_UP
            newUids.isNotEmpty() -> MailCheckStatus.Outcome.NEW
            else -> MailCheckStatus.Outcome.NO_NEW
        }
        val prefs = MailCheckStatus.state(context)
        val now = System.currentTimeMillis()
        val beforeNotice = prefs.getString(pendingKey(id), null)
        val beforeStatus = MailCheckStatus.read(context, id)
        // Persist discovery and the cursor together before involving Android's
        // notification service. A failed post can retry without double-counting.
        val staged = prefs.edit().putString(pendingKey(id), next.encode())
            .putLong("uidValidity_$id", batch.uidValidity).putLong("lastUid_$id", batch.through)
            .success(id, now, outcome)
        if (!persist(staged)) {
            // Android may already have applied a failed disk commit in memory.
            // Restore the previous logical cursor and count before any later check.
            val rollback = prefs.edit().putString(pendingKey(id), beforeNotice)
            if (prior == null) rollback.remove("uidValidity_$id").remove("lastUid_$id")
            else rollback.putLong("uidValidity_$id", prior.validity).putLong("lastUid_$id", prior.through)
            rollback.failedWrite(id, now, beforeStatus.lastSuccess).commit()
            return false
        }
        if (generationChanged) {
            verifiedHeaders.remove(id)
            cancelSurface(context, id)
        } else if (ticket.headerRevision == (headerRevisions[id] ?: 0L) &&
            ticket.showPreviews && Settings.notifyShowHeader(context)) {
            replaceHeaders(id, batch.headers.filterKeys { it in next.previews })
        }
        if (!render(context, account, next, alert = newUids.isNotEmpty())) {
            MailCheckStatus.failed(context, id, now, MailCheckStatus.Outcome.LOCAL)
        }
        return true
    }

    private fun cancelSurface(context: Context, id: String) =
        NotificationManagerCompat.from(context).cancel(id, 0)

    fun cancelAccount(context: Context, accountId: String) = synchronized(lock) {
        cancelSurface(context, accountId)
        verifiedHeaders.remove(accountId)
        headerRevisions.remove(accountId)
        cancelAccountWork(context, accountId)
        MailCheckStatus.forget(context, accountId, pendingKey(accountId))
        mailIdleHints.clear(accountId)
        MailIdleService.refreshIfRunning()
    }

    /** Apply settings and retire now-ineligible notifications under the same gate as posting. */
    internal fun updatePolicy(context: Context, change: () -> Unit) = synchronized(lock) {
        val accounts = AccountStore.list(context)
        val before = accounts.filter { Settings.accountNotifiable(context, it.id) }.map { it.id }.toSet()
        val previewWasOn = Settings.notifyShowHeader(context)
        change()
        val after = accounts.filter { Settings.accountNotifiable(context, it.id) }.map { it.id }.toSet()
        if (before != after) selectionRevision++
        for (account in accounts) {
            val id = account.id
            if (id !in after) {
                val prefs = MailCheckStatus.state(context)
                prefs.edit().remove(pendingKey(id)).remove("lastUid_$id").remove("uidValidity_$id").commit()
                verifiedHeaders.remove(id)
                headerRevisions.remove(id)
                cancelSurface(context, id)
                if (id in before) cancelAccountWork(context, id)
            } else if (previewWasOn && !Settings.notifyShowHeader(context)) {
                // Redact immediately: cancel first, even when a replacement cannot be posted.
                invalidateHeaders(id, null)
                cancelSurface(context, id)
                pending(context, id)?.let { render(context, account, it, alert = false) }
            }
        }
    }

    private fun cancelAccountWork(context: Context, id: String) {
        // Some tests render notifications without initializing WorkManager.
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(accountWork(id)) }
    }

    private fun replaceHeaders(id: String, headers: Map<Long, ImapService.NoticeHeader>) {
        if (headers.isEmpty()) verifiedHeaders.remove(id) else verifiedHeaders[id] = headers
    }

    private fun invalidateHeaders(id: String, affected: Collection<Long>?) {
        headerRevisions[id] = (headerRevisions[id] ?: 0L) + 1
        replaceHeaders(id, if (affected == null) emptyMap()
            else verifiedHeaders[id].orEmpty().filterKeys { it !in affected })
    }

    /** A read/move/delete is not a shade acknowledgement. Remove its detail, not its arrival ordinal. */
    internal fun reconcileKnownMailboxChanges(
        context: Context, accountId: String, uidValidity: Long, affectedUids: Collection<Long>? = null
    ) = synchronized(lock) {
        if (!Settings.notifyShowHeader(context)) return@synchronized
        val account = AccountStore.get(context, accountId) ?: return@synchronized
        val state = pending(context, accountId)?.takeIf { it.validity == uidValidity } ?: return@synchronized
        if (affectedUids != null && affectedUids.none { it in state.previews }) {
            // A background check may have observed this UID but not yet accepted it.
            invalidateHeaders(accountId, affectedUids)
            return@synchronized
        }
        invalidateHeaders(accountId, affectedUids)
        if (!render(context, account, state, alert = false)) cancelSurface(context, accountId)
    }

    internal fun redactAfterCheckFailure(context: Context, account: MailAccount) = synchronized(lock) {
        if (!Settings.notifyShowHeader(context)) return@synchronized
        invalidateHeaders(account.id, null)
        val state = pending(context, account.id)
        if (state == null || !render(context, account, state, alert = false)) {
            cancelSurface(context, account.id)
        }
    }

    internal fun acknowledgeAsync(context: Context, intent: Intent, action: String, done: () -> Unit = {}) {
        val uri = intent.data
        val parts = uri?.pathSegments.orEmpty()
        if (uri?.scheme != "dmail" || uri.authority != "notification" ||
            parts.size != 4 || parts[0] != action) {
            done()
            return
        }
        val through = parts[3].toLongOrNull()
        if (through == null) {
            done()
            return
        }
        val ctx = context.applicationContext
        acknowledgements.execute {
            try {
                runCatching { acknowledge(ctx, parts[1], parts[2], through) }
            } finally {
                done()
            }
        }
    }

    /** The highest INBOX UID the owner has had on the screen; never announced (again) after that. */
    private fun shownThrough(context: Context, id: String, validity: Long): Long {
        val prefs = MailCheckStatus.state(context)
        return if (prefs.getLong("inboxShownValidity_$id", 0) == validity) prefs.getLong("inboxShown_$id", 0) else 0
    }

    /** Render receipt identifies only the exact generation and UID that was
     * on screen; it cannot acknowledge a newer arrival cached afterwards.
     * Pending ordinal coverage is bounded by the retained preview UID suffix. */
    internal data class UncoveredNotice(val validity: Long, val newestUid: Long?)
    private data class InboxShownResult(val announced: Boolean, val uncovered: UncoveredNotice?)

    internal fun inboxShown(context: Context, id: String, validity: Long, newestUid: Long): Boolean =
        inboxShownResult(context, id, validity, newestUid).announced

    private fun inboxShownResult(context: Context, id: String, validity: Long,
                                 newestUid: Long): InboxShownResult = synchronized(lock) {
        val account = AccountStore.get(context, id) ?: return InboxShownResult(false, null)
        val db = MailDb.get(context)
        val old = pending(context, id)
        val uncovered = old?.takeIf { it.count > 0 }?.let { UncoveredNotice(it.validity, it.previews.lastOrNull()) }
        if (validity <= 0L || db.mailboxUidValidity(id, "INBOX") != validity)
            return InboxShownResult(false, uncovered)
        val edit = MailCheckStatus.state(context).edit()
        var changed = false
        if (newestUid > shownThrough(context, id, validity)) {
            edit.putLong("inboxShownValidity_$id", validity).putLong("inboxShown_$id", newestUid)
            changed = true
        }
        val next = old?.takeIf { it.validity == validity }?.acknowledgeRendered(newestUid) ?: old
        val announced = old != next
        if (announced && next != null) {
            edit.putString(pendingKey(id), next.encode())
            changed = true
        }
        if (changed && !edit.commit()) return InboxShownResult(false, uncovered)
        if (announced && next != null) {
            replaceHeaders(id, verifiedHeaders[id].orEmpty().filterKeys { it in next.previews })
            if (next.count == 0L) cancelSurface(context, id)
            else render(context, account, next, alert = false)
        }
        InboxShownResult(announced, next?.takeIf { it.count > 0 }?.let {
            UncoveredNotice(it.validity, it.previews.lastOrNull())
        })
    }

    internal fun inboxShownAsync(context: Context, entry: AccountDirectory.Entry, validity: Long,
                                 newestUid: Long, done: (UncoveredNotice?) -> Unit) {
        val ctx = context.applicationContext
        acknowledgements.execute {
            done(runCatching {
                AccountRemoval.withCurrentVersionedAccount(ctx, entry) {
                    inboxShownResult(ctx, entry.account.id, validity, newestUid).uncovered
                }
            }.getOrNull())
        }
    }

    internal fun acknowledge(context: Context, id: String, epoch: String, through: Long) = synchronized(lock) {
        val account = AccountStore.get(context, id) ?: return@synchronized
        if (!Settings.accountNotifiable(context, id)) return@synchronized
        val old = pending(context, id) ?: return@synchronized
        val next = old.acknowledge(epoch, through)
        if (old == next) return@synchronized
        if (!MailCheckStatus.state(context).edit().putString(pendingKey(id), next.encode()).commit()) return@synchronized
        replaceHeaders(id, verifiedHeaders[id].orEmpty().filterKeys { it in next.previews })
        if (MailDb.get(context).mailboxUidValidity(id, "INBOX") != next.validity) cancelSurface(context, id)
        else render(context, account, next, alert = false)
    }

    private fun noticeUri(action: String, id: String, state: PendingMailNotice): Uri = Uri.Builder()
        .scheme("dmail").authority("notification").appendPath(action).appendPath(id)
        .appendPath(state.epoch).appendPath(state.deliveredThrough.toString()).build()

    /** Post one accumulated notification per account. Headers never get duplicated on disk. */
    @SuppressLint("MissingPermission") // canPost also checks runtime and channel settings.
    private fun render(context: Context, account: MailAccount, state: PendingMailNotice, alert: Boolean): Boolean {
        if (state.count == 0L) {
            cancelSurface(context, account.id)
            return true
        }
        if (!canPost(context) || !Settings.accountNotifiable(context, account.id)) return false
        val db = MailDb.get(context)
        if (db.mailboxUidValidity(account.id, "INBOX") != state.validity) {
            cancelSurface(context, account.id)
            return false
        }
        // Replace whatever D-Mail had open: exactly one inbox, and Back leaves the app.
        // A mail being written stays in the composer's recovery journal, under Drafts.
        val intent = Intent(context, MessageListActivity::class.java)
            .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, account.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .setData(noticeUri("open", account.id, state))
        val pi = PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val dismiss = Intent(context, MailNoticeAcknowledgeReceiver::class.java)
            .setData(noticeUri("dismiss", account.id, state))
        val delete = PendingIntent.getBroadcast(context, 0, dismiss, PendingIntent.FLAG_IMMUTABLE)
        val count = state.count
        // The launcher must receive the accumulated arrival count independent of preview privacy.
        val badgeCount = count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val text = context.resources.getQuantityString(R.plurals.new_messages,
            badgeCount, count)
        val showDetails = Settings.notifyShowHeader(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (showDetails) account.email else context.getString(R.string.notify_channel_name))
            .setContentText(text)
            .setNumber(badgeCount)
            .setOnlyAlertOnce(!alert)
            .setSilent(!alert)
            .setContentIntent(pi)
            .setDeleteIntent(delete)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notify_channel_name))
                .setContentText(text)
                .setNumber(badgeCount)
                .build())

        if (showDetails) {
            val headers = verifiedHeaders[account.id].orEmpty()
            val lines = state.previews.asReversed().mapNotNull { uid ->
                if (db.notificationLocallySeen(account.id, state.validity, uid)) return@mapNotNull null
                headers[uid]?.let { (from, subject) ->
                    listOf(from, subject).filter { it.isNotBlank() }.joinToString(" — ").takeIf { it.isNotBlank() }
                }
            }
            if (lines.isNotEmpty()) {
                val style = NotificationCompat.InboxStyle()
                lines.forEach { style.addLine(it) }
                style.setSummaryText(account.email)
                builder.setStyle(style)
                // Use the same bounded lines for system services that read the
                // notification extras rather than the expanded InboxStyle view.
                builder.addExtras(android.os.Bundle().apply {
                    putCharSequenceArray(android.app.Notification.EXTRA_TEXT_LINES,
                        lines.map { it as CharSequence }.toTypedArray())
                })
            }
        }
        return runCatching {
            NotificationManagerCompat.from(context).notify(account.id, 0, builder.build())
            true
        }.getOrDefault(false)
    }
}
