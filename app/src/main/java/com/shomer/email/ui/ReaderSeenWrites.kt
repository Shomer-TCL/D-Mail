package com.shomer.email.ui

import android.content.Context
import com.shomer.email.db.MailDb
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailboxMutationCompletion
import com.shomer.email.mail.MailboxMarkRead
import com.shomer.email.mail.UidPaging
import com.shomer.email.notify.Notifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/** Keeps already-accepted read/unread intents alive across Reader Back and rotation.
 * No disk queue, transport retry, or acknowledgement for an unconfirmed write. */
internal object ReaderSeenWrites {
    data class Target(val account: MailAccount, val folder: String, val generation: Long, val uid: Long)
    class RefreshRequired : Exception()
    private class FlagRejected : Exception()

    private val io = Dispatchers.IO.limitedParallelism(2)
    private val coordinator = ReaderSeenCoordinator<Target>(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    fun displayedSeen(target: Target, cachedSeen: Boolean) = coordinator.displayedSeen(target, cachedSeen)

    fun offer(context: Context, target: Target, change: ReaderSeenQueue.Change) {
        val app = context.applicationContext
        coordinator.offer(target, change) { exact, pending ->
            withContext(io) {
                // A bounded I/O dispatcher may have waited in the meantime.
                // Don't start an unaccepted automatic write for a left reader.
                if (!pending.explicit && !withContext(Dispatchers.Main.immediate) { pending.allowImplicit() })
                    null
                else write(app, exact, pending.seen)
            }
        }
    }

    private fun write(ctx: Context, target: Target, seen: Boolean): ReaderSeenCoordinator.Outcome {
        var accepted = false
        val result = runCatching {
            val (account, folder, generation, uid) = target
            val db = MailDb.get(ctx)
            fun ownsGeneration(): Boolean = generation > 0L && uid in 1L..UidPaging.MAX_UID &&
                db.mailboxUidValidity(account.id, folder) == generation
            if (AccountRemoval.withCurrentAccount(ctx, account, ::ownsGeneration) != true)
                throw ImapService.MailboxChanged()
            if (!seen && MailboxMarkRead.running(account.id, folder)) throw FlagRejected()
            accepted = ImapService(account, folder, generation).setSeen(uid, seen)
            when (MailboxMutationCompletion.finish(accepted) {
                AccountRemoval.withCurrentAccount(ctx, account) {
                    if (!ownsGeneration()) false
                    else {
                        db.setSeen(account.id, folder, uid, seen, generation)
                        if (seen && folder.equals("INBOX", true))
                            Notifier.reconcileKnownMailboxChanges(ctx, account.id, generation, listOf(uid))
                        true
                    }
                } == true
            }) {
                MailboxMutationCompletion.Outcome.CONFIRMED -> Unit
                MailboxMutationCompletion.Outcome.NEEDS_REFRESH -> throw RefreshRequired()
                MailboxMutationCompletion.Outcome.REJECTED -> throw FlagRejected()
            }
        }.onFailure { if (it is CancellationException) throw it }
        return ReaderSeenCoordinator.Outcome(accepted, result.exceptionOrNull())
    }
}
