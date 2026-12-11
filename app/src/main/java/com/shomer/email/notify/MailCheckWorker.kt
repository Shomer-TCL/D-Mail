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
            try {
                if (check(ctx, account)) hasMore = true
            } catch (e: Exception) {
                if (enabled(ctx, account)) {
                    MailCheckStatus.failed(ctx, account.id, System.currentTimeMillis(),
                        MailCheckStatus.exception(e))
                }
            }
        }
        return if (hasMore) Result.retry() else Result.success()
    }

    private fun enabled(ctx: Context, account: MailAccount) =
        !isStopped && Settings.accountNotifiable(ctx, account.id) && Notifier.canPost(ctx) &&
            AccountStore.get(ctx, account.id) == account

    private fun check(ctx: Context, account: MailAccount): Boolean {
        val ticket = Notifier.begin(ctx, account.id)
        val batch = ImapService(account, "INBOX").notificationBatch(ticket.cursor)
        if (!enabled(ctx, account)) return false
        val db = MailDb.get(ctx)
        if (!db.observeMailbox(account.id, "INBOX", batch.uidValidity, batch.mailboxObservation)) return false
        for (mail in batch.unread) db.upsertEnvelope(account.id, "INBOX", mail)
        fun current() = enabled(ctx, account) && db.mailboxUidValidity(account.id, "INBOX") == batch.uidValidity

        return Notifier.acceptBatch(ctx, account, ticket, batch, ::current) && batch.hasMore
    }
}
