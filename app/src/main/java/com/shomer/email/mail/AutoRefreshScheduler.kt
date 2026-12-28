package com.shomer.email.mail

import android.content.Context
import androidx.work.*
import com.shomer.email.Settings
import com.shomer.email.notify.Notifier
import com.shomer.email.security.AccountDirectory
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A process-owned foreground clock, plus Android's durable network-constrained
 * background work. It never holds a screen or wakelock. Notification cadence is
 * independent of automatic mailbox refresh and remains governed by its own opt-in. */
internal object AutoRefreshScheduler {
    private const val PERIODIC = "dmail-auto-refresh"
    private const val LEAVE = "dmail-auto-refresh-catchup"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private data class Folder(val owner: Any, val entry: AccountDirectory.Entry, val name: String)
    private val folder = AtomicReference<Folder?>(null)
    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun configure(context: Context) {
        val ctx = context.applicationContext
        val wm = WorkManager.getInstance(ctx)
        val minutes = AutoRefreshCadence.backgroundMinutes(Settings.autoRefreshMinutes(ctx))
        if (minutes == null) {
            wm.cancelUniqueWork(PERIODIC)
            wm.cancelUniqueWork(LEAVE)
        } else {
            val work = PeriodicWorkRequestBuilder<AutoRefreshWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(constraints()).build()
            wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, work)
        }
    }

    @Synchronized fun foreground(context: Context) {
        if (loop?.isActive == true) return
        val ctx = context.applicationContext
        loop = scope.launch {
            while (isActive) {
                try {
                    val interval = AutoRefreshCadence.interval(Settings.autoRefreshMinutes(ctx))
                    if (interval != null) {
                        val engine = MailSyncEngine.get(ctx)
                        // Admission launches application-owned tasks. A slow
                        // account cannot delay the next tick for other accounts.
                        engine.scheduledAccounts(interval)
                        folder.get()?.let { engine.scheduledFolder(it.entry, it.name, interval) }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* next tick can recover an unavailable store */ }
                try { Notifier.enqueueDueChecks(ctx) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* periodic notification worker remains enrolled */ }
                delay(AutoRefreshCadence.TICK_MS)
            }
        }
    }

    @Synchronized fun background(context: Context) {
        loop?.cancel()
        loop = null
        val ctx = context.applicationContext
        // A final due check survives Home/End/task removal/process loss; this
        // is NOT an unconditional network call or a sub-15-minute background timer.
        if (AutoRefreshCadence.backgroundMinutes(Settings.autoRefreshMinutes(ctx)) != null) {
            val work = OneTimeWorkRequestBuilder<AutoRefreshWorker>().setConstraints(constraints()).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(LEAVE, ExistingWorkPolicy.KEEP, work)
        }
        scope.launch { runCatching { Notifier.enqueueDueChecks(ctx) } }
    }

    fun selectFolder(owner: Any, entry: AccountDirectory.Entry, name: String) {
        folder.set(Folder(owner, entry, name))
    }

    fun clearFolder(owner: Any? = null) {
        if (owner == null) folder.set(null)
        else while (true) {
            val old = folder.get() ?: return
            if (old.owner !== owner || folder.compareAndSet(old, null)) return
        }
    }
}

class AutoRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val interval = AutoRefreshCadence.interval(Settings.autoRefreshMinutes(applicationContext)) ?: return Result.success()
        return try {
            val complete = MailSyncEngine.get(applicationContext).scheduledAccounts(interval, wait = true)
            if (complete || runAttemptCount >= 2) Result.success() else Result.retry()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (runAttemptCount < 2) Result.retry() else Result.success() }
    }
}
