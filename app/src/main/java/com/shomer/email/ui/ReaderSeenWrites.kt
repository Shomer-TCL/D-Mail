package com.shomer.email.ui

import android.content.Context
import com.shomer.email.db.MailDb
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailboxMarkRead
import com.shomer.email.mail.SeenSync
import com.shomer.email.notify.Notifier
import com.shomer.email.security.AccountDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/** Local admission is short and durable; the network can be offline or slow. */
internal object ReaderSeenWrites {
    data class Target(val entry: AccountDirectory.Entry, val folder: String, val generation: Long, val uid: Long) {
        val account get() = entry.account
    }
    class RefreshRequired : Exception()
    private class FlagRejected : Exception()

    private val io = Dispatchers.IO.limitedParallelism(1)
    private val coordinator = ReaderSeenCoordinator<Target>(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    fun displayedSeen(target: Target, cachedSeen: Boolean) = coordinator.displayedSeen(target, cachedSeen)

    fun offer(context: Context, target: Target, change: ReaderSeenQueue.Change) {
        val app = context.applicationContext
        coordinator.offer(target, change) { exact, pending ->
            withContext(io) { write(app, exact, pending.seen, pending.explicit) }
        }
    }

    internal fun write(ctx: Context, target: Target, seen: Boolean, explicit: Boolean): ReaderSeenCoordinator.Outcome {
        val result = runCatching {
            val (entry, folder, generation, uid) = target
            val account = entry.account
            val db = MailDb.get(ctx)
            if (!seen && MailboxMarkRead.running(account.id, folder)) throw FlagRejected()
            val accepted = AccountRemoval.withCurrentVersionedAccount(ctx, entry) {
                db.queueSeen(account.id, folder, generation, uid, entry.mailboxRevision, seen, explicit)
            } == true
            if (!accepted) throw ImapService.MailboxChanged()
            if (seen && folder == "INBOX")
                runCatching { Notifier.reconcileKnownMailboxChanges(ctx, account.id, generation, listOf(uid)) }
            runCatching { SeenSync.kick(ctx) }
        }.onFailure { if (it is CancellationException) throw it }
        return ReaderSeenCoordinator.Outcome(result.isSuccess, result.exceptionOrNull())
    }
}
