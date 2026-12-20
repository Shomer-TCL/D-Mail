package com.shomer.email.mail

import android.content.Context
import java.security.MessageDigest

/** A legacy MOVE is two server mutations with no safe automatic resend of COPY. */
internal object LegacyMove {
    enum class State { CHECK_DESTINATION, COPY_CONFIRMED, JOURNAL_UNAVAILABLE, BUSY }
    enum class CopyAck { COMPLETE, REJECTED, UNCERTAIN }
    class Interrupted(val state: State, cause: Throwable? = null) : Exception(null, cause)
    class Rejected : Exception()

    interface Journal {
        fun existing(): State?
        fun reserve()
        fun copied()
        fun finish()
    }

    fun run(journal: Journal, copy: () -> CopyAck, deleteExact: () -> Unit) {
        journal.reserve()
        val answer = try { copy() } catch (e: Exception) {
            throw Interrupted(State.CHECK_DESTINATION, e)
        }
        when (answer) {
            CopyAck.REJECTED -> { journal.finish(); throw Rejected() }
            CopyAck.UNCERTAIN -> throw Interrupted(State.CHECK_DESTINATION)
            CopyAck.COMPLETE -> Unit
        }
        try {
            journal.copied()
            deleteExact()
        } catch (e: Exception) {
            throw Interrupted(State.COPY_CONFIRMED, e)
        }
        // Once delete succeeded, a failed cleanup is safe: retaining a guard
        // cannot cause another copy, and the source UID no longer exists.
        runCatching { journal.finish() }
    }

    /**
     * A tagged OK alone can silently omit source UIDs that vanished. Require
     * COPYUID to cover exactly the requested source UIDs and a one-to-one
     * destination mapping before allowing deletion. UIDPLUS permits omitting
     * COPYUID for some destinations; those cases require manual verification.
     */
    fun copyUidMatches(taggedOk: String, requested: Collection<Long>): Boolean {
        val completed = Regex("^\\S+\\s+OK(?:\\s|$)", RegexOption.IGNORE_CASE).find(taggedOk) ?: return false
        val suffix = taggedOk.substring(completed.range.last + 1).trimStart()
        if (!suffix.startsWith("[COPYUID", ignoreCase = true)) return false
        val code = suffix.substringBefore(']').takeIf { ']' in suffix } ?: return false
        val parts = code.drop(1).split(Regex("\\s+"))
        val size = requested.toSet().size
        if (parts.size != 4 || !parts[0].equals("COPYUID", true) ||
            (parts[1].toLongOrNull() ?: 0L) !in 1L..0xffffffffL || size == 0) return false
        val source = uidSet(parts[2], size) ?: return false
        val destination = uidSet(parts[3], size) ?: return false
        return source == requested.toSet() && destination.size == size
    }

    private fun uidSet(raw: String, cap: Int): Set<Long>? {
        val result = HashSet<Long>(cap)
        for (span in raw.split(',')) {
            val endpoints = span.split(':')
            if (endpoints.size !in 1..2) return null
            val first = endpoints.first().toLongOrNull() ?: return null
            val last = endpoints.last().toLongOrNull() ?: return null
            if (first !in 1..0xffffffffL || last !in 1..0xffffffffL ||
                kotlin.math.abs(last - first) >= cap - result.size) return null
            for (uid in minOf(first, last)..maxOf(first, last)) if (!result.add(uid)) return null
        }
        return result
    }
}

/** Private, backup-disabled recovery guards; no passwords, folder names, or message content. */
internal class LegacyMoveJournal(
    context: Context, account: String, folder: String, validity: Long, uids: Collection<Long>
) : LegacyMove.Journal {
    private val prefs = prefs(context)
    private val prefix = accountPrefix(account)
    private val keys = uids.distinct().map { uid ->
        require(validity > 0 && uid in 1..0xffffffffL)
        val canonical = if (folder.equals("INBOX", ignoreCase = true)) "INBOX" else folder
        "$prefix${digest("${canonical.length}:$canonical:$validity:$uid")}"
    }

    /** Serialize overlapping moves/deletes across activities, not unrelated accounts or UIDs. */
    fun <T> exclusive(block: () -> T): T {
        synchronized(lock) {
            if (keys.any { it in active }) throw LegacyMove.Interrupted(LegacyMove.State.BUSY)
            active.addAll(keys)
        }
        try { return block() } finally { synchronized(lock) { active.removeAll(keys.toSet()) } }
    }

    override fun existing(): LegacyMove.State? = synchronized(lock) {
        val states = keys.mapNotNull { prefs.getString(it, null) }
        when {
            states.isEmpty() -> null
            states.all { it == COPIED } -> LegacyMove.State.COPY_CONFIRMED
            else -> LegacyMove.State.CHECK_DESTINATION
        }
    }

    override fun reserve() = synchronized(lock) {
        existing()?.let { throw LegacyMove.Interrupted(it) }
        val editor = prefs.edit()
        if (keys.size + prefs.all.size > MAX_GUARDS) {
            throw LegacyMove.Interrupted(LegacyMove.State.JOURNAL_UNAVAILABLE)
        }
        keys.forEach { editor.putString(it, IN_FLIGHT) }
        if (!editor.commit()) throw LegacyMove.Interrupted(LegacyMove.State.JOURNAL_UNAVAILABLE)
    }

    override fun copied() = synchronized(lock) {
        val editor = prefs.edit()
        keys.forEach { editor.putString(it, COPIED) }
        if (!editor.commit()) throw LegacyMove.Interrupted(LegacyMove.State.JOURNAL_UNAVAILABLE)
    }

    override fun finish() = synchronized(lock) {
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        if (!editor.commit()) throw LegacyMove.Interrupted(LegacyMove.State.JOURNAL_UNAVAILABLE)
    }

    companion object {
        private val lock = Any()
        private val active = HashSet<String>()
        private const val IN_FLIGHT = "in_flight"
        private const val COPIED = "copied"
        private const val MAX_GUARDS = 8192

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences("imap_move_guards", Context.MODE_PRIVATE)

        private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        private fun accountPrefix(account: String) = digest(account) + "."

        /** Keep credential removal and exact cleanup from crossing an in-flight mail mutation. */
        fun <T> withoutActiveAccountMutation(account: String, action: () -> T): T = synchronized(lock) {
            val prefix = accountPrefix(account)
            check(active.none { it.startsWith(prefix) }) { "Mailbox mutation in progress" }
            action()
        }

        fun clearAccount(context: Context, account: String) = withoutActiveAccountMutation(account) {
            val prefix = accountPrefix(account)
            val prefs = prefs(context)
            val editor = prefs.edit()
            prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
            check(editor.commit())
        }

        fun removeAccount(context: Context, account: String, remove: () -> Unit) =
            withoutActiveAccountMutation(account) {
                remove()
                clearAccount(context, account)
            }
    }
}
