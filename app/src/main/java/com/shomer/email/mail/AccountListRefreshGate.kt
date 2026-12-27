package com.shomer.email.mail

import kotlinx.coroutines.flow.MutableSharedFlow

/** A narrow local snapshot, not proof that the cache covers the entire mailbox. */
internal data class AccountInboxUnreadSnapshot(val validity: Long, val observation: Long, val unread: Int,
                                               val markReadToken: Long = 0L, val markReadVerified: Long = 0L)

/**
 * Account-list-only admission policy. Neither foreground inbox refresh nor push/poll
 * consumes these timestamps. A successful count is reusable for less than one minute;
 * a local change makes the display fall back to the explicitly cached unread count,
 * without pretending a partial cache delta is the complete server total.
 */
internal class AccountListRefreshGate(private val ttlMillis: Long = 60_000L) {
    init { require(ttlMillis > 0) }

    data class Scope(val account: MailAccount, val days: Int, val cutoff: Long?,
                     val zoneId: String, val pageSize: Int)
    data class Ticket internal constructor(val scope: Scope, val sequence: Long, val scopeEpoch: Long,
                                           val localRevision: Long)
    data class Result(val unread: Int, val cache: AccountInboxUnreadSnapshot,
                      val trustworthy: Boolean, val inboxReceipt: InboxOpenReceipt? = null)
    data class Display(val unread: Int, val recentServerCount: Boolean)
    data class Completion(val scope: Scope, val superseded: Boolean)

    private data class Success(val unread: Int, val cache: AccountInboxUnreadSnapshot,
                               val trustworthy: Boolean, val completedAt: Long)
    private class Slot(var scope: Scope?) {
        var success: Success? = null
        var receipt: InboxOpenReceipt? = null
        var inFlight: Ticket? = null
        var scopeEpoch = 0L
        var localRevision = 0L
    }

    private val slots = HashMap<String, Slot>()
    private var sequence = 0L
    internal val completions = MutableSharedFlow<Completion>(extraBufferCapacity = 64)

    private fun fresh(now: Long, completed: Long, limit: Long) =
        completed >= 0L && now >= completed && now - completed < limit

    /**
     * Publish the exact current account-list scope. Keep at most one outstanding
     * request per account even across pause/resume or a changed settings scope.
     * An old request can finish, but cannot populate a new scope.
     */
    @Synchronized
    fun configure(scopes: List<Scope>, now: Long) {
        val current = scopes.associateBy { it.account.id }
        val iterator = slots.entries.iterator()
        while (iterator.hasNext()) {
            val (id, slot) = iterator.next()
            val desired = current[id]
            if (slot.scope != desired) {
                slot.scope = desired
                ++slot.scopeEpoch
                slot.success = null
                slot.receipt = null
            }
            if (slot.success?.let { !fresh(now, it.completedAt, ttlMillis) } == true) slot.success = null
            if (slot.receipt?.let { !fresh(now, it.completedAt, InboxOpenReceipt.FRESH_MS + 1) } == true) slot.receipt = null
            if (desired == null && slot.inFlight == null) iterator.remove()
        }
        for (scope in scopes) if (scope.account.id !in slots) slots[scope.account.id] = Slot(scope)
    }

    /** Acquire only immediately before doing the socket work, never before a cancelled coroutine starts. */
    @Synchronized
    fun begin(scope: Scope, now: Long): Ticket? {
        val slot = slots[scope.account.id]?.takeIf { it.scope == scope } ?: return null
        if (slot.inFlight != null || slot.success?.let { fresh(now, it.completedAt, ttlMillis) } == true) return null
        slot.success = null
        return Ticket(scope, ++sequence, slot.scopeEpoch, slot.localRevision).also { slot.inFlight = it }
    }

    /** Complete inside the IO worker, even if its former Activity has paused. */
    @Synchronized
    fun finish(ticket: Ticket, result: Result?, now: Long) {
        val slot = slots[ticket.scope.account.id] ?: return
        if (slot.inFlight != ticket) return
        slot.inFlight = null
        val superseded = slot.scope != ticket.scope || slot.scopeEpoch != ticket.scopeEpoch
        if (!superseded) {
            val unchanged = slot.localRevision == ticket.localRevision
            // Count failure never receives a 60-second success timestamp. A valid
            // independent metadata receipt can still be used by the next Inbox.
            slot.success = result?.takeIf { it.unread >= 0 }?.let {
                Success(it.unread, it.cache, it.trustworthy && unchanged, now)
            }
            slot.receipt = result?.inboxReceipt?.takeIf { unchanged }
        }
        if (slot.scope == null) slots.remove(ticket.scope.account.id)
        completions.tryEmit(Completion(ticket.scope, superseded))
    }

    @Synchronized
    fun display(scope: Scope, cache: AccountInboxUnreadSnapshot, now: Long): Display {
        val success = slots[scope.account.id]?.takeIf { it.scope == scope }?.success
            ?.takeIf { fresh(now, it.completedAt, ttlMillis) }
        val usable = success?.takeIf { it.trustworthy && it.cache == cache }
        return if (usable != null) Display(usable.unread, true) else Display(cache.unread, false)
    }

    /** A confirmed local change invalidates the display/receipt, not the admission TTL. */
    @Synchronized
    fun invalidateDisplay(accountId: String) {
        val slot = slots[accountId] ?: return
        ++slot.localRevision
        slot.success = slot.success?.copy(trustworthy = false)
        slot.receipt = null
    }

    /** Move the receipt out exactly once, never renew its original 20-second age. */
    @Synchronized
    fun takeReceipt(scope: Scope, now: Long): InboxOpenReceipt? {
        val slot = slots[scope.account.id]?.takeIf { it.scope == scope } ?: return null
        val receipt = slot.receipt
        slot.receipt = null
        return receipt?.takeIf { fresh(now, it.completedAt, InboxOpenReceipt.FRESH_MS + 1) }
    }

    companion object {
        val process = AccountListRefreshGate()
    }
}
