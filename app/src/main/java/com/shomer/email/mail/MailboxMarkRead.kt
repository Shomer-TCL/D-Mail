package com.shomer.email.mail

import android.content.Context
import android.widget.Toast
import com.shomer.email.R
import com.shomer.email.db.MailDb
import com.shomer.email.notify.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Explicitly accepted folder mutations belong to the application, not a
 * screen. No automatic replay after process death; the next visit refreshes
 * actual server flags. Only bounded verified UID batches reach local storage. */
internal object MailboxMarkRead {
    data class Key(val accountId: String, val folder: String)
    data class Progress(val key: Key, val generation: Long, val token: Long,
                        val verified: Long = 0, val running: Boolean = true,
                        val stopRequested: Boolean = false, val complete: Boolean = false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val mutable = MutableStateFlow<Map<Key, Progress>>(emptyMap())
    val states = mutable.asStateFlow()
    private var nextToken = 0L

    fun status(accountId: String, folder: String) = states.value[Key(accountId, folder)]
    fun running(accountId: String, folder: String) = status(accountId, folder)?.running == true

    @Synchronized private fun admit(key: Key, generation: Long): Progress? {
        if (generation <= 0 || mutable.value[key]?.running == true ||
            mutable.value.values.count { it.running } >= 2) return null
        val next = Progress(key, generation, ++nextToken)
        val active = mutable.value.values.filter { it.running }
        val history = mutable.value.values.filter { !it.running && it.key != key }
            .sortedByDescending { it.token }.take(15 - active.size)
        // Never evict a long-running operation; bound only completed outcomes.
        mutable.value = (active + history + next).associateBy { it.key }
        return next
    }

    @Synchronized private fun update(owner: Progress, change: (Progress) -> Progress): Progress? {
        val current = mutable.value[owner.key]?.takeIf { it.token == owner.token } ?: return null
        val next = change(current)
        mutable.value = mutable.value + (owner.key to next)
        return next
    }

    fun stop(accountId: String, folder: String, token: Long? = null) {
        status(accountId, folder)?.takeIf { it.running && (token == null || it.token == token) }?.let { owner ->
            update(owner) { if (it.running) it.copy(stopRequested = true) else it }
        }
    }

    /** Launch a confirmed operation using the process scope. The work callback
     * holds no UI and receives the exact admission's stop/receipt functions. */
    internal fun launchAccepted(
        key: Key, generation: Long,
        work: (() -> Boolean, (Int) -> Unit) -> Boolean,
        finished: suspend (Progress) -> Unit = {}
    ): Boolean {
        val owner = admit(key, generation) ?: return false
        scope.launch {
            val stillOwned = {
                status(key.accountId, key.folder)?.let {
                    it.token == owner.token && it.running && !it.stopRequested
                } == true
            }
            val result = runCatching {
                if (!stillOwned()) false else work(stillOwned) { count ->
                    require(count in 1..MarkMailboxRead.WINDOW_SIZE)
                    update(owner) { it.copy(verified = it.verified + count) }
                }
            }.getOrDefault(false)
            val final = update(owner) { it.copy(running = false, complete = result) } ?: return@launch
            finished(final)
        }
        return true
    }

    /** Capture only application context and exact account/folder generation. */
    fun start(context: Context, account: MailAccount, folder: String, generation: Long): Boolean {
        val app = context.applicationContext
        return launchAccepted(Key(account.id, folder), generation, work = { stillOwned, verified ->
            val db = MailDb.get(app)
            fun commit(block: () -> Unit): Boolean = AccountRemoval.withCurrentAccount(app, account) {
                if (db.mailboxUidValidity(account.id, folder) != generation) false
                else { block(); true }
            } == true
            fun allowed(): Boolean = stillOwned() && commit {}
            SeenSync.serializeServerMutation {
              if (!allowed()) false else {
                val batch = ImapService(account, folder, generation).markAllSeen(
                    shouldContinue = ::allowed,
                    onVerified = { ids ->
                        // Report verified remote changes even if the local fence fails;
                        // the operation is then explicitly incomplete and must refresh.
                        verified(ids.size)
                        check(commit {
                            db.applyConfirmedSeen(account.id, folder, ids, generation)
                            if (folder.equals("INBOX", true))
                                Notifier.reconcileKnownMailboxChanges(app, account.id, generation, ids)
                        }) { "Mailbox changed while marking read" }
                    })
                batch.complete && commit {
                    // A queued unread may already be read on the server and therefore absent
                    // from the server's UNSEEN selection. This newer explicit mark-all wins.
                    while (true) {
                        val pending = db.pendingUnreads(account.id, folder, generation)
                        if (pending.isEmpty()) break
                        db.applyConfirmedSeen(account.id, folder, pending, generation)
                    }
                }
              }
            }
        }, finished = { final ->
            withContext(Dispatchers.Main.immediate) {
                // Completion remains visible in the originating folder's More menu,
                // even when the user has already returned to another account.
                Toast.makeText(app, app.getString(
                    if (final.complete) R.string.mark_read_background_done else R.string.mark_read_background_partial,
                    folder, final.verified), Toast.LENGTH_LONG).show()
            }
        })
    }
}
