package com.shomer.email.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.mail.IdleSocketOwner
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.SettingsActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Optional, user-visible, read-only push transport. WorkManager polling is retained in both modes. */
class MailIdleService : Service() {
    private val alive = AtomicBoolean(true)
    private val supervisor = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    // Independent deadline thread; reconciliation or encrypted preference I/O cannot delay renewal.
    private val deadlines = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    private val workers = Executors.newFixedThreadPool(MailIdlePolicy.MAX_ACCOUNTS)
    // Only the supervisor owns the map. A cancelled slot remains until its worker really exits.
    private val slots = linkedMapOf<String, Slot>()
    private var begun = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running.set(this)
        createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // The notification action explicitly changes the user's setting; no hidden restart.
            Settings.setNotifyDeliveryMode(this, "polling")
            Notifier.ensureScheduled(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!permitted(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(STATUS_ID, serviceNotification())
        } catch (_: RuntimeException) {
            // Platform/permission restrictions: polling remains in effect.
            stopSelf()
            return START_NOT_STICKY
        }
        if (!begun) {
            begun = true
            supervisor.scheduleWithFixedDelay({ refreshSafely() }, 0, 60, TimeUnit.SECONDS)
        } else refreshSoon()
        // A user-selected service can be restarted by Android after process death.
        // Recheck preferences/permission before doing any work on every restart.
        return START_STICKY
    }

