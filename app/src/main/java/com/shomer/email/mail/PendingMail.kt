package com.shomer.email.mail

import com.shomer.email.ui.showWithSoftKeys
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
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
            if (f.parentFile?.canonicalPath == d) ComposerJournal.deletePendingFile(f)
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
            inReplyTo = p.inReplyTo, references = p.refs,
            // Old queued mail was reviewed with only the mailbox address.
            includeSenderName = p.smtpRoute.isBlank() || SmtpRoute.hasNamedSender(p.smtpRoute)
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

    fun queue(ctx: Context, p: MailDb.Pending, composerToken: String?,
        expectedDraft: MailDb.Pending? = null, expectedRoute: String? = null): MailDb.Enqueued {
        MailPartLimits.requireOutgoingCount(p.files.size)
        val live = checkNotNull(AccountStore.get(ctx, p.accountId)) { "Sending account unavailable" }
        val currentRoute = SmtpRoute.from(live)
        check(expectedRoute == null || expectedRoute == currentRoute) { "Sending account settings changed" }
        val saved = AccountRemoval.enqueue(ctx, p.copy(smtpRoute = expectedRoute ?: currentRoute), composerToken, expectedDraft)
        // Scheduling is recoverable and must not turn a committed queue into a UI failure.
        runCatching { scheduleOutboxItem(ctx, saved.id) }
        saved.replaced?.let { runCatching { syncDraft(ctx, it.id) } }
        return saved
    }

    /** Explicitly confirmed, exact source/account-bound unsubscribe; no composer or SMTP shortcut. */
    internal fun queueUnsubscribe(ctx: Context, account: MailAccount, source: MailDb.CachedMessage,
        request: ListUnsubscribe.Request): Long? {
        // Validate the visible sender identity by the same routine used for normal MIME.
        SenderIdentity.address(account)
        val queued = AccountRemoval.withCurrentAccount(ctx, account) {
            MailDb.get(ctx).enqueueUnsubscribe(account, source, request) ?: 0L
        } ?: error("Sending account changed")
        if (queued == 0L) return null
        runCatching { scheduleOutboxItem(ctx, queued) }
        return queued
    }

    internal fun retryUncertain(ctx: Context, expected: MailDb.Pending): Boolean {
        val account = AccountStore.get(ctx, expected.accountId) ?: return false
        val armed = AccountRemoval.withCurrentAccount(ctx, account) {
            MailDb.get(ctx).armUncertainRetry(expected, SmtpRoute.from(account))
        } == true
        if (!armed) return false
        runCatching { scheduleOutboxItem(ctx, expected.id, now = true) }
        return true
    }

    /** Pause only this exact unsent/pre-handoff operation, keeping all original content.
     * A manual uncertain retry returns to UNCERTAIN, not falsely to undelivered. */
    internal fun cancel(ctx: Context, expected: MailDb.Pending): Boolean =
        MailDb.get(ctx).cancelOutbox(expected)

    internal fun retryUnsent(ctx: Context, expected: MailDb.Pending): Boolean {
        val current = AccountStore.get(ctx, expected.accountId) ?: return false
        val armed = AccountRemoval.withCurrentAccount(ctx, current) {
            MailDb.get(ctx).retryUnsent(expected, SmtpRoute.from(current))
        } == true
        if (armed) runCatching { scheduleOutboxItem(ctx, expected.id, now = true) }
        return armed
    }

    internal fun checkUncertain(ctx: Context, expected: MailDb.Pending): Boolean {
        val armed = AccountRemoval.withCurrentAccount(ctx, expected.accountId) {
            MailDb.get(ctx).requestSentCheck(expected)
        } == true
        if (armed) runCatching { scheduleOutboxItem(ctx, expected.id, now = true) }
        return armed
    }

    internal fun retryAcceptedFiling(ctx: Context, expected: MailDb.Pending): Boolean {
        val armed = SentCopy.armOutboxRetry {
            AccountRemoval.withCurrentAccount(ctx, expected.accountId) {
                MailDb.get(ctx).retryAcceptedFiling(expected)
            } == true
        }
        if (armed) runCatching { scheduleOutboxItem(ctx, expected.id, now = true) }
        return armed
    }

    fun scheduleOutboxItem(ctx: Context, id: Long, now: Boolean = false): androidx.work.Operation {
        val req = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(online)
            .setInputData(workDataOf("outboxId" to id))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        return WorkManager.getInstance(ctx).enqueueUniqueWork(
            if (now) "outbox_now_$id" else "outbox_$id", ExistingWorkPolicy.KEEP, req
        )
    }

    /** Reopen or run an old pre-upgrade worker to repair lost scheduling. */
    fun kickOutbox(ctx: Context, accountId: String? = null) {
        val db = MailDb.get(ctx)
        var before: Pair<Long, Long>? = null
        do {
            val page = db.schedulableOutbox(accountId, 50, before)
            for (row in page) if (OutboxState.schedule(row.attempts)) {
                if (accountId != null) scheduleOutboxItem(ctx, row.id)
                else scheduleOutboxItem(ctx, row.id).result.get(20, TimeUnit.SECONDS)
            }
            before = page.lastOrNull()?.let { it.updatedMillis to it.id }
        } while (before != null && page.size == 50)
    }

    /** The database is the source of truth if a process stops between commit and enqueue. */
    fun startRepair(ctx: Context) {
        val work = WorkManager.getInstance(ctx)
        work.enqueueUniquePeriodicWork("dmail-outbox-repair-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<OutboxRepairWorker>(15, TimeUnit.MINUTES).setConstraints(online).build())
        work.enqueueUniqueWork("dmail-outbox-repair-startup", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<OutboxRepairWorker>().setConstraints(online).build())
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

    fun showDraftSyncStatus(ctx: androidx.appcompat.app.AppCompatActivity, accountId: String,
        before: Pair<Long, Long>? = null) {
        ctx.lifecycleScope.launch {
            val db = MailDb.get(ctx)
            val (drafts, cleanup) = withContext(Dispatchers.IO) {
                db.pendingLabels(DRAFTS, accountId, 25, before) to
                    (before == null && db.draftCleanup(accountId, 1).isNotEmpty())
            }
            if (ctx.isFinishing || !ctx.hasWindowFocus() ||
                !ctx.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@launch
            if (drafts.isEmpty() && !cleanup) {
                android.widget.Toast.makeText(ctx, R.string.drafts_none, android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }
            val labels = ArrayList<Pair<String, () -> Unit>>()
            if (cleanup) labels += ctx.getString(R.string.draft_cleanup_title) to {
                showDraftCleanup(ctx, accountId)
            }
            val page = drafts.take(24)
            for (draft in page) {
                val subject = draft.subject.ifBlank { ctx.getString(R.string.draft_sync_no_subject) }
                labels += subject to {
                    ctx.lifecycleScope.launch {
                        val state = withContext(Dispatchers.IO) {
                            val p = db.pending(DRAFTS, draft.id)
                            val entry = runCatching { DraftMirrorJournal(ctx).get(draft.id) }.getOrNull()
                            when {
                                p == null || p.accountId != accountId -> R.string.draft_changed_refresh
                                p.tooLarge -> R.string.pending_mail_too_large
                                entry?.status == DraftMirrorJournal.SYNCED &&
                                    entry.version == DraftMirrorJournal.version(p) -> R.string.draft_sync_synced
                                entry?.status == DraftMirrorJournal.NO_FOLDER -> R.string.draft_sync_no_folder
                                entry?.status == DraftMirrorJournal.NO_SAFE_DELETE -> R.string.draft_sync_unsafe_delete
                                entry?.status == DraftMirrorJournal.ACCOUNT -> R.string.draft_sync_sign_in
                                entry?.status == DraftMirrorJournal.FAILED -> R.string.draft_sync_failed
                                entry?.staged == true -> R.string.draft_sync_unconfirmed
                                else -> R.string.draft_sync_pending
                            }
                        }
                        if (ctx.isFinishing || !ctx.hasWindowFocus() ||
                            !ctx.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@launch
                        val detail = AlertDialog.Builder(ctx).setTitle(subject).setMessage(state)
                            .setNegativeButton(android.R.string.cancel, null)
                        if (state !in setOf(R.string.draft_sync_synced, R.string.draft_changed_refresh,
                            R.string.pending_mail_too_large)) {
                            detail.setPositiveButton(R.string.draft_sync_retry) { _, _ ->
                                runCatching { syncDraft(ctx, draft.id) }.onFailure {
                                    android.widget.Toast.makeText(ctx, R.string.draft_sync_failed,
                                        android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        detail.showWithSoftKeys()
                    }
                }
            }
            if (drafts.size > 24) labels += ctx.getString(R.string.pending_more) to {
                page.last().let { showDraftSyncStatus(ctx, accountId, it.updatedMillis to it.id) }
            }
            AlertDialog.Builder(ctx).setTitle(R.string.draft_sync_menu)
                .setItems(labels.map { it.first }.toTypedArray()) { _, i -> labels[i].second() }
                .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        }
    }

    internal fun showDraftCleanup(ctx: androidx.appcompat.app.AppCompatActivity, accountId: String) {
        ctx.lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) { MailDb.get(ctx).draftCleanup(accountId, 30) }
            if (ctx.isFinishing || !ctx.hasWindowFocus() ||
                !ctx.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@launch
            if (rows.isEmpty()) {
                android.widget.Toast.makeText(ctx, R.string.draft_cleanup_none, android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }
            val details = rows.map { item ->
                val status = when (item.status) {
                    DraftMirrorJournal.GENERATION_CHANGED -> R.string.draft_cleanup_generation
                    DraftMirrorJournal.UNCONFIRMED -> R.string.draft_cleanup_unconfirmed
                    DraftMirrorJournal.NO_SAFE_DELETE -> R.string.draft_sync_unsafe_delete
                    DraftMirrorJournal.ACCOUNT -> R.string.draft_sync_sign_in
                    DraftMirrorJournal.FAILED -> R.string.draft_sync_failed
                    else -> R.string.draft_cleanup_waiting
                }
                "${item.folder.take(80)}: ${ctx.getString(status)}"
            }.distinct().joinToString("\n")
            AlertDialog.Builder(ctx).setTitle(R.string.draft_cleanup_title)
                .setMessage(ctx.getString(R.string.draft_cleanup_detail) + "\n\n" + details)
                .setPositiveButton(R.string.draft_cleanup_retry) { _, _ ->
                    ctx.lifecycleScope.launch(Dispatchers.IO) {
                        MailDb.get(ctx).retryDraftCleanup(accountId)
                        runCatching { scheduleDraftCleanup(ctx) }
                    }
                }
                .apply {
                    if (rows.isNotEmpty()) setNeutralButton(R.string.draft_cleanup_forget) { _, _ ->
                        val confirm = AlertDialog.Builder(ctx).setTitle(R.string.draft_cleanup_forget)
                            .setMessage(R.string.draft_cleanup_forget_confirm)
                            .setPositiveButton(R.string.draft_cleanup_forget) { _, _ ->
                                ctx.lifecycleScope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching { synchronized(draftWorkerLock) {
                                            MailDb.get(ctx).dismissDraftCleanup(rows)
                                        } }
                                    }
                                    if (result.isSuccess) showDraftCleanup(ctx, accountId)
                                    else android.widget.Toast.makeText(ctx, R.string.action_failed,
                                        android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
                        confirm.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).apply {
                            isFocusableInTouchMode = true
                            requestFocus()
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        }
    }

    /** Save the exact old target even if enqueue fails. No UID is used across generations. */
    fun deleteServerDraft(ctx: Context, accountId: String, folder: String, uid: Long, uidValidity: Long) {
        if (uid <= 0 || uidValidity <= 0 || folder.isBlank()) return
        MailDb.get(ctx).rememberDraftCleanup(MailDb.DraftCleanup(accountId, folder, uidValidity, uid))
        scheduleDraftCleanup(ctx)
    }

    internal fun scheduleDraftCleanup(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniqueWork("dmail-draft-cleanup", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DraftCleanupWorker>().setConstraints(online).build())
    }

    /** Throw a draft away: row, files and server copy. */
    fun discardDraft(ctx: Context, p: MailDb.Pending): Boolean {
        val current = MailDb.get(ctx).removeDraft(p.id, p) ?: return false
        runCatching { deleteFiles(ctx, current) }
        runCatching { deleteServerDraft(ctx, current.accountId, current.serverFolder, current.serverUid, current.serverUidValidity) }
        runCatching { syncDraft(ctx, current.id) }
        return true
    }
}

class OutboxRepairWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = try {
        PendingMail.kickOutbox(applicationContext)
        if (MailDb.get(applicationContext).draftCleanup(null, 1, waitingOnly = true).isNotEmpty()) {
            PendingMail.scheduleDraftCleanup(applicationContext)
        }
        if (SentCopy.hasWaiting(applicationContext)) SentCopy.kick(applicationContext)
        Result.success()
    } catch (_: Exception) { Result.retry() }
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
        val restored = OutboxState.restore(p.attempts)
        // A process stop after claiming a manual retry or starting SMTP must
        // not release a fresh SMTP attempt. Recover into a durable read-only check.
        val recovered = if (restored == OutboxState.UNCERTAIN && restored != p.attempts)
            OutboxState.VERIFY_PENDING else restored
        if (recovered != p.attempts) {
            if (!db.compareOutbox(id, p.attempts, recovered)) return Result.success()
            p = p.copy(attempts = recovered)
        }
        if (p.attempts in listOf(OutboxState.ACCEPTED, OutboxState.ACCEPTED_RETRY, OutboxState.VERIFIED_SENT)) return keepSent(db, p,
            runCatching { AccountStore.get(ctx, p.accountId) }.getOrNull())
        if (p.attempts == OutboxState.VERIFY_PENDING) return reconcileUncertain(db, p)
        if (!OutboxState.ready(p.attempts)) return Result.success()
        val account = try {
            AccountStore.get(ctx, p.accountId)
        } catch (_: AccountStore.Unavailable) { return Result.retry() }
        val manual = OutboxState.isManual(p.attempts)
        val claim = OutboxState.claim(p.attempts)
        val handoff = OutboxState.handoff(p.attempts)
        if (!db.compareOutbox(id, p.attempts, claim)) return Result.success()
        val blocked = when {
            p.tooLarge -> R.string.pending_mail_too_large
            account == null -> R.string.outbox_error_account
            p.smtpRoute.isBlank() -> R.string.outbox_error_route_legacy
            !SmtpRoute.matches(p.smtpRoute, SmtpRoute.from(account)) -> R.string.outbox_error_route_changed
            else -> null
        }
        if (blocked != null) {
            db.compareOutbox(id, claim, OutboxState.blocked(p.attempts), ctx.getString(blocked))
            return Result.success()
        }
        checkNotNull(account)
        val raw = try {
            if (manual) {
                // Never mint a different Message-ID after an uncertain SMTP attempt.
                PendingMail.mimeFile(ctx, id).also {
                    check(it.isFile && it.length() > 0L)
                    // A missing/malformed identity must never silently turn a
                    // potentially delivered operation into a fresh message.
                    javax.mail.util.SharedFileInputStream(it).use { stream ->
                        val message = javax.mail.internet.MimeMessage(
                            javax.mail.Session.getInstance(java.util.Properties()), stream)
                        check(SentMessageIdentity.expected(message.getHeader("Message-ID")) != null)
                    }
                }
            } else PendingMail.stageMime(ctx, id, account, p)
        } catch (_: Exception) {
            db.compareOutbox(id, claim, OutboxState.blocked(p.attempts), ctx.getString(R.string.outbox_error_content))
            return Result.success()
        }
        if (manual) {
            // Do not send again if the original exact Message-ID already exists
            // in Sent. The explicit duplicate-warning authorization is required
            // for the remaining (not proven absent from delivery) cases.
            val evidence = checkSent(account, raw)
            if (evidence == SentMessageIdentity.Result.PRESENT) {
                if (commitSentEvidence(db, p, claim, account)) {
                    return keepSent(db, p.copy(attempts = OutboxState.VERIFIED_SENT), account)
                }
                // Cancellation/account changes cannot fall through to SMTP.
                db.compareOutbox(id, claim, OutboxState.UNCERTAIN)
                return Result.success()
            }
        }
        var started = false
        try {
            val sent = SmtpService(account).submit(raw) {
                val live = AccountStore.get(ctx, p.accountId)
                (!isStopped && live != null && (!manual || live == account) &&
                    SmtpRoute.matches(p.smtpRoute, SmtpRoute.from(live)) &&
                    db.compareOutbox(id, claim, handoff)).also { started = it }
            }
            if (!sent) {
                val changed = AccountStore.get(ctx, p.accountId)?.let {
                    !SmtpRoute.matches(p.smtpRoute, SmtpRoute.from(it))
                } ?: true
                db.compareOutbox(id, claim, when {
                    manual -> OutboxState.UNCERTAIN
                    changed -> OutboxState.LIMIT
                    else -> p.attempts
                }, if (changed) ctx.getString(R.string.outbox_error_route_changed) else "")
                return if (changed || manual) Result.success() else Result.retry()
            }
        } catch (error: Exception) {
            if (!started && error is AccountStore.Unavailable) {
                db.compareOutbox(id, claim, if (manual) OutboxState.UNCERTAIN else p.attempts, p.lastError)
                return if (manual) Result.success() else Result.retry()
            }
            val rejection = if (started) SmtpService.rejection(error) else null
            if (started && rejection == null) {
                // Persist a read-only lookup request before making any more
                // network calls. On interruption it remains repairable.
                if (db.compareOutbox(id, handoff, OutboxState.VERIFY_PENDING))
                    return reconcileUncertain(db, p.copy(attempts = OutboxState.VERIFY_PENDING))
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
            val attempt = OutboxState.failed(p.attempts, signIn || permanent)
            db.compareOutbox(id, if (started) handoff else claim, attempt, ctx.getString(detail))
            return if (OutboxState.ready(attempt)) Result.retry() else Result.success()
        }
        if (!db.acceptOutbox(p, handoff, account)) return Result.success()
        return keepSent(db, p.copy(attempts = OutboxState.ACCEPTED), account)
    }

    private fun checkSent(account: MailAccount, raw: File): SentMessageIdentity.Result =
        if (!raw.isFile || raw.length() <= 0L) SentMessageIdentity.Result.UNVERIFIED
        else runCatching {
            javax.mail.util.SharedFileInputStream(raw).use { ImapService(account).verifySent(it) }
        }.getOrDefault(SentMessageIdentity.Result.UNVERIFIED)

    private fun commitSentEvidence(db: MailDb, p: MailDb.Pending, phase: Int, account: MailAccount): Boolean =
        !isStopped && AccountRemoval.withCurrentAccount(applicationContext, account) {
            db.confirmSentOutbox(p, phase, account)
        } == true

    private fun reconcileUncertain(db: MailDb, p: MailDb.Pending): Result {
        if (isStopped) return Result.retry()
        val ctx = applicationContext
        val account = try { AccountStore.get(ctx, p.accountId) }
        catch (_: AccountStore.Unavailable) { return Result.retry() }
        val evidence = if (account != null && p.smtpRoute.isNotBlank() &&
            SmtpRoute.matches(p.smtpRoute, SmtpRoute.from(account)))
            checkSent(account, PendingMail.mimeFile(ctx, p.id))
        else SentMessageIdentity.Result.UNVERIFIED
        if (isStopped) return Result.retry()
        if (evidence == SentMessageIdentity.Result.PRESENT && account != null &&
            commitSentEvidence(db, p, OutboxState.VERIFY_PENDING, account)) {
            return keepSent(db, p.copy(attempts = OutboxState.VERIFIED_SENT), account)
        }
        // An absent/missing/ambiguous Sent copy never proves non-delivery.
        db.compareOutbox(p.id, OutboxState.VERIFY_PENDING, OutboxState.UNCERTAIN,
            ctx.getString(if (evidence == SentMessageIdentity.Result.ABSENT) R.string.outbox_sent_not_found
                else R.string.outbox_sent_check_failed))
        return Result.success()
    }

    private fun keepSent(db: MailDb, p: MailDb.Pending, account: MailAccount?): Result {
        val ctx = applicationContext
        // A flag failure is not an SMTP failure. Never resubmit an accepted email.
        // The exact local response receipt is already durable, including unsupported servers.
        if (account != null) runCatching {
            val origin = ResponseOrigin.decode(p.responseOrigin)
            val current = AccountStore.get(ctx, p.accountId)
            if (origin != null && current != null && origin.matches(current) &&
                db.mailboxUidValidity(current.id, origin.folder) == origin.generation)
                ImapService(current, origin.folder, origin.generation).markResponse(origin.uid, origin.forwarded)
        }
        val raw = PendingMail.mimeFile(ctx, p.id)
        if (p.attempts == OutboxState.VERIFIED_SENT) {
            if (!SentCopy.removeVerifiedOutbox(ctx, p.accountId, p.id)) return Result.retry()
            if (db.removeOutbox(p.id, OutboxState.VERIFIED_SENT)) {
                raw.delete()
                runCatching { PendingMail.deleteFiles(ctx, p) }
            }
            return Result.success()
        }
        // Even accepted rows can encounter missing credentials or files after a crash.
        // Never convert this recovery problem to deletion or another SMTP submission.
        if (!SentCopy.stageOutbox(ctx, p.accountId, p.id, raw, p.smtpRoute) {
                db.outboxFilingOwner(p.id, p.accountId)?.attempts in listOf(OutboxState.ACCEPTED, OutboxState.ACCEPTED_RETRY)
            }) {
            db.compareOutbox(p.id, p.attempts, p.attempts,
                ctx.getString(if (account == null) R.string.outbox_error_account else R.string.outbox_error_content))
            return if (runAttemptCount < 3) Result.retry() else Result.success()
        }
        if (p.attempts == OutboxState.ACCEPTED_RETRY) {
            SentCopy.resetOutboxAttempts(ctx, p.accountId, p.id)
            db.compareOutbox(p.id, OutboxState.ACCEPTED_RETRY, OutboxState.ACCEPTED)
        }
        // Keep the readable, exact original row until SentCopy records filing
        // proof. A staged durable copy on its own is not filing success.
        if (SentCopy.hasWaiting(ctx)) runCatching { SentCopy.kick(ctx) }
        return Result.success()
    }
}

class DraftCleanupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = synchronized(draftWorkerLock) {
        val ctx = applicationContext
        val db = MailDb.get(ctx)
        val page = db.draftCleanup(null, 20, waitingOnly = true)
        var retry = false
        for (item in page) {
            if (isStopped) return@synchronized Result.retry()
            val account = try {
                AccountStore.get(ctx, item.accountId)
            } catch (_: AccountStore.Unavailable) { retry = true; continue }
            if (account == null) {
                db.updateDraftCleanup(item, DraftMirrorJournal.ACCOUNT)
                continue
            }
            val status = try {
                val imap = ImapService(account, item.folder, item.validity)
                val uid = if (item.uid > 0L) item.uid else
                    imap.findDraftCopy(item.messageId)?.uid ?: throw ImapService.DraftCopyUnconfirmed()
                imap.removeDraftCopy(uid)
                null
            } catch (_: ImapService.MailboxChanged) {
                DraftMirrorJournal.GENERATION_CHANGED
            } catch (_: ImapService.SafeDeleteUnavailable) {
                DraftMirrorJournal.NO_SAFE_DELETE
            } catch (_: AuthenticationFailedException) {
                DraftMirrorJournal.ACCOUNT
            } catch (_: Exception) {
                if (runAttemptCount < 3) { retry = true; continue }
                DraftMirrorJournal.FAILED
            }
            db.updateDraftCleanup(item, status)
        }
        if (retry || db.draftCleanup(null, 1, waitingOnly = true).isNotEmpty()) Result.retry() else Result.success()
    }
}

private val draftWorkerLock = Any()

class DraftSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = synchronized(draftWorkerLock) { sync() }

    private fun sync(): Result {
        if (isStopped) return Result.success()
        val ctx = applicationContext
        val delUid = inputData.getLong("deleteUid", -1)
        if (delUid > 0) {
            val accountId = inputData.getString("deleteAccount") ?: return Result.success()
            val folder = inputData.getString("deleteFolder") ?: return Result.success()
            val validity = inputData.getLong("deleteUidValidity", 0)
            return try {
                PendingMail.deleteServerDraft(ctx, accountId, folder, delUid, validity)
                Result.success()
            } catch (_: Exception) { Result.retry() }
        }
        val db = MailDb.get(ctx)
        val id = inputData.getLong("id", 0)
        if (id <= 0L) return Result.success()
        val journal = DraftMirrorJournal(ctx)
        val p = db.pending(PendingMail.DRAFTS, id)
        var entry = journal.get(id)
        val accountId = p?.accountId ?: entry?.account ?: return Result.success()
        if (p?.tooLarge == true) return Result.success()
        val version = p?.let { DraftMirrorJournal.version(it) } ?: entry?.version.orEmpty()
        fun status(value: String) {
            val old = entry ?: DraftMirrorJournal.Entry(accountId, version)
            journal.put(id, old.copy(status = value))
        }
        val account = try {
            AccountStore.get(ctx, accountId)
        } catch (_: AccountStore.Unavailable) { return Result.retry() }
        if (account == null) {
            status(DraftMirrorJournal.ACCOUNT)
            return Result.success()
        }
        return try {
            if (entry?.account != null && entry?.account != account.id) {
                status(DraftMirrorJournal.ACCOUNT)
                return Result.success()
            }
            if (entry?.staged != true && p == null) {
                journal.clear(id)
                return Result.success()
            }
            if (entry?.status == DraftMirrorJournal.SYNCED && entry?.version == version &&
                entry?.staged != true) return Result.success()

            val staged = entry?.takeIf { it.staged }
            // For a new APPEND re-discover only a dedicated Drafts folder. A legacy fuzzy
            // path may be used only to resolve an already-started operation, never new mail.
            val folder = staged?.folder ?: ImapService(account).findDraftsFolder()
            if (folder == null) {
                status(DraftMirrorJournal.NO_FOLDER)
                return Result.success()
            }
            val old = p?.takeIf { it.serverUid > 0 && it.serverUidValidity > 0 && it.serverFolder == folder }
                ?.let { ImapService.DraftCopy(it.serverUid, it.serverUidValidity) }
            val copy = if (staged != null) {
                val target = ImapService(account, folder, staged.validity)
                val found = if (staged.uid > 0) target.knownDraftCopy(staged.uid)
                    else target.findDraftCopy(staged.messageId)
                if (p == null && found == null) {
                    db.rememberDraftCleanup(MailDb.DraftCleanup(account.id, folder, staged.validity,
                        staged.uid, DraftMirrorJournal.UNCONFIRMED, staged.messageId))
                    journal.clear(id)
                    return Result.success()
                }
                DraftMirrorJournal.reconcile(staged, found)
            } else {
                checkNotNull(p)
                val msg = PendingMail.toMessage(account, p)
                val token = DraftMirrorJournal.token()
                ImapService(account, folder).appendDraftCopy(msg, token, old) { validity ->
                    check(!isStopped && AccountStore.get(ctx, account.id) == account &&
                        db.pending(PendingMail.DRAFTS, id)?.let { DraftMirrorJournal.version(it) } == version) {
                        "Draft sync interrupted"
                    }
                    val operation = DraftMirrorJournal.Entry(account.id, version, folder, token, validity)
                    journal.put(id, operation)
                    entry = operation
                }
            }
            val confirmed = checkNotNull(entry).copy(uid = copy.uid, validity = copy.uidValidity)
            journal.put(id, confirmed)
            entry = confirmed

            // Hand old/removed copies to an exact persistent cleanup record before
            // advancing the journal. A failure in cleanup cannot strand a new revision.
            if (p != null && p.serverUid > 0 && p.serverUidValidity > 0 && p.serverFolder.isNotBlank() &&
                (p.serverFolder != folder || p.serverUid != copy.uid || p.serverUidValidity != copy.uidValidity)) {
                db.rememberDraftCleanup(MailDb.DraftCleanup(account.id, p.serverFolder, p.serverUidValidity, p.serverUid))
            }
            // If Send/Delete already handed off a copy, retain a cleanup record for this append as well.
            if (p == null || !db.updateDraftCopy(id, folder, copy)) {
                db.rememberDraftCleanup(MailDb.DraftCleanup(account.id, folder, copy.uidValidity, copy.uid))
                journal.clear(id)
            } else {
                journal.put(id, DraftMirrorJournal.Entry(account.id, confirmed.version,
                    status = DraftMirrorJournal.SYNCED))
            }
            runCatching { PendingMail.scheduleDraftCleanup(ctx) }
            val latest = db.pending(PendingMail.DRAFTS, id)
            if (latest != null && DraftMirrorJournal.version(latest) != confirmed.version) Result.retry()
            else Result.success()
        } catch (_: ImapService.SafeDeleteUnavailable) {
            status(DraftMirrorJournal.NO_SAFE_DELETE)
            Result.success()
        } catch (_: AccountStore.Unavailable) {
            Result.retry()
        } catch (_: AuthenticationFailedException) {
            status(DraftMirrorJournal.ACCOUNT)
            Result.success()
        } catch (_: ImapService.MailboxChanged) {
            val prior = entry?.takeIf { it.staged }
            if (prior != null) {
                // A UID may have changed while the identical Message-ID survived reindexing.
                // Resolve it in the new generation before allowing another APPEND.
                val fresh = runCatching { ImapService(account, prior.folder).findDraftCopy(prior.messageId) }
                if (fresh.isFailure) {
                    status(DraftMirrorJournal.UNCONFIRMED)
                    if (runAttemptCount < 3) Result.retry() else Result.success()
                } else {
                    val copyInNewGeneration = fresh.getOrNull()
                    if (copyInNewGeneration != null) {
                        journal.put(id, prior.copy(uid = copyInNewGeneration.uid,
                            validity = copyInNewGeneration.uidValidity))
                        Result.retry()
                    } else {
                        db.rememberDraftCleanup(MailDb.DraftCleanup(account.id, prior.folder, prior.validity,
                            prior.uid, DraftMirrorJournal.GENERATION_CHANGED, prior.messageId))
                        journal.clear(id)
                        if (p != null) Result.retry() else Result.success()
                    }
                }
            } else {
                status(DraftMirrorJournal.FAILED)
                Result.success()
            }
        } catch (_: Exception) {
            status(if (entry?.staged == true && entry?.uid == 0L)
                DraftMirrorJournal.UNCONFIRMED else DraftMirrorJournal.FAILED)
            if (runAttemptCount < 3) Result.retry() else Result.success()
        }
    }
}
