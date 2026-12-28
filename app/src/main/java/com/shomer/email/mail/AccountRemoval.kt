package com.shomer.email.mail

import android.content.Context
import com.shomer.email.Settings
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.notify.Notifier
import com.shomer.email.security.AccountStore

/** One process-local gate for account removal, composer registration and queue commits. */
internal object AccountRemoval {
    sealed interface Result {
        data object Removed : Result
        data object Failed : Result
        data object CleanupPending : Result
        data class Blocked(val drafts: Int, val outbox: Int, val recovered: Int, val openComposers: Int,
            val sentCopies: Int = 0, val draftCleanups: Int = 0) : Result {
            val hasWork get() = drafts != 0 || outbox != 0 || recovered != 0 || openComposers != 0 ||
                sentCopies != 0 || draftCleanups != 0
        }
    }

    private val composers = java.util.IdentityHashMap<Any, String>()

    /** Short local commit guard. Acquire before DB/attachment locks; no network in [action]. */
    @Synchronized
    fun <T> withCurrentAccount(context: Context, account: MailAccount, action: () -> T): T? =
        if (AccountStore.get(context, account.id) == account) action() else null

    @Synchronized
    fun <T> withCurrentAccount(context: Context, id: String, action: () -> T): T? =
        if (AccountStore.get(context, id) != null) action() else null

    /** Short worker-only commit guard for versioned sync work. Reverting a
     * credential edit to identical text still cannot revive an old request. */
    @Synchronized
    fun <T> withCurrentVersionedAccount(context: Context,
        entry: com.shomer.email.security.AccountDirectory.Entry, action: () -> T): T? {
        val record = AccountStore.versioned(context).firstOrNull { it.account.id == entry.account.id }
        return if (record != null && record.account == entry.account &&
            record.configurationRevision == entry.revision && record.mailboxRevision == entry.mailboxRevision)
            action() else null
    }

    /** A local roster snapshot is safe to read under the same short ownership
     * fence. No network or encrypted-store read here; a concurrent edit invalidates it. */
    @Synchronized
    fun <T> withRosterRevision(revision: Long, action: () -> T): T? =
        if (AccountStore.revision() == revision) action() else null

    /** Same gate as exact-snapshot cache writes and removal. No DB or provider lock is taken first. */
    @Synchronized
    fun saveValidatedAccount(context: Context, account: MailAccount, expected: MailAccount?): Boolean =
        AccountStore.saveIfCurrent(context, account, expected)

    @Synchronized
    fun openComposer(context: Context, account: String, owner: Any): Boolean {
        if (AccountStore.get(context, account) == null) return false
        composers[owner] = account
        return true
    }

    @Synchronized
    fun closeComposer(owner: Any) { composers.remove(owner) }

    @Synchronized
    fun enqueue(context: Context, pending: MailDb.Pending, composerToken: String?,
        expectedDraft: MailDb.Pending? = null): MailDb.Enqueued {
        check(AccountStore.get(context, pending.accountId) != null) { "Draft account unavailable" }
        return MailDb.get(context).enqueueOutbox(pending, composerToken, expectedDraft)
    }

    @Synchronized
    fun saveDraft(context: Context, pending: MailDb.Pending, expected: MailDb.Pending?, token: String): MailDb.DraftCommit {
        check(AccountStore.get(context, pending.accountId) != null) { "Draft account unavailable" }
        return MailDb.get(context).commitComposerDraft(pending, expected, token)
    }

    @Synchronized
    fun tryRemove(context: Context, id: String): Result = try {
        val db = MailDb.get(context)
        val (drafts, outbox) = db.unsentCounts(id)
        // A transactionally finished journal record is only a stale recovery copy.
        val recovered = ComposerJournal(context).entries(id).count { !db.hasFinishedComposer(it.key) }
        val openComposers = composers.values.count { it == id }
        val blockers = Result.Blocked(drafts, outbox, recovered,
            if (openComposers == 0 && ComposerDraftSave.hasActiveSave(id)) 1 else openComposers,
            SentCopy.count(context, id), db.draftCleanupCount(id))
        if (blockers.hasWork) blockers
        else {
            LegacyMoveJournal.withoutActiveAccountMutation(id) { AccountStore.remove(context, id) }
            if (cleanup(context, id)) Result.Removed else Result.CleanupPending
        }
    } catch (_: Exception) {
        Result.Failed
    }

    /** Replay an interrupted cache purge; called off main on app start. */
    @Synchronized
    fun retryCleanup(context: Context): Boolean =
        runCatching { AccountStore.pendingRemovals(context).map { cleanup(context, it) }.all { it } }
            .getOrDefault(false)

    private fun cleanup(context: Context, id: String): Boolean {
        // Each component is idempotent. Continue clearing other data even if
        // an earlier component failed, but retain the durable retry marker.
        val steps = listOf<() -> Unit>(
            { MailDb.get(context).clearMailboxCache(id, accountRemoved = true) },
            { LegacyMoveJournal.clearAccount(context, id) },
            { Notifier.cancelAccount(context, id) },
            { Settings.clearAccount(context, id) },
            { check(context.getSharedPreferences("imap_folder_choices", Context.MODE_PRIVATE)
                .edit().remove(id).commit()) },
            { AttachmentOps.clearAccountCache(context, id) },
            { com.shomer.email.ui.ShareTextSeed(context).clearAccount(id) },
            {
                val db = MailDb.get(context)
                ComposerJournal(context).clearCompletedAccount(id, db::hasFinishedComposer)
            }
        )
        val complete = steps.map { runCatching(it).isSuccess }.all { it }
        return complete && runCatching { AccountStore.finishRemoval(context, id) }.isSuccess
    }
}
