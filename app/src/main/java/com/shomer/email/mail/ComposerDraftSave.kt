package com.shomer.email.mail

import android.content.Context
import com.shomer.email.db.MailDb
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** A single durable Save per composer. UI activities can rejoin; they don't own the disk job. */
internal object ComposerDraftSave {
    const val MAX_BYTES = 20L * 1024 * 1024
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = ConcurrentHashMap<String, Operation>()

    sealed interface Outcome {
        data class Saved(val draftId: Long, val separately: Boolean) : Outcome
        data object MissingAttachment : Outcome
        data object TooLarge : Outcome
        data object Failed : Outcome
    }

    class Operation internal constructor(val edit: ComposerJournal.Edit) {
        val result = CompletableDeferred<Outcome>()
    }

    fun active(token: String): Operation? = active[token]
    fun hasActiveSave(accountId: String) = active.values.any { it.edit.draft.accountId == accountId }

    fun start(ctx: Context, edit: ComposerJournal.Edit, sizes: List<Long>, expected: MailDb.Pending?): Operation {
        val candidate = Operation(edit)
        active.putIfAbsent(edit.key, candidate)?.let { return it }
        val app = ctx.applicationContext
        scope.launch {
            val outcome = persist(app, edit, sizes, expected)
            // Never expose an inactive window before the terminal outcome is observable.
            candidate.result.complete(outcome)
            active.remove(edit.key, candidate)
        }
        return candidate
    }

    /** Runs on the IO dispatcher. The original recovery directory stays intact on any failure. */
    internal fun persist(ctx: Context, edit: ComposerJournal.Edit, sizes: List<Long>, expected: MailDb.Pending?): Outcome {
        val journal = ComposerJournal(ctx)
        val privateCopies = mutableListOf<MailDb.PendingFile>()
        try {
            if (MailDb.get(ctx).hasFinishedComposer(edit.key)) return Outcome.Failed
            // Persist text and references before reading possibly large attachments.
            journal.awaitWrites()
            journal.put(edit)
            val source = edit.draft
            val prefix = "draft-save-${edit.key}-"
            val pendingDir = PendingMail.dir(ctx)
            // If the process stopped during this exact operation, remove only its
            // abandoned frozen copies. The committed token was checked above.
            pendingDir.listFiles { file -> file.isFile && file.name.startsWith(prefix) &&
                file.name.endsWith(".part") }?.forEach { it.delete() }
            val committed = try {
                require(sizes.size == source.files.size)
                var remaining = MAX_BYTES
                for ((file, length) in source.files.zip(sizes)) {
                    val input = File(file.path)
                    if (length < 0 || !input.isFile || !input.canRead() || input.length() != length)
                        return Outcome.MissingAttachment
                    if (length > remaining) return Outcome.TooLarge
                    val dest = File.createTempFile(prefix, ".part", pendingDir)
                    privateCopies += file.copy(path = dest.path)
                    FileOutputStream(dest).use { output ->
                        val actual = input.inputStream().use { stream -> ComposerJournal.copy(stream, output, length) }
                        if (actual != length || input.length() != length) return Outcome.MissingAttachment
                        output.fd.sync()
                    }
                    remaining -= length
                }
                AccountRemoval.saveDraft(ctx, source.copy(files = privateCopies.toList()), expected, edit.key)
            } finally {
                // After a successful transaction these files belong to the draft, even if later
                // cleanup or server scheduling fails (or the activity rotates in this window).
                if (privateCopies.isNotEmpty() &&
                    !runCatching { MailDb.get(ctx).hasFinishedComposer(edit.key) }.getOrDefault(true)) {
                    privateCopies.forEach { runCatching { File(it.path).delete() } }
                }
            }
            committed.replaced?.let { runCatching { PendingMail.deleteFiles(ctx, it) } }
            runCatching { journal.remove(edit.key) }
            runCatching { PendingMail.syncDraft(ctx, committed.id) }
            return Outcome.Saved(committed.id, committed.savedSeparately)
        } catch (_: ComposerJournal.TooLarge) {
            return Outcome.TooLarge
        } catch (_: Exception) {
            return Outcome.Failed
        }
    }
}
