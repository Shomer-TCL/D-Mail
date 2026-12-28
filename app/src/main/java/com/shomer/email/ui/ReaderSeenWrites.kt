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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Local admission is short and durable; the network can be offline or slow. */
internal object ReaderSeenWrites {
    data class Target(val entry: AccountDirectory.Entry, val folder: String, val generation: Long, val uid: Long) {
        val account get() = entry.account
        // The directory may produce another Entry instance for the same exact
        // route; that must not split the local FIFO for a single message.
        override fun equals(other: Any?): Boolean = other is Target && account.id == other.account.id &&
            entry.revision == other.entry.revision && entry.mailboxRevision == other.entry.mailboxRevision &&
            folder == other.folder && generation == other.generation && uid == other.uid
        override fun hashCode(): Int = listOf(account.id, entry.revision, entry.mailboxRevision,
            folder, generation, uid).hashCode()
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

    private data class NoticeKey(val context: Context, val entry: AccountDirectory.Entry, val generation: Long)
    private data class NoticeBatch(val key: NoticeKey, val uids: MutableSet<Long> = linkedSetOf(), var all: Boolean = false)
    private val followupLock = Any()
    private val wakeContexts = linkedSetOf<Context>()
    private val notices = linkedMapOf<NoticeKey, NoticeBatch>()
    private val followupSignal = Channel<Unit>(Channel.CONFLATED)
    private val followups = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    init {
        followups.launch {
            for (ignored in followupSignal) {
                val (wake, batches) = synchronized(followupLock) {
                    wakeContexts.toList().also { wakeContexts.clear() } to
                        notices.values.toList().also { notices.clear() }
                }
                // Disk admission and the visible callback never wait for
                // WorkManager initialization or notification reconciliation.
                wake.forEach { app -> runCatching { SeenSync.kick(app) } }
                batches.forEach { batch ->
                    val (app, entry, generation) = batch.key
                    runCatching {
                        AccountRemoval.withCurrentVersionedAccount(app, entry) {
                            if (MailDb.get(app).mailboxUidValidity(entry.account.id, "INBOX") == generation) {
                                Notifier.reconcileKnownMailboxChanges(app, entry.account.id, generation,
                                    if (batch.all) null else batch.uids)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun scheduleFollowup(ctx: Context, target: Target, accepted: MailDb.SeenAdmission) {
        val app = ctx.applicationContext
        synchronized(followupLock) {
            wakeContexts += app
            if (accepted.seen && target.folder == "INBOX") {
                val key = NoticeKey(app, target.entry, target.generation)
                val batch = notices.getOrPut(key) { NoticeBatch(key) }
                if (!batch.all) {
                    batch.uids += target.uid
                    // Redaction can refresh the whole already-existing notice
                    // instead of retaining arbitrarily many individual UIDs.
                    if (batch.uids.size > 128) { batch.all = true; batch.uids.clear() }
                }
            }
        }
        followupSignal.trySend(Unit)
    }

    internal fun write(ctx: Context, target: Target, seen: Boolean, explicit: Boolean): ReaderSeenCoordinator.Outcome {
        val result = runCatching {
            val (entry, folder, generation, uid) = target
            val account = entry.account
            val db = MailDb.get(ctx)
            if (!seen && MailboxMarkRead.running(account.id, folder)) throw FlagRejected()
            val accepted = AccountRemoval.withCurrentVersionedAccount(ctx, entry) {
                db.queueSeenResult(account.id, folder, generation, uid, entry.mailboxRevision, seen, explicit)
            } ?: throw ImapService.MailboxChanged()
            scheduleFollowup(ctx, target, accepted)
            accepted
        }.onFailure { if (it is CancellationException) throw it }
        return ReaderSeenCoordinator.Outcome(result.isSuccess, result.exceptionOrNull(), result.getOrNull()?.seen)
    }
}