    private fun serviceNotification(): android.app.Notification {
        val settings = Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(this, 0, settings,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, MailIdleService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.mail_idle_title))
            .setContentText(getString(R.string.mail_idle_text))
            .setContentIntent(open)
            .addAction(0, getString(R.string.mail_idle_stop), stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun refreshSoon() {
        if (alive.get()) runCatching { supervisor.execute { refreshSafely() } }
    }

    private fun refreshSafely() {
        if (!alive.get()) return
        try {
            refresh()
        } catch (_: Exception) {
            // Credentials may be temporarily unavailable. Keep no connections in that case.
            slots.values.forEach(Slot::cancel)
        }
    }

    private fun refresh() {
        if (!permitted(this)) {
            slots.values.forEach(Slot::cancel)
            stopSelf()
            return
        }
        val desired = MailIdlePolicy.eligibleAccounts(AccountStore.list(this)) {
            Settings.accountNotifiable(this, it.id)
        }.associateBy { it.id }

        // Retire old credentials, disabled accounts, and cancelled slots before starting new ones.
        val it = slots.iterator()
        while (it.hasNext()) {
            val (id, slot) = it.next()
            if (slot.finished) {
                it.remove()
            } else if (desired[id] != slot.account) {
                slot.cancel()
            }
        }
        if (desired.isEmpty()) {
            stopSelf()
            return
        }
        for (account in desired.values) {
            // No second thread for the same account until cancellation completes.
            val current = slots[account.id]
            if (current != null) {
                if (current.isCurrent() && mailIdleHints.pending(account.id, SystemClock.elapsedRealtime()) != null)
                    runCatching { Notifier.enqueueAccountCheck(this, account.id, continuation = true) }
                continue
            }
            if (slots.size >= MailIdlePolicy.MAX_ACCOUNTS) break
            val slot = Slot(account)
            if (!mailIdleLeases.claim(account.id, slot)) continue
            slots[account.id] = slot
            try {
                workers.execute(slot)
            } catch (_: RuntimeException) {
                slots.remove(account.id)
                mailIdleLeases.release(account.id, slot)
            }
        }
    }

    private inner class Slot(val account: MailAccount) : Runnable {
        private val cancelled = AtomicBoolean(false)
        private val stop = CountDownLatch(1)
        private val transport = AtomicReference<IdleSocketOwner?>()
        @Volatile private var ownedHint: Long? = null
        @Volatile var finished = false
            private set

        fun isCurrent(): Boolean = !cancelled.get() && alive.get() && permitted(this@MailIdleService) &&
            Settings.accountNotifiable(this@MailIdleService, account.id) &&
            runCatching { AccountStore.get(this@MailIdleService, account.id) == account }.getOrDefault(false)

        fun cancel() {
            cancelled.set(true)
            stop.countDown()
            transport.get()?.close()
            mailIdleHints.complete(account.id, ownedHint)
        }

        private fun waitUnlessCancelled(ms: Long): Boolean =
            !stop.await(ms, TimeUnit.MILLISECONDS) && isCurrent()

        override fun run() {
            var failures = 0
            try {
                while (isCurrent()) {
                    val sockets = IdleSocketOwner()
                    transport.set(sockets)
                    if (!isCurrent()) {
                        sockets.close()
                        break
                    }
                    val renewed = AtomicBoolean(false)
                    // Close the raw sockets on the hard deadline even if the server ignores DONE.
                    val renewal = try {
                        deadlines.schedule({
                            renewed.set(true)
                            sockets.close()
                        }, MailIdlePolicy.RENEW_MS, TimeUnit.MILLISECONDS)
                    } catch (_: RuntimeException) {
                        sockets.close()
                        break
                    }
                    var connectedAt = 0L
                    var supported = true
                    var lastSignal = 0L
                    try {
                        supported = ImapService(account, "INBOX").idleInbox(
                            sockets,
                            ready = {
                                if (!isCurrent() || sockets.closed) false
                                else {
                                    connectedAt = SystemClock.elapsedRealtime()
                                    // Reconnect only kicks a stale existing check; never changes UID cursors.
                                    val now = System.currentTimeMillis()
                                    val last = MailCheckStatus.read(this@MailIdleService, account.id).lastSuccess
                                    if (MailIdlePolicy.stale(last, now, MailIdlePolicy.STALE_RECONNECT_MS))
                                        Notifier.enqueueAccountCheck(this@MailIdleService, account.id)
                                    true
                                }
                            },
                            changed = {
                                // Any server change is merely a hint. Coalesce noisy servers (including
                                // unsolicited FLAGS/OK responses), then verify via the ordinary worker.
                                val now = SystemClock.elapsedRealtime()
                                val delay = (lastSignal + 10_000L - now).coerceAtLeast(0)
                                if (delay > 0 && !waitUnlessCancelled(delay)) false
                                else if (!isCurrent() || sockets.closed) false
                                else {
                                    lastSignal = SystemClock.elapsedRealtime()
                                    ownedHint = mailIdleHints.signal(account.id, lastSignal)
                                    // Hint arrived after a check may have started. Let the
                                    // bounded scheduler keep one successor, not a long chain.
                                    runCatching { Notifier.enqueueAccountCheck(this@MailIdleService, account.id, continuation = true) }
                                    true
                                }
                            }
                        )
                    } catch (_: Exception) {
                        // No provider text or credentials in logs. Periodic polling continues.
                    } finally {
                        renewal.cancel(false)
                        sockets.close()
                        transport.compareAndSet(sockets, null)
                    }
                    if (!isCurrent()) break
                    val healthy = connectedAt > 0 &&
                        SystemClock.elapsedRealtime() - connectedAt >= 60_000L
                    if (healthy) failures = 0
                    val delay = when {
                        !supported -> MailIdlePolicy.UNSUPPORTED_MS
                        renewed.get() -> 1_000L
                        else -> MailIdlePolicy.retryDelay(failures).also {
                            failures = (failures + 1).coerceAtMost(5)
                        }
                    }
                    if (!waitUnlessCancelled(delay)) break
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                transport.getAndSet(null)?.close()
                mailIdleHints.complete(account.id, ownedHint)
                mailIdleLeases.release(account.id, this)
                finished = true
                // Also wake a newly started service if it was waiting on this old lease.
                refreshIfRunning()
            }
        }
    }

    override fun onDestroy() {
        // Prevent further work immediately; socket close and executor shutdown are off the UI thread.
        alive.set(false)
        running.compareAndSet(this, null)
        runCatching {
            supervisor.execute {
                slots.values.forEach(Slot::cancel)
                workers.shutdown() // Cancelled queued slots must still run finally and release their lease.
                deadlines.shutdownNow()
                slots.clear()
            }
        }
        supervisor.shutdown()
        stopForeground(true)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "mail_idle_service"
        private const val STATUS_ID = 7451
        private const val ACTION_STOP = "com.shomer.email.notify.STOP_PUSH"
        private val running = AtomicReference<MailIdleService?>()

        internal fun refreshIfRunning() { running.get()?.refreshSoon() }
        internal fun isRunning(): Boolean = running.get()?.alive?.get() == true

        internal fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager?.createNotificationChannel(NotificationChannel(CHANNEL,
                    context.getString(R.string.mail_idle_channel), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                })
            }
        }

        internal fun permitted(context: Context): Boolean {
            val channel = if (Build.VERSION.SDK_INT >= 26) {
                val manager = context.getSystemService(NotificationManager::class.java)
                val c = manager?.getNotificationChannel(CHANNEL)
                c != null && c.importance != NotificationManager.IMPORTANCE_NONE &&
                    !(Build.VERSION.SDK_INT >= 28 && c.group != null &&
                        manager?.getNotificationChannelGroup(c.group)?.isBlocked == true)
            } else true
            return MailIdlePolicy.pushPermitted(Settings.notifyDeliveryMode(context),
                Settings.notifyMode(context) != "off" && Notifier.canPost(context), channel)
        }
    }
}
