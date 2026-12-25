package com.shomer.email.notify

import android.content.Context
import android.os.SystemClock
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.shomer.email.Settings
import com.shomer.email.db.MailDb
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore

/** The periodic job dispatches one independent bounded chain per eligible account. */
class MailCheckWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (Settings.notifyMode(ctx) == "off" || !Notifier.canPost(ctx)) return Result.success()
        for (account in AccountStore.list(ctx)) {
            if (isStopped) break
            if (Settings.accountNotifiable(ctx, account.id)) Notifier.enqueueAccountCheck(ctx, account.id)
        }
        return Result.success()
    }
}

/** One batch per invocation. More verified batches enqueue a normal continuation, not a failure retry. */
class MailNoticeBatchWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        val id = inputData.getString(ACCOUNT_ID) ?: return Result.success()
        val account = AccountStore.get(ctx, id) ?: return Result.success()
        if (!enabled(ctx, account)) return Result.success()
        val hint = mailIdleHints.pending(id, SystemClock.elapsedRealtime())
        val hasMore = try {
            checkAccount(ctx, account, hint)
        } catch (e: Exception) {
            val outcome = MailCheckStatus.exception(e)
            val eligible = AccountRemoval.withCurrentAccount(ctx, account) {
                if (!enabled(ctx, account)) return@withCurrentAccount false
                Notifier.redactAfterCheckFailure(ctx, account)
                MailCheckStatus.failed(ctx, id, System.currentTimeMillis(), outcome)
                true
            } == true
            return if (MailNoticeRetry.shouldRetry(outcome, runAttemptCount, eligible && !isStopped))
                Result.retry() else Result.success()
        }
        if (hasMore && enabled(ctx, account)) Notifier.enqueueAccountCheck(ctx, id, continuation = true)
        return Result.success()
    }

    private fun enabled(ctx: Context, account: MailAccount) =
        !isStopped && Settings.accountNotifiable(ctx, account.id) && Notifier.canPost(ctx) &&
            AccountStore.get(ctx, account.id) == account

    private fun checkAccount(ctx: Context, account: MailAccount, hint: Long?): Boolean {
        val ticket = Notifier.begin(ctx, account.id)
        val batch = ImapService(account, "INBOX").notificationBatch(
            ticket.cursor, ticket.previewUids, ticket.showPreviews
        )
        return AccountRemoval.withCurrentAccount(ctx, account) {
            if (!enabled(ctx, account)) return@withCurrentAccount false
            val db = MailDb.get(ctx)
            val observed = runCatching {
                db.cacheInboxEnvelopes(account.id, batch.uidValidity, batch.mailboxObservation, batch.envelopes)
            }.getOrDefault(false) || db.observeMailbox(account.id, "INBOX", batch.uidValidity, batch.mailboxObservation)
            if (!observed) {
                // The foreground may have a newer observation. Retry on the ordinary
                // cadence without advancing or claiming this check was successful.
                return@withCurrentAccount false
            }
            fun current() = enabled(ctx, account) && db.mailboxUidValidity(account.id, "INBOX") == batch.uidValidity
            val accepted = Notifier.acceptBatch(ctx, account, ticket, batch, current = ::current)
            if (accepted && !batch.hasMore) mailIdleHints.complete(account.id, hint)
            accepted && batch.hasMore
        } == true
    }

    companion object { internal const val ACCOUNT_ID = "accountId" }
}

/** Retry transient network failures only, then let the ordinary periodic check take over. */
internal object MailNoticeRetry {
    fun shouldRetry(outcome: MailCheckStatus.Outcome, attempt: Int, eligible: Boolean): Boolean =
        eligible && outcome == MailCheckStatus.Outcome.NETWORK && attempt in 0..1
}
