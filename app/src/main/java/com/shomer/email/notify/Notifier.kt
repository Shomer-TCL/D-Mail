package com.shomer.email.notify

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.net.Uri
import com.shomer.email.db.MailDb
import com.shomer.email.notify.MailCheckStatus.success
import com.shomer.email.security.AccountStore
import java.util.concurrent.Executors
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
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
        ensureScheduled(context)
    }

    /** Schedule or cancel the 15-minute background check to match settings. */
    fun ensureScheduled(context: Context) {
        val wm = WorkManager.getInstance(context)
        if (Settings.notifyMode(context) == "off") {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<MailCheckWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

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

    private val lock = Any()
    private var selectionRevision = 0L
    private val acknowledgements = Executors.newSingleThreadExecutor()
    private fun pendingKey(id: String) = "pendingNotice_$id"

    internal data class Ticket(val cursor: NotificationCatchUp.Cursor?, val revision: Long)
    private fun cursor(context: Context, id: String): NotificationCatchUp.Cursor? {
        val prefs = MailCheckStatus.state(context)
        val validity = prefs.getLong("uidValidity_$id", 0)
        return if (validity > 0) NotificationCatchUp.Cursor(validity, prefs.getLong("lastUid_$id", 0).coerceAtLeast(0))
        else null
    }

    internal fun begin(context: Context, id: String): Ticket = synchronized(lock) {
        Ticket(cursor(context, id), selectionRevision)
    }

    private fun pending(context: Context, id: String) =
        PendingMailNotice.decode(MailCheckStatus.state(context).getString(pendingKey(id), null))

    internal fun acceptBatch(
        context: Context, account: MailAccount, ticket: Ticket, batch: ImapService.NotificationBatch,
        current: () -> Boolean
    ): Boolean = synchronized(lock) {
        val id = account.id
        if (ticket.revision != selectionRevision || ticket.cursor != cursor(context, id) || !current()) return false

        val prior = ticket.cursor
        val generationChanged = prior?.validity != batch.uidValidity
        val old = pending(context, id)?.takeIf { !generationChanged && it.validity == batch.uidValidity }
            ?: PendingMailNotice.empty(batch.uidValidity)
        val newUids = if (generationChanged) emptyList() else batch.unread.map { it.uid }
            .filter { it > prior!!.through && it <= batch.through }
        val next = old.add(newUids)
        val outcome = when {
            generationChanged -> MailCheckStatus.Outcome.READY
            batch.hasMore -> MailCheckStatus.Outcome.CATCHING_UP
            newUids.isNotEmpty() -> MailCheckStatus.Outcome.NEW
            else -> MailCheckStatus.Outcome.NO_NEW
        }
        val prefs = MailCheckStatus.state(context)
        val now = System.currentTimeMillis()
        // Persist discovery and the cursor together before involving Android's
        // notification service. A failed post can retry without double-counting.
        val committed = prefs.edit().putString(pendingKey(id), next.encode())
            .putLong("uidValidity_$id", batch.uidValidity).putLong("lastUid_$id", batch.through)
            .success(id, now, outcome).commit()
        if (!committed) {
            MailCheckStatus.failed(context, id, now, MailCheckStatus.Outcome.LOCAL)
            return false
        }
        if (generationChanged) cancelSurface(context, id)
        if (!render(context, account, next, alert = newUids.isNotEmpty())) {
            MailCheckStatus.failed(context, id, now, MailCheckStatus.Outcome.LOCAL)
        }
        return true
    }

    private fun cancelSurface(context: Context, id: String) =
        NotificationManagerCompat.from(context).cancel(id, 0)

    fun cancelAccount(context: Context, accountId: String) = synchronized(lock) {
        cancelSurface(context, accountId)
        MailCheckStatus.state(context).edit().remove(pendingKey(accountId)).commit()
        MailCheckStatus.forget(context, accountId)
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
                cancelSurface(context, id)
            } else if (previewWasOn && !Settings.notifyShowHeader(context)) {
                // Redact immediately: cancel first, even when a replacement cannot be posted.
                cancelSurface(context, id)
                pending(context, id)?.let { render(context, account, it, alert = false) }
            }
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

    internal fun acknowledge(context: Context, id: String, epoch: String, through: Long) = synchronized(lock) {
        val account = AccountStore.get(context, id) ?: return@synchronized
        if (!Settings.accountNotifiable(context, id)) return@synchronized
        val old = pending(context, id) ?: return@synchronized
        val next = old.acknowledge(epoch, through)
        if (old == next) return@synchronized
        if (!MailCheckStatus.state(context).edit().putString(pendingKey(id), next.encode()).commit()) return@synchronized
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
        val intent = Intent(context, MessageListActivity::class.java)
            .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, account.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setData(noticeUri("open", account.id, state))
        val pi = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val dismiss = Intent(context, MailNoticeAcknowledgeReceiver::class.java)
            .setData(noticeUri("dismiss", account.id, state))
        val delete = PendingIntent.getBroadcast(context, 0, dismiss, PendingIntent.FLAG_IMMUTABLE)
        val count = state.count
        val text = context.resources.getQuantityString(R.plurals.new_messages,
            count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), count)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(account.email)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setSilent(!alert)
            .setContentIntent(pi)
            .setDeleteIntent(delete)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notify_channel_name))
                .setContentText(text)
                .build())

        if (Settings.notifyShowHeader(context)) {
            val lines = state.previews.asReversed().mapNotNull { uid ->
                db.notificationPreview(account.id, state.validity, uid)?.let { (from, subject) ->
                    "${from.take(160)} — ${subject.take(240)}"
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
