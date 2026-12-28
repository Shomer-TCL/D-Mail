package com.shomer.email.mail

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.shomer.email.db.MailDb
import com.shomer.email.security.AccountStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/** The DB is authoritative across process death; scheduling is only a wakeup. */
internal object SeenSync {
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    private val drainLock = Any()
    internal fun <T> serializeServerMutation(block: () -> T): T = synchronized(drainLock, block)

    private val wakes = CoalescedWake<Context>()
    private val admissionExecutor = Executors.newSingleThreadExecutor()

    fun kick(context: Context) {
        // Startup may call from Main. The durable DB commit already happened;
        // only the bounded WorkManager admission lives on this executor.
        if (!wakes.offer(context.applicationContext)) return
        admissionExecutor.execute {
            while (true) {
                val app = wakes.take() ?: break
                runCatching {
                    BoundedWorkWake.admit(WorkManager.getInstance(app), "dmail-seen-sync", afterRunning = true) {
                        OneTimeWorkRequestBuilder<SeenSyncWorker>().setConstraints(online)
                            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
                    }
                }
            }
        }
    }

    fun repair(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("dmail-seen-repair",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SeenSyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build())
        kick(context)
    }

    /** Bound each job; retry later on ambiguous transport failure. A newer local intent is
     * never deleted by an old STORE completion. A changed route/generation is never written. */
    fun drain(context: Context, stopped: () -> Boolean): Boolean = synchronized(drainLock) {
        val db = MailDb.get(context)
        val records = AccountStore.versioned(context).associateBy { it.account.id }
        var retry = false
        for (intent in db.seenIntents()) {
            if (stopped()) return@synchronized false
            val record = records[intent.accountId]
            if (record == null || record.mailboxRevision != intent.mailboxRevision) {
                db.finishSeenIntent(intent, false)
                continue
            }
            try {
                val owns = AccountRemoval.withCurrentAccount(context, record.account) {
                    val latest = AccountStore.versioned(context).firstOrNull { it.account.id == intent.accountId }
                    latest?.mailboxRevision == intent.mailboxRevision && db.ownsSeenIntent(intent)
                } == true
                if (!owns) { retry = true; continue }
                if (MailboxMarkRead.running(intent.accountId, intent.folder)) { retry = true; continue }
                val status = ImapService(record.account, intent.folder, intent.generation)
                    .setQueuedSeen(intent.uid, intent.seen)
                AccountRemoval.withCurrentAccount(context, record.account) {
                    val latest = AccountStore.versioned(context).firstOrNull { it.account.id == intent.accountId }
                    if (latest?.mailboxRevision == intent.mailboxRevision) when (status) {
                        ImapService.QueuedSeen.CONFIRMED -> db.finishSeenIntent(intent, true)
                        ImapService.QueuedSeen.MISSING -> db.finishSeenIntent(intent, false)
                        ImapService.QueuedSeen.UNCONFIRMED -> retry = true
                    } else retry = true
                } ?: run { retry = true }
            } catch (_: ImapService.MailboxChanged) {
                // Verified different UIDVALIDITY, not a transient transport error.
                db.finishSeenIntent(intent, false)
            } catch (_: Exception) {
                retry = true
            }
        }
        !retry && db.seenIntents(1).isEmpty()
    }
}

class SeenSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = try {
        if (SeenSync.drain(applicationContext) { isStopped }) Result.success() else Result.retry()
    } catch (_: Exception) { Result.retry() }
}
