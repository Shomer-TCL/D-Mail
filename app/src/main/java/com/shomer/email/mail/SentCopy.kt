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
 * A linked accepted Outbox row retains the readable original until filing
 * proof is durable; older staged-only copies remain independently recoverable.
 * appendSent() checks the exact Message-ID first. A filing failure never
 * resubmits the already-accepted message to SMTP.
 */
object SentCopy {
    private const val TAG = "DMailSent"
    /** Tries per copy; exhausted copies are kept for manual retry. */
    const val MAX_RUNS = 4

    fun dir(ctx: Context): File = File(ctx.filesDir, "sentcopy").apply { mkdirs() }

    /** Durable handoff of the exact, accepted MIME. This never submits to SMTP. */
    fun stageOutbox(ctx: Context, accountId: String, id: Long, raw: File, reviewedRoute: String,
        stillAccepted: () -> Boolean = { true }): Boolean = appendLock.withLock {
        try {
            // Serializes creation with confirmed filing/removal. A stale worker
            // must not recreate a staged file after another worker proved filing.
            if (!stillAccepted()) return@withLock true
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
    }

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

    // Filing keeps the exact staged file and linked row until server confirmation.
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

    private fun queueId(file: File): Long? = file.name.substringAfter("__").removeSuffix(".eml")
        .takeIf { it.startsWith("outbox-") }?.removePrefix("outbox-")?.removePrefix("google-")?.toLongOrNull()

    private fun owner(ctx: Context, file: File): MailDb.OutboxFilingOwner? = queueId(file)?.let {
        MailDb.get(ctx).outboxFilingOwner(it, file.name.substringBefore("__"))
    }

    internal fun localCopies(ctx: Context, accountId: String): List<LocalCopy> =
        files(ctx, accountId).filter { owner(ctx, it) == null }.map { LocalCopy(it.name, it.lastModified(), it.length(), subject(it),
            attempts(it) >= MAX_RUNS) }

    internal fun localCopiesPage(ctx: Context, accountId: String, limit: Int,
        before: Pair<Long, String>?): List<LocalCopy> = files(ctx, accountId)
        .asSequence().filter { owner(ctx, it) == null }
        .filter { before == null || it.lastModified() < before.first ||
            it.lastModified() == before.first && it.name < before.second }
        .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        .take(limit.coerceIn(1, 101)).map {
            LocalCopy(it.name, it.lastModified(), it.length(), subject(it), attempts(it) >= MAX_RUNS)
        }.toList()

    /** Read the exact legacy accepted copy only while no filing/removal can
     * replace it. The callback must consume the file synchronously. */
    internal fun <T> withLocalCopy(ctx: Context, accountId: String, selected: LocalCopy, read: (File) -> T): T? {
        if (!appendLock.tryLock()) return null
        try {
            val file = files(ctx, accountId).singleOrNull {
                it.name == selected.name && it.lastModified() == selected.lastModified && it.length() == selected.bytes
            } ?: return null
            if (owner(ctx, file) != null) return null
            return read(file)
        } finally { appendLock.unlock() }
    }

    /** Arm a durable filing retry only when no append is already in flight. */
    internal fun armOutboxRetry(arm: () -> Boolean): Boolean {
        if (!appendLock.tryLock()) return false
        try { return arm() } finally { appendLock.unlock() }
    }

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
            if (owner(ctx, file) != null) return Discard.BUSY
            remove(file)
            return if (file.exists()) Discard.FAILED else Discard.REMOVED
        } finally {
            appendLock.unlock()
        }
    }

    internal fun retryLocalCopy(ctx: Context, accountId: String, selected: LocalCopy): Boolean {
        if (!appendLock.tryLock()) return false
        try {
            val file = files(ctx, accountId).singleOrNull {
                it.name == selected.name && it.lastModified() == selected.lastModified && it.length() == selected.bytes
            } ?: return false
            if (owner(ctx, file) != null) return false
            deleteMarker(file)
        } finally { appendLock.unlock() }
        runCatching { kick(ctx) }
        return true
    }

    /** No network under this short reset/cleanup interface. The accepted row
     * remains the owner; staged bytes cannot be removed until proof is durable. */
    internal fun resetOutboxAttempts(ctx: Context, accountId: String, id: Long) = appendLock.withLock {
        files(ctx, accountId).filter { queueId(it) == id }.forEach(::deleteMarker)
    }

    internal fun removeVerifiedOutbox(ctx: Context, accountId: String, id: Long): Boolean = appendLock.withLock {
        val copies = files(ctx, accountId).filter { queueId(it) == id }
        copies.forEach(::remove)
        copies.none { it.exists() }
    }

    fun hasWaiting(ctx: Context): Boolean = files(ctx).any {
        attempts(it) < MAX_RUNS && owner(ctx, it)?.attempts.let { phase ->
            phase == null || phase == OutboxState.ACCEPTED
        }
    }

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
            val linked = owner(ctx, file)
            val db = if (linked != null) MailDb.get(ctx) else null
            if (linked?.attempts == OutboxState.VERIFIED_SENT) {
                remove(file)
                if (file.exists()) retry = true
                else runCatching { PendingMail.scheduleOutboxItem(ctx, linked.id, now = true) }
                continue
            }
            // No speculative append of an uncertain/nonaccepted outbox row,
            // nor race with an explicit reset in its owning worker.
            if (linked != null && linked.attempts != OutboxState.ACCEPTED) continue
            val previous = attempts(file)
            if (previous >= MAX_RUNS) continue
            val account = try {
                accountLookup(file.name.substringBefore("__"))
            } catch (_: AccountStore.Unavailable) { retry = true; continue }
            if (account == null) {
                // Preserve staged mail if account storage is temporarily unavailable.
                if (runCatching { writeAttempts(file, MAX_RUNS) }.isFailure) retry = true
                if (linked != null) db?.compareOutbox(linked.id, OutboxState.ACCEPTED, OutboxState.ACCEPTED,
                    ctx.getString(com.shomer.email.R.string.outbox_error_account))
                continue
            }
            if (linked != null && !SmtpRoute.matches(linked.smtpRoute, SmtpRoute.from(account))) {
                db?.compareOutbox(linked.id, OutboxState.ACCEPTED, OutboxState.ACCEPTED,
                    ctx.getString(com.shomer.email.R.string.outbox_error_route_changed))
                if (runCatching { writeAttempts(file, MAX_RUNS) }.isFailure) retry = true
                continue
            }
            val result = try {
                append(account, file)
            } catch (_: Exception) {
                Log.w(TAG, "Could not save a copy to Sent")
                val next = previous + 1
                if (runCatching { writeAttempts(file, next) }.isFailure || next < MAX_RUNS) retry = true
                if (linked != null) db?.compareOutbox(linked.id, OutboxState.ACCEPTED, OutboxState.ACCEPTED,
                    ctx.getString(com.shomer.email.R.string.outbox_filing_failed))
                continue
            }
            if (result == ImapService.SentCopy.NO_SENT_FOLDER) {
                if (runCatching { writeAttempts(file, NO_SENT_FOLDER) }.isFailure) retry = true
                if (linked != null) db?.compareOutbox(linked.id, OutboxState.ACCEPTED, OutboxState.ACCEPTED,
                    ctx.getString(com.shomer.email.R.string.outbox_filing_missing))
            } else if (result == ImapService.SentCopy.WAIT_FOR_AUTOFILING) {
                val next = previous + 1
                if (runCatching { writeAttempts(file, next) }.isFailure || next < MAX_RUNS) retry = true
                if (linked != null) db?.compareOutbox(linked.id, OutboxState.ACCEPTED, OutboxState.ACCEPTED,
                    ctx.getString(com.shomer.email.R.string.outbox_filing_waiting))
            } else {
                // Persist the accepted row's proof first; restart can only
                // clean up, never recreate an already-confirmed Sent copy.
                if (linked != null && db?.compareOutbox(linked.id, OutboxState.ACCEPTED, OutboxState.VERIFIED_SENT) != true) {
                    retry = true
                    continue
                }
                remove(file)
                if (file.exists()) retry = true
                if (linked != null) runCatching { PendingMail.scheduleOutboxItem(ctx, linked.id, now = true) }
            }
        }
        retry
    }
}

class SentCopyWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result =
        if (SentCopy.runOnce(applicationContext, stopped = { isStopped })) Result.retry() else Result.success()
}
