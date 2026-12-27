package com.shomer.email.mail

import android.content.Context
import com.shomer.email.db.MailDb
import com.shomer.email.notify.Notifier

/**
 * A search result selection is an immutable collection of exact source identities.
 * Never borrow the current inbox/account or infer a destination for another account.
 * Transport calls are blocking; invoke [run] on the IO dispatcher.
 */
internal object StructuredBulkMutation {
    const val WINDOW_SIZE = 64

    enum class Action { MARK_READ, MARK_UNREAD, STAR, UNSTAR, MOVE, TRASH }
    enum class Stop { CANCELLED, BUSY, OWNER_CHANGED, REJECTED, UNCERTAIN, NEEDS_REFRESH }

    data class Batch internal constructor(
        val account: MailAccount,
        val folder: String,
        val validity: Long,
        val origins: List<SearchOrigin>,
        val destination: String?
    ) {
        val uids: List<Long> get() = origins.map { it.uid }
    }

    data class Plan internal constructor(
        val action: Action,
        val selected: Set<SearchOrigin>,
        val batches: List<Batch>,
        val skipped: Set<SearchOrigin>
    )

    /** The four sets partition the selected origins; uncertain is not retry-safe. */
    data class Result(
        val confirmed: Set<SearchOrigin>,
        val skipped: Set<SearchOrigin>,
        val remaining: Set<SearchOrigin>,
        val uncertain: Set<SearchOrigin>,
        val stop: Stop?
    ) {
        val complete: Boolean get() = confirmed.isNotEmpty() && skipped.isEmpty() &&
            remaining.isEmpty() && uncertain.isEmpty() && stop == null
    }

    internal interface Transport {
        /** Another mailbox-wide flag mutation owns this mailbox. */
        fun busy(batch: Batch): Boolean = false
        /** Exact account snapshot and cached generation check (no network). */
        fun valid(batch: Batch): Boolean
        /** True only when the existing UID-pinned transport confirms every UID. */
        fun mutate(batch: Batch, action: Action): Boolean
        /** Reconcile the confirmed remote changes only under the same local ownership. */
        fun commit(batch: Batch, action: Action): Boolean
    }

    private data class Key(val accountId: String, val folder: String, val validity: Long)

    private fun sameFolder(a: String, b: String): Boolean =
        a == b || a.equals("INBOX", true) && b.equals("INBOX", true)

    private fun validFolder(folder: String): Boolean =
        folder.isNotBlank() && folder.length <= MailboxLimits.FOLDER_NAME &&
            folder.none { it == '\u0000' || it == '\r' || it == '\n' }

    fun plan(origins: Collection<SearchOrigin>, accounts: Map<String, MailAccount>, action: Action,
             destinations: Map<String, String> = emptyMap()): Plan {
        val selected = origins.toCollection(LinkedHashSet())
        val skips = LinkedHashSet<SearchOrigin>()
        val groups = LinkedHashMap<Key, MutableList<SearchOrigin>>()
        val moving = action == Action.MOVE || action == Action.TRASH
        // Copy caller-owned maps before grouping; a later account picker change cannot
        // redirect a batch. MailAccount and SearchOrigin themselves are immutable.
        val snapshots = accounts.toMap()
        val targets = destinations.toMap()
        for (origin in selected) {
            val account = snapshots[origin.accountId]
            val target = if (moving) targets[origin.accountId] else null
            require(account != null && account.id == origin.accountId && validFolder(origin.folder) &&
                origin.uidValidity in 1..UidPaging.MAX_UID && origin.uid in 1..UidPaging.MAX_UID) {
                "Invalid source identity"
            }
            require(target == null || validFolder(target)) { "Invalid destination" }
            if (moving && (target == null || sameFolder(origin.folder, target))) {
                skips.add(origin)
                continue
            }
            val key = Key(origin.accountId, origin.folder, origin.uidValidity)
            groups.getOrPut(key) { ArrayList() }.add(origin)
        }
        val batches = groups.flatMap { (key, members) ->
            members.chunked(WINDOW_SIZE).map { chunk ->
                Batch(snapshots.getValue(key.accountId), key.folder, key.validity, chunk.toList(),
                    if (moving) targets.getValue(key.accountId) else null)
            }
        }
        return Plan(action, selected.toSet(), batches, skips.toSet())
    }

