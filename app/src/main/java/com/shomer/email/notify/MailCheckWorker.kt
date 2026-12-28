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
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.mail.MailSyncCoordinator
import com.shomer.email.security.AccountDirectory
import kotlinx.coroutines.runBlocking
import com.shomer.email.security.AccountStore

/** The periodic job dispatches one independent bounded chain per eligible account. */
class MailCheckWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (Settings.notifyMode(ctx) == "off" || !Notifier.canPost(ctx)) return Result.success()
        var schedulingFailed = false
        for (account in AccountStore.list(ctx)) {
            if (isStopped) break
            if (Settings.accountNotifiable(ctx, account.id) &&
                runCatching { Notifier.enqueueAccountCheck(ctx, account.id) }.isFailure) schedulingFailed = true
        }
        return if (schedulingFailed && !isStopped && runAttemptCount < 2) Result.retry() else Result.success()
    }
}

/** One batch per invocation. More verified batches enqueue a normal continuation, not a failure retry. */
class MailNoticeBatchWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        val id = inputData.getString(ACCOUNT_ID) ?: return Result.success()
        val engine = MailSyncEngine.get(ctx)
        val entry = try { runBlocking { engine.prepareEntry(id) } }
        catch (_: Exception) {
            val stillEligible = Settings.accountNotifiable(ctx, id) && Notifier.canPost(ctx) && !isStopped
            val exists = runCatching { AccountStore.get(ctx, id) != null }.getOrNull()
            if (stillEligible && exists == true)
                MailCheckStatus.failed(ctx, id, System.currentTimeMillis(), MailCheckStatus.Outcome.LOCAL)
            return if (stillEligible && exists != false && runAttemptCount < 2) Result.retry() else Result.success()
        } ?: return Result.success()
        val account = entry.account
        if (!enabled(ctx, account) || !engine.isCurrent(entry)) return Result.success()
        val hint = mailIdleHints.pending(id, SystemClock.elapsedRealtime())
        val hasMore = try {
            val ticket = Notifier.begin(ctx, account.id)
            val request = MailSyncCoordinator.Parameters.Notice(ticket.cursor?.validity, ticket.cursor?.through,
                ticket.previewUids, ticket.showPreviews, hint)
            runBlocking {
                engine.notice(entry, request) { lease ->
                    checkAccount(ctx, entry, hint, ticket, lease)
                }
            }
        } catch (e: Exception) {
            val outcome = if (e is StaleNoticeObservation) MailCheckStatus.Outcome.LOCAL else MailCheckStatus.exception(e)
            val eligible = AccountRemoval.withCurrentAccount(ctx, account) {
                if (!enabled(ctx, account)) return@withCurrentAccount false
                Notifier.redactAfterCheckFailure(ctx, account)
                MailCheckStatus.failed(ctx, id, System.currentTimeMillis(), outcome)
                true
            } == true
            return if ((e is StaleNoticeObservation && eligible && !isStopped && runAttemptCount < 2) ||
                MailNoticeRetry.shouldRetry(outcome, runAttemptCount, eligible && !isStopped))
                Result.retry() else Result.success()
        }
        val successor = mailIdleHints.pending(id, SystemClock.elapsedRealtime())
        if ((hasMore || (successor != null && successor != hint)) && enabled(ctx, account)) {
            // Persist the bounded continuation before finishing this batch. The
            // cursor was committed, so a local admission retry never replays notices.
            if (runCatching { Notifier.enqueueAccountCheck(ctx, id, continuation = true) }.isFailure &&
                !isStopped && runAttemptCount < 2) return Result.retry()
        }
        return Result.success()
    }

    private fun enabled(ctx: Context, account: MailAccount) =
        !isStopped && Settings.accountNotifiable(ctx, account.id) && Notifier.canPost(ctx) &&
            AccountStore.get(ctx, account.id) == account

    private fun checkAccount(ctx: Context, entry: AccountDirectory.Entry, hint: Long?,
                             ticket: Notifier.Ticket, lease: MailSyncCoordinator.Lease): Boolean {
        val account = entry.account
        if (!enabled(ctx, account)) return false
        val batch = ImapService(account, "INBOX").notificationBatch(
            ticket.cursor, ticket.previewUids, ticket.showPreviews
        )
        lease.ensureCurrent()
        return AccountRemoval.withCurrentVersionedAccount(ctx, entry) {
            if (!enabled(ctx, account) || !lease.isCurrent()) return@withCurrentVersionedAccount false
            val db = MailDb.get(ctx)
            if (!db.ensureMailboxCacheScope(account.id, entry.mailboxRevision)) return@withCurrentVersionedAccount false
            val observed = runCatching {
                db.cacheInboxEnvelopes(account.id, batch.uidValidity, batch.mailboxObservation, batch.envelopes)
            }.getOrDefault(false) || db.observeMailbox(account.id, "INBOX", batch.uidValidity, batch.mailboxObservation)
            if (!observed) {
                // The foreground may have a newer observation. Retry on the ordinary
                // cadence without advancing or claiming this check was successful.
                throw StaleNoticeObservation()
            }
            fun current() = lease.isCurrent() && enabled(ctx, account) && db.mailboxUidValidity(account.id, "INBOX") == batch.uidValidity
            val accepted = Notifier.acceptBatch(ctx, account, ticket, batch, current = ::current)
            if (!accepted && current()) throw StaleNoticeObservation()
            if (accepted && !batch.hasMore) mailIdleHints.complete(account.id, hint)
            accepted && batch.hasMore
        } == true
    }

    private class StaleNoticeObservation : Exception()

    companion object { internal const val ACCOUNT_ID = "accountId" }
}

/** Retry transient network failures only, then let the ordinary periodic check take over. */
internal object MailNoticeRetry {
    fun shouldRetry(outcome: MailCheckStatus.Outcome, attempt: Int, eligible: Boolean): Boolean =
        eligible && outcome == MailCheckStatus.Outcome.NETWORK && attempt in 0..1
}
