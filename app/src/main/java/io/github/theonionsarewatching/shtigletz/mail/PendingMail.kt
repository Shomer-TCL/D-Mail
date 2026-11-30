package io.github.theonionsarewatching.shtigletz.mail

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.theonionsarewatching.shtigletz.db.MailDb
import io.github.theonionsarewatching.shtigletz.security.AccountStore
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Drafts and the Outbox. Both are kept on the phone (MailDb tables
 * "drafts" / "outbox"); their attachments are copied to filesDir/pending so
 * they outlive the cache. Server work runs in WorkManager jobs that wait for
 * a network connection.
 */
object PendingMail {
    const val DRAFTS = "drafts"
    const val OUTBOX = "outbox"
    /** After this many failed tries a mail stays in the Outbox until "Send now". */
    const val MAX_ATTEMPTS = 8

    fun dir(ctx: Context): File = File(ctx.filesDir, "pending").apply { mkdirs() }

    /** Copy a file into the pending dir (unless it is already there). */
    fun keep(ctx: Context, f: File): File {
        val d = dir(ctx)
        if (f.parentFile?.canonicalPath == d.canonicalPath) return f
        val dest = File(d, "${System.nanoTime()}_${f.name}")
        f.copyTo(dest, overwrite = true)
        return dest
    }

    fun deleteFiles(ctx: Context, p: MailDb.Pending) {
        val d = dir(ctx).canonicalPath
        p.files.forEach { pf ->
            val f = File(pf.path)
            if (f.parentFile?.canonicalPath == d) f.delete()
        }
    }

    fun isOnline(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun toMessage(account: MailAccount, p: MailDb.Pending) =
        SmtpService(account).buildMessage(
            to = p.to, cc = p.cc, subject = p.subject, body = p.body,
            attachments = p.files.map { SmtpService.Attachment(File(it.path), it.name, it.mime) },
            inReplyTo = p.inReplyTo, references = p.refs
        )

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /**
     * Send everything in the Outbox once a network is there. [now] = start
     * over at once (after a new mail or "Send now"); otherwise leave a job
     * already waiting alone.
     */
    fun kickOutbox(ctx: Context, now: Boolean = true) {
        val req = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(online)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "outbox", if (now) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req
        )
    }

    /** Copy a saved draft to the server's Drafts folder (best effort). */
    fun syncDraft(ctx: Context, id: Long) {
        val req = OneTimeWorkRequestBuilder<DraftSyncWorker>()
            .setConstraints(online)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .setInputData(workDataOf("id" to id))
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("draft_$id", ExistingWorkPolicy.REPLACE, req)
    }

    /** Remove our server copy of a draft (after it was sent or thrown away). */
    fun deleteServerDraft(ctx: Context, accountId: String, folder: String, uid: Long) {
        if (uid <= 0 || folder.isBlank()) return
        val req = OneTimeWorkRequestBuilder<DraftSyncWorker>()
            .setConstraints(online)
            .setInputData(workDataOf("deleteAccount" to accountId, "deleteFolder" to folder, "deleteUid" to uid))
            .build()
        WorkManager.getInstance(ctx).enqueue(req)
    }

    /** Throw a draft away: row, files and server copy. */
    fun discardDraft(ctx: Context, p: MailDb.Pending) {
        MailDb.get(ctx).deletePending(DRAFTS, p.id)
        deleteFiles(ctx, p)
        deleteServerDraft(ctx, p.accountId, p.serverFolder, p.serverUid)
    }
}

class OutboxWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object {
        /** One sender at a time, so a replaced job can't send the same mail twice. */
        private val lock = Any()
    }

    override fun doWork(): Result = synchronized(lock) { sendAll() }

    private fun sendAll(): Result {
        val ctx = applicationContext
        val db = MailDb.get(ctx)
        var retry = false
        for (listed in db.pendingList(PendingMail.OUTBOX, null).reversed()) { // oldest first
            if (isStopped) return Result.success()
            val p = db.pending(PendingMail.OUTBOX, listed.id) ?: continue // sent or deleted meanwhile
            if (p.attempts >= PendingMail.MAX_ATTEMPTS) continue
            val account = AccountStore.get(ctx, p.accountId)
            if (account == null) {
                db.savePending(PendingMail.OUTBOX, p.copy(lastError = "account removed", attempts = PendingMail.MAX_ATTEMPTS))
                continue
            }
            try {
                val msg = PendingMail.toMessage(account, p)
                javax.mail.Transport.send(msg)
                db.deletePending(PendingMail.OUTBOX, p.id)
                // Copy for the Sent folder only after the send went through,
                // once per mail (the row is gone, so no retry sends it again).
                SentCopy.queue(ctx, account, msg)
                PendingMail.deleteFiles(ctx, p)
            } catch (e: Exception) {
                val tries = p.attempts + 1
                db.savePending(
                    PendingMail.OUTBOX,
                    p.copy(attempts = tries, lastError = (e.message ?: e.javaClass.simpleName).take(200))
                )
                if (tries < PendingMail.MAX_ATTEMPTS) retry = true
            }
        }
        return if (retry) Result.retry() else Result.success()
    }
}

class DraftSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        val delUid = inputData.getLong("deleteUid", -1)
        if (delUid > 0) {
            val account = AccountStore.get(ctx, inputData.getString("deleteAccount")) ?: return Result.success()
            val folder = inputData.getString("deleteFolder") ?: return Result.success()
            return try {
                ImapService(account, folder).deletePermanent(delUid); Result.success()
            } catch (e: Exception) {
                if (runAttemptCount < 3) Result.retry() else Result.success()
            }
        }
        val db = MailDb.get(ctx)
        val id = inputData.getLong("id", 0)
        val p = db.pending(PendingMail.DRAFTS, id) ?: return Result.success()
        val account = AccountStore.get(ctx, p.accountId) ?: return Result.success()
        return try {
            val imap = ImapService(account)
            val folder = p.serverFolder.ifBlank { imap.findDraftsFolder() ?: return Result.success() }
            val uid = imap.saveDraft(PendingMail.toMessage(account, p), folder, p.serverUid)
            // The draft may have been edited or deleted meanwhile; only update if still there.
            val now = db.pending(PendingMail.DRAFTS, id)
            if (now != null) db.savePending(PendingMail.DRAFTS, now.copy(serverUid = uid, serverFolder = folder))
            else if (uid > 0) ImapService(account, folder).deletePermanent(uid)
            Result.success()
        } catch (e: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.success()
        }
    }
}