    /**
     * A false verification may follow a partial STORE or MOVE. Do not locally pretend
     * anything succeeded, and never replay that batch automatically. Confirmed earlier
     * chunks remain confirmed. Cancellation is cooperative at chunk boundaries.
     */
    internal fun run(plan: Plan, transport: Transport, shouldContinue: () -> Boolean = { true },
                     onProgress: (Result) -> Unit = {}): Result {
        val confirmed = LinkedHashSet<SearchOrigin>()
        val uncertain = LinkedHashSet<SearchOrigin>()
        val pending = LinkedHashSet(plan.selected - plan.skipped)
        fun state(stop: Stop? = null) = Result(confirmed.toSet(), plan.skipped,
            pending.toSet(), uncertain.toSet(), stop)
        for (batch in plan.batches) {
            if (!shouldContinue()) return state(Stop.CANCELLED)
            if (transport.busy(batch)) return state(Stop.BUSY)
            val valid = try { transport.valid(batch) } catch (_: Exception) { false }
            if (!valid) return state(Stop.OWNER_CHANGED)
            if (!shouldContinue()) return state(Stop.CANCELLED)
            if (transport.busy(batch)) return state(Stop.BUSY)
            val accepted = try {
                transport.mutate(batch, plan.action)
            } catch (_: ImapService.MailboxChanged) {
                // The expected generation failed before any UID command.
                return state(Stop.OWNER_CHANGED)
            } catch (_: ImapService.SafeDeleteUnavailable) {
                // No safe MOVE/UIDPLUS route; no mutation was issued.
                return state(Stop.REJECTED)
            } catch (_: Exception) {
                uncertain.addAll(batch.origins)
                pending.removeAll(batch.origins.toSet())
                return state(Stop.UNCERTAIN)
            }
            if (!accepted) {
                uncertain.addAll(batch.origins)
                pending.removeAll(batch.origins.toSet())
                return state(Stop.UNCERTAIN)
            }
            // Remote transport confirmed this chunk. Do not lose that evidence if the
            // user cancels or account/cache ownership changes before reconciliation.
            confirmed.addAll(batch.origins)
            pending.removeAll(batch.origins.toSet())
            val committed = try { transport.commit(batch, plan.action) } catch (_: Exception) { false }
            if (!committed) return state(Stop.NEEDS_REFRESH)
            onProgress(state())
        }
        return state()
    }

    fun run(context: Context, plan: Plan, shouldContinue: () -> Boolean = { true },
            onProgress: (Result) -> Unit = {}): Result {
        val ctx = context.applicationContext
        val db = MailDb.get(ctx)

        // A zero cache generation is possible for a search hit not yet materialized.
        // The transport still receives the exact positive UIDVALIDITY, so no UID
        // can be modified without the server confirming that generation.
        fun cacheCompatible(batch: Batch): Boolean {
            val generation = db.mailboxUidValidity(batch.account.id, batch.folder)
            return generation == 0L || generation == batch.validity
        }
        return SeenSync.serializeServerMutation { run(plan, object : Transport {
            private var seenTokens: Map<Long, String?> = emptyMap()

            override fun busy(batch: Batch): Boolean =
                MailboxMarkRead.running(batch.account.id, batch.folder)

            override fun valid(batch: Batch): Boolean =
                AccountRemoval.withCurrentAccount(ctx, batch.account) { cacheCompatible(batch) } == true

            override fun mutate(batch: Batch, action: Action): Boolean {
                if (action == Action.MARK_READ || action == Action.MARK_UNREAD)
                    seenTokens = db.seenTokens(batch.account.id, batch.folder, batch.validity, batch.uids)
                val service = ImapService(batch.account, batch.folder, batch.validity)
                return when (action) {
                    Action.MARK_READ -> service.setSeenBulk(batch.uids, true)
                    Action.MARK_UNREAD -> service.setSeenBulk(batch.uids, false)
                    Action.STAR -> service.setFlaggedBulk(batch.uids, true)
                    Action.UNSTAR -> service.setFlaggedBulk(batch.uids, false)
                    Action.MOVE, Action.TRASH -> service.moveBulk(ctx, batch.uids, checkNotNull(batch.destination))
                }
            }

            override fun commit(batch: Batch, action: Action): Boolean =
                AccountRemoval.withCurrentAccount(ctx, batch.account) {
                    if (!cacheCompatible(batch)) false
                    else {
                        val accountId = batch.account.id
                        val folder = batch.folder
                        val generation = batch.validity
                        val uids = batch.uids
                        when (action) {
                            Action.MARK_READ, Action.MARK_UNREAD -> db.confirmSeenWithTokens(accountId, folder, generation,
                                seenTokens, action == Action.MARK_READ)
                            Action.STAR -> uids.forEach { db.setFlagged(accountId, folder, it, true, generation) }
                            Action.UNSTAR -> uids.forEach { db.setFlagged(accountId, folder, it, false, generation) }
                            Action.MOVE, Action.TRASH -> uids.forEach { db.delete(accountId, folder, it, generation) }
                        }
                        if (folder.equals("INBOX", true) && (action == Action.MARK_READ ||
                                action == Action.MOVE || action == Action.TRASH)) {
                            Notifier.reconcileKnownMailboxChanges(ctx, accountId, generation, uids)
                        }
                        cacheCompatible(batch)
                    }
                } == true
        }, shouldContinue, onProgress) }
    }
}
