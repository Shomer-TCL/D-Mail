package com.shomer.email.mail

import android.content.Context
import android.util.AtomicFile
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
import com.shomer.email.db.MailDb
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import javax.mail.internet.InternetHeaders
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility
import javax.mail.util.SharedFileInputStream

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
    /** Tries per copy; exhausted copies are kept for manual retry. */
    const val MAX_RUNS = 4

    fun dir(ctx: Context): File = File(ctx.filesDir, "sentcopy").apply { mkdirs() }

    /** Durable handoff of the exact, accepted MIME. This never submits to SMTP. */
    fun stageOutbox(ctx: Context, accountId: String, id: Long, raw: File, reviewedRoute: String): Boolean = try {
        val directory = dir(ctx)
        // The accepted record keeps its original SMTP provenance after account edits.
        val marker = if (SmtpRoute.likelyGoogleAutoFiles(reviewedRoute)) "outbox-google-" else "outbox-"
        val dest = File(directory, "${accountId}__${marker}$id.eml")
        // Also recognize a handoff made by an older version before an interrupted row removal.
        val legacy = File(directory, "${accountId}__outbox-$id.eml")
        if (dest.isFile && dest.length() > 0L || legacy.isFile && legacy.length() > 0L) true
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
    } catch (_: Exception) { false }

    data class Status(val pending: Int, val failed: Int, val missingFolder: Int)

    private const val NO_SENT_FOLDER = MAX_RUNS + 1
    private val appendLock = ReentrantLock()
    private val markerLock = Any()

    private fun files(ctx: Context, accountId: String? = null): List<File> =
        dir(ctx).listFiles { file -> file.isFile && file.name.endsWith(".eml") &&
            (accountId == null || file.name.substringBefore("__") == accountId) }
            ?.sortedBy { it.lastModified() }.orEmpty()

    private fun marker(file: File) = AtomicFile(File(file.parentFile, "${file.name}.attempts"))

    private fun attempts(file: File): Int = synchronized(markerLock) {
        runCatching { marker(file).readFully().decodeToString().toInt().coerceAtLeast(0) }.getOrDefault(0)
    }

    private fun writeAttempts(file: File, value: Int) = synchronized(markerLock) {
        val marker = marker(file)
        val output = marker.startWrite()
        try {
            output.write(value.toString().encodeToByteArray())
            marker.finishWrite(output)
        } catch (e: Exception) {
            marker.failWrite(output)
            throw e
        }
    }

    fun status(ctx: Context, accountId: String): Status {
        val a = files(ctx, accountId).map(::attempts)
        return Status(a.count { it < MAX_RUNS }, a.count { it >= MAX_RUNS }, a.count { it == NO_SENT_FOLDER })
    }

    // A filing operation keeps its exact file until the server confirms or it
    // was already filed. An Outbox row is removed only after this file is staged.
    fun count(ctx: Context, accountId: String): Int = checkNotNull(dir(ctx).listFiles { file ->
        file.isFile && file.name.endsWith(".eml") && file.name.substringBefore("__") == accountId
    }).size

    internal data class LocalCopy(
        val name: String, val lastModified: Long, val bytes: Long, val subject: String, val failed: Boolean
    )

    private fun subject(file: File): String = runCatching {
        // Display bounded headers only, never load an attachment or a full MIME body.
        val header = ByteArray(32 * 1024)
        val size = file.inputStream().buffered().use { input ->
            var total = 0
            var previous = -1
            var lineBytes = 0
            while (total < header.size) {
                val next = input.read()
                if (next == -1) break
                header[total++] = next.toByte()
                if (next == 10) {
                    if (lineBytes == 0 || (lineBytes == 1 && previous == 13)) break
                    lineBytes = 0
                } else lineBytes++
                previous = next
            }
            total
        }
        val value = InternetHeaders(ByteArrayInputStream(header, 0, size))
            .getHeader("Subject", null).orEmpty()
        MimeUtility.decodeText(MimeUtility.unfold(value)).take(160).trim()
    }.getOrDefault("")

    internal fun localCopies(ctx: Context, accountId: String): List<LocalCopy> =
        files(ctx, accountId).map { LocalCopy(it.name, it.lastModified(), it.length(), subject(it),
            attempts(it) >= MAX_RUNS) }

    internal enum class Discard { REMOVED, CHANGED, BUSY, FAILED }

    internal fun discardLocalCopy(ctx: Context, accountId: String, selected: LocalCopy): Discard {
        if (appendLock.isHeldByCurrentThread || !appendLock.tryLock()) return Discard.BUSY
        try {
            val file = files(ctx, accountId).singleOrNull {
                it.name == selected.name && it.lastModified() == selected.lastModified &&
                    it.length() == selected.bytes
            } ?: return Discard.CHANGED
            // An accepted Outbox item is still transferring ownership of this
            // file; do not discard/recreate it in that window.
            val queueId = file.name.substringAfter("__").removeSuffix(".eml")
                .takeIf { it.startsWith("outbox-") }?.removePrefix("outbox-")?.removePrefix("google-")?.toLongOrNull()
            if (queueId != null && MailDb.get(ctx).pending("outbox", queueId)?.accountId == accountId)
                return Discard.BUSY
            remove(file)
            return if (file.exists()) Discard.FAILED else Discard.REMOVED
        } finally {
            appendLock.unlock()
        }
    }

    fun hasWaiting(ctx: Context): Boolean = files(ctx).any { attempts(it) < MAX_RUNS }

    fun retryFailed(ctx: Context, accountId: String) {
        resetAttempts(ctx, accountId)
        kick(ctx)
    }

    private fun deleteMarker(file: File) = synchronized(markerLock) { marker(file).delete() }

    internal fun resetAttempts(ctx: Context, accountId: String) = appendLock.withLock {
        files(ctx, accountId).filter { attempts(it) >= MAX_RUNS }.forEach(::deleteMarker)
    }

    private fun remove(file: File) {
        if (file.delete() || !file.exists()) deleteMarker(file)
    }

    fun kick(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<SentCopyWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniqueWork("sentcopy", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    internal fun runOnce(
        ctx: Context,
        stopped: () -> Boolean,
        accountLookup: (String) -> MailAccount? = { AccountStore.get(ctx, it) },
        append: (MailAccount, File) -> ImapService.SentCopy = { account, file ->
            val googleSmtp = file.name.substringAfter("__").startsWith("outbox-google-")
            SharedFileInputStream(file).use { ImapService(account).appendSent(it, googleSmtp) }
        }
    ): Boolean = appendLock.withLock {
        var retry = false
        for (file in files(ctx)) {
            if (stopped()) break
            val previous = attempts(file)
            if (previous >= MAX_RUNS) continue
            val account = try {
                accountLookup(file.name.substringBefore("__"))
            } catch (_: AccountStore.Unavailable) { retry = true; continue }
            if (account == null) {
                // Preserve staged mail if account storage is temporarily unavailable.
                if (runCatching { writeAttempts(file, MAX_RUNS) }.isFailure) retry = true
                continue
            }
            val result = try {
                append(account, file)
            } catch (_: Exception) {
                Log.w(TAG, "Could not save a copy to Sent")
                val next = previous + 1
                if (runCatching { writeAttempts(file, next) }.isFailure || next < MAX_RUNS) retry = true
                continue
            }
            if (result == ImapService.SentCopy.NO_SENT_FOLDER) {
                if (runCatching { writeAttempts(file, NO_SENT_FOLDER) }.isFailure) retry = true
            } else if (result == ImapService.SentCopy.WAIT_FOR_AUTOFILING) {
                val next = previous + 1
                if (runCatching { writeAttempts(file, next) }.isFailure || next < MAX_RUNS) retry = true
            } else {
                remove(file)
                if (file.exists()) retry = true
            }
        }
        retry
    }
}

class SentCopyWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result =
        if (SentCopy.runOnce(applicationContext, stopped = { isStopped })) Result.retry() else Result.success()
}
