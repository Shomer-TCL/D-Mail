package com.shomer.email.mail

import android.content.Context
import com.shomer.email.db.MailDb
import com.shomer.email.notify.Notifier
import com.shomer.email.security.AccountStore

/** One process-local gate for account removal, composer registration and queue commits. */
internal object AccountRemoval {
    sealed interface Result {
        data object Removed : Result
        data object Failed : Result
        data class Blocked(val drafts: Int, val outbox: Int, val recovered: Int, val openComposers: Int,
            val sentCopies: Int = 0) : Result {
            val hasWork get() = drafts != 0 || outbox != 0 || recovered != 0 || openComposers != 0 || sentCopies != 0
        }
    }

    private val composers = java.util.IdentityHashMap<Any, String>()

    @Synchronized
    fun openComposer(context: Context, account: String, owner: Any): Boolean {
        if (AccountStore.get(context, account) == null) return false
        composers[owner] = account
        return true
    }

    @Synchronized
    fun closeComposer(owner: Any) { composers.remove(owner) }

    @Synchronized
    fun enqueue(context: Context, pending: MailDb.Pending, composerToken: String?): MailDb.Enqueued {
        check(AccountStore.get(context, pending.accountId) != null) { "Draft account unavailable" }
        return MailDb.get(context).enqueueOutbox(pending, composerToken)
    }

    @Synchronized
    fun tryRemove(context: Context, id: String): Result = try {
        val db = MailDb.get(context)
        val (drafts, outbox) = db.unsentCounts(id)
        // A queued journal record is only a stale recovery copy, not an alternate draft.
        val recovered = ComposerJournal(context).list(id).count { !db.hasQueuedComposer(it.key) }
        val blockers = Result.Blocked(drafts, outbox, recovered, composers.values.count { it == id },
            SentCopy.count(context, id))
        if (blockers.hasWork) blockers
        else {
            AccountStore.remove(context, id)
            // Credentials are removed; never report failure solely for later local cache eviction.
            runCatching { db.clearMailboxCache(id) }
            runCatching { Notifier.cancelAccount(context, id) }
            Result.Removed
        }
    } catch (_: Exception) {
        Result.Failed
    }
}
