package com.shomer.email.mail

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.shomer.email.security.AccountStore
import java.io.File
import java.util.concurrent.TimeUnit
import javax.mail.internet.MimeMessage

/**
 * Copies of sent mail waiting to go into the account's IMAP Sent folder.
 * Each mail sent by SMTP is written once to filesDir/sentcopy as
 * "<accountId>__<n>.eml"; the worker appends it and then deletes the file.
 * The file is the per-message record: one file = at most one copy, and
 * appendSent() also checks the Sent folder for the Message-ID first, so a
 * retry after a lost answer can't add a second copy. A failure here never
 * touches the send itself, which already went.
 */
object SentCopy {
    private const val TAG = "DMailSent"
    /** Tries per copy; after the last failed one the copy is dropped (logged). */
    const val MAX_RUNS = 4

    fun dir(ctx: Context): File = File(ctx.filesDir, "sentcopy").apply { mkdirs() }

    /** Durable handoff of the exact, accepted MIME. This never submits to SMTP. */
    fun stageOutbox(ctx: Context, account: MailAccount, id: Long, raw: File): Boolean = try {
        if (isGmailHost(account.imapHost)) true
        else {
            val directory = dir(ctx)
            val dest = File(directory, "${account.id}__outbox-$id.eml")
            if (dest.isFile && dest.length() > 0L) true
            else {
                val tmp = File.createTempFile("sent-", ".tmp", directory)
                try {
                    raw.inputStream().use { input ->
                        java.io.FileOutputStream(tmp).use { out ->
                            input.copyTo(out)
                            out.fd.sync()
                        }
                    }
                    tmp.length() > 0L && tmp.renameTo(dest)
                } finally { tmp.delete() }
            }
        }
    } catch (_: Exception) { false }

    /** Call right after a successful SMTP send. Never throws. */
    fun queue(ctx: Context, account: MailAccount, msg: MimeMessage) {
        try {
            // Gmail by host: nothing to do (Workspace is caught by CAPABILITY in the worker).
            if (isGmailHost(account.imapHost)) return
            val d = dir(ctx)
            val tmp = File(d, "${account.id}__${System.nanoTime()}.tmp")
            tmp.outputStream().use { msg.writeTo(it) }
            tmp.renameTo(File(d, tmp.name.removeSuffix(".tmp") + ".eml"))
            kick(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "could not keep a copy for Sent: ${e.message}")
        }
    }

    fun hasWaiting(ctx: Context): Boolean =
        dir(ctx).listFiles { f -> f.name.endsWith(".eml") }?.isNotEmpty() == true

    fun kick(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<SentCopyWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniqueWork("sentcopy", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    internal fun runOnce(ctx: Context, lastTry: Boolean): Boolean {
        var retry = false
        val files = dir(ctx).listFiles { f -> f.name.endsWith(".eml") }?.sortedBy { it.name } ?: return false
        for (f in files) {
            val accountId = f.name.substringBefore("__")
            val account = AccountStore.get(ctx, accountId)
            if (account == null) { f.delete(); continue }
            try {
                val r = ImapService(account).appendSent(f.readBytes())
                Log.i(TAG, "sent copy: $r")
                f.delete()
            } catch (e: Exception) {
                Log.w(TAG, "append to Sent failed: ${e.message}")
                if (lastTry) f.delete() else retry = true
            }
        }
        return retry
    }
}

class SentCopyWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object { private val lock = Any() }

    override fun doWork(): Result = synchronized(lock) {
        val lastTry = runAttemptCount + 1 >= SentCopy.MAX_RUNS
        if (SentCopy.runOnce(applicationContext, lastTry)) Result.retry() else Result.success()
    }
}
