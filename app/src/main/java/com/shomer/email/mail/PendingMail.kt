package com.shomer.email.mail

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
import com.shomer.email.db.MailDb
import com.shomer.email.security.AccountStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.mail.AuthenticationFailedException
import com.shomer.email.R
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
    const val MAX_ATTEMPTS = OutboxState.LIMIT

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

    fun freezeAttachment(ctx: Context, file: File): File {
        val bytes = file.length()
        require(file.isFile && bytes in 0..(20L * 1024 * 1024))
        val dest = File.createTempFile("queued-", ".part", dir(ctx))
        try {
            FileOutputStream(dest).use { output ->
                file.inputStream().use { input ->
                    var left = bytes
                    val buffer = ByteArray(16_384)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > left) throw IOException("Attachment changed")
                        output.write(buffer, 0, count)
                        left -= count
                    }
                    check(left == 0L) { "Attachment changed" }
                }
                output.fd.sync()
            }
            return dest
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
    }

    fun mimeFile(ctx: Context, id: Long): File =
        File(File(ctx.filesDir, "outbox-mime").apply { mkdirs() }, "$id.eml")

    fun stageMime(ctx: Context, id: Long, account: MailAccount, p: MailDb.Pending): File {
        val dest = mimeFile(ctx, id)
        if (dest.isFile && dest.length() > 0L) return dest
        val tmp = File.createTempFile("mime-", ".tmp", dest.parentFile!!)
        try {
            FileOutputStream(tmp).use { output ->
                toMessage(account, p).writeTo(output)
                output.fd.sync()
            }
            check(tmp.renameTo(dest))
            return dest
        } finally {
            tmp.delete()
        }
    }

    fun queue(ctx: Context, p: MailDb.Pending, composerToken: String?): MailDb.Enqueued {
        val saved = MailDb.get(ctx).enqueueOutbox(p, composerToken)
        // Scheduling is recoverable and must not turn a committed queue into a UI failure.
        runCatching { scheduleOutboxItem(ctx, saved.id) }
        return saved
    }

    fun scheduleOutboxItem(ctx: Context, id: Long, now: Boolean = false) {
        val req = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(online)
            .setInputData(workDataOf("outboxId" to id))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            if (now) "outbox_now_$id" else "outbox_$id", ExistingWorkPolicy.KEEP, req
        )
    }

    /** Reopen or run an old pre-upgrade worker to repair lost scheduling. */
    fun kickOutbox(ctx: Context) {
        MailDb.get(ctx).pendingList(OUTBOX, null).filter { OutboxState.schedule(it.attempts) }
            .forEach { scheduleOutboxItem(ctx, it.id) }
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
    fun deleteServerDraft(ctx: Context, accountId: String, folder: String, uid: Long, uidValidity: Long) {
        if (uid <= 0 || uidValidity <= 0 || folder.isBlank()) return
        val req = OneTimeWorkRequestBuilder<DraftSyncWorker>()
            .setConstraints(online)
            .setInputData(workDataOf("deleteAccount" to accountId, "deleteFolder" to folder, "deleteUid" to uid, "deleteUidValidity" to uidValidity))
            .build()
        WorkManager.getInstance(ctx).enqueue(req)
    }

    /** Throw a draft away: row, files and server copy. */
    fun discardDraft(ctx: Context, p: MailDb.Pending) {
        val current = MailDb.get(ctx).removeDraft(p.id) ?: return
        deleteFiles(ctx, current)
        deleteServerDraft(ctx, current.accountId, current.serverFolder, current.serverUid, current.serverUidValidity)
    }
}

class OutboxWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object { private val lock = Any() }

    override fun doWork(): Result = synchronized(lock) {
        val id = inputData.getLong("outboxId", 0)
        if (id <= 0) {
            PendingMail.kickOutbox(applicationContext)
            Result.success()
        } else sendOne(id)
    }

    private fun sendOne(id: Long): Result {
        val ctx = applicationContext
        val db = MailDb.get(ctx)
        if (isStopped) return Result.retry()
        var p = db.pending(PendingMail.OUTBOX, id) ?: return Result.success()
        val recovered = OutboxState.restore(p.attempts)
        if (recovered != p.attempts) {
            if (!db.compareOutbox(id, p.attempts, recovered)) return Result.success()
            p = p.copy(attempts = recovered)
        }
        val account = AccountStore.get(ctx, p.accountId)
        if (p.attempts == OutboxState.ACCEPTED) return keepSent(db, p, account)
        if (!OutboxState.ready(p.attempts)) return Result.success()
        val claim = OutboxState.claim(p.attempts)
        val handoff = OutboxState.handoff(p.attempts)
        if (!db.compareOutbox(id, p.attempts, claim)) return Result.success()
        if (account == null) {
            db.compareOutbox(id, claim, OutboxState.LIMIT, ctx.getString(R.string.outbox_error_account))
            return Result.success()
        }
        val raw = try {
            PendingMail.stageMime(ctx, id, account, p)
        } catch (_: Exception) {
            db.compareOutbox(id, claim, OutboxState.LIMIT, ctx.getString(R.string.outbox_error_content))
            return Result.success()
        }
        var started = false
        try {
            val sent = SmtpService(account).submit(raw) {
                (!isStopped && db.compareOutbox(id, claim, handoff)).also { started = it }
            }
            if (!sent) {
                db.compareOutbox(id, claim, p.attempts)
                return Result.retry()
            }
        } catch (error: Exception) {
            val rejection = if (started) SmtpService.rejection(error) else null
            if (started && rejection == null) {
                db.compareOutbox(id, handoff, OutboxState.UNCERTAIN)
                return Result.success()
            }
            val signIn = error is AuthenticationFailedException
            val permanent = rejection != null && rejection >= 500
            val detail = when {
                signIn -> R.string.outbox_error_auth
                permanent -> R.string.outbox_error_rejected
                rejection != null -> R.string.outbox_error_try_later
                else -> R.string.outbox_error_connect
            }
            val attempt = if (signIn || permanent) OutboxState.LIMIT else p.attempts + 1
            db.compareOutbox(id, if (started) handoff else claim, attempt, ctx.getString(detail))
            return if (OutboxState.ready(attempt)) Result.retry() else Result.success()
        }
        if (!db.compareOutbox(id, handoff, OutboxState.ACCEPTED)) return Result.success()
        return keepSent(db, p, account)
    }

    private fun keepSent(db: MailDb, p: MailDb.Pending, account: MailAccount?): Result {
        val ctx = applicationContext
        val raw = PendingMail.mimeFile(ctx, p.id)
        if (account != null && !SentCopy.stageOutbox(ctx, account, p.id, raw)) return Result.retry()
        if (db.removeOutbox(p.id, OutboxState.ACCEPTED)) {
            raw.delete()
            runCatching { PendingMail.deleteFiles(ctx, p) }
        }
        runCatching { SentCopy.kick(ctx) }
        return Result.success()
    }
}

class DraftSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object { private val syncLock = Any() }
    override fun doWork(): Result = synchronized(syncLock) { sync() }

    private fun sync(): Result {
        if (isStopped) return Result.success()
        val ctx = applicationContext
        val delUid = inputData.getLong("deleteUid", -1)
        if (delUid > 0) {
            val account = AccountStore.get(ctx, inputData.getString("deleteAccount")) ?: return Result.success()
            val folder = inputData.getString("deleteFolder") ?: return Result.success()
            val validity = inputData.getLong("deleteUidValidity", 0)
            if (validity <= 0L) return Result.success()
            return try {
                ImapService(account, folder, validity).deletePermanent(delUid)
                Result.success()
            } catch (_: ImapService.MailboxChanged) {
                Result.success()
            } catch (_: ImapService.SafeDeleteUnavailable) {
                Result.success()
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
            val copy = imap.saveDraft(PendingMail.toMessage(account, p), folder,
                p.serverUid, p.serverUidValidity)
            if (copy.uid > 0L && !db.updateDraftCopy(id, folder, copy)) {
                // The draft was sent or removed while APPEND was in flight.
                runCatching { PendingMail.deleteServerDraft(ctx, account.id, folder, copy.uid, copy.uidValidity) }
            }
            Result.success()
        } catch (e: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.success()
        }
    }
}
