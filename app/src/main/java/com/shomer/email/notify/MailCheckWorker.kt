package com.shomer.email.notify

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.shomer.email.Settings
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore

/** Periodic envelope-only check; no message bodies or attachment bytes are downloaded. */
class MailCheckWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (Settings.notifyMode(ctx) == "off" || !Notifier.canPost(ctx)) return Result.success()
        var hasMore = false
        for (account in AccountStore.list(ctx)) {
            if (isStopped) return Result.success()
            if (!Settings.accountNotifiable(ctx, account.id)) continue
            if (runCatching { check(ctx, account) }.getOrDefault(false)) hasMore = true
        }
        return if (hasMore) Result.retry() else Result.success()
    }

    private fun check(ctx: Context, account: MailAccount): Boolean {
        val state = ctx.getSharedPreferences("notify_state", Context.MODE_PRIVATE)
        val throughKey = "lastUid_${account.id}"
        val validityKey = "uidValidity_${account.id}"
        val prior = state.getLong(validityKey, 0).takeIf { it > 0 }?.let {
            NotificationCatchUp.Cursor(it, state.getLong(throughKey, 0).coerceAtLeast(0))
        }
        fun enabled() = !isStopped && Settings.notifyMode(ctx) != "off" && Notifier.canPost(ctx) &&
            Settings.accountNotifiable(ctx, account.id) && AccountStore.get(ctx, account.id) == account

        val batch = ImapService(account, "INBOX").notificationBatch(prior)
        if (!enabled()) return false
        val db = MailDb.get(ctx)
        if (!db.observeMailbox(account.id, "INBOX", batch.uidValidity, batch.mailboxObservation)) return false
        for (mail in batch.unread) db.upsertEnvelope(account.id, "INBOX", mail)
        fun current() = enabled() && db.mailboxUidValidity(account.id, "INBOX") == batch.uidValidity

        val committed = NotificationCatchUp.commitIfHandled(
            batch.unread.size,
            post = { current() && Notifier.notifyNewMail(ctx, account, batch.unread) },
            commit = { current() && state.edit().putLong(validityKey, batch.uidValidity)
                .putLong(throughKey, batch.through).commit() }
        )
        return committed && batch.hasMore
    }
}
