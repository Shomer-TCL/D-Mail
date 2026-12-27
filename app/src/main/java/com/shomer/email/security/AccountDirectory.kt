package com.shomer.email.security

import android.content.Context
import com.shomer.email.mail.MailAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Process-local immutable roster. Cached reads are O(1) and never acquire the
 * encrypted store monitor. All actual Keystore reads are on IO. An account edit
 * retires only that account's opaque revision; reordering doesn't change it.
 *
 * Do not persist credentials or use the directory as commit authorization:
 * the normal AccountRemoval exact-account guard still owns every DB mutation.
 */
internal class AccountDirectory(private val context: Context) {
    data class Summary(val id: String, val displayName: String, val email: String, val revision: String)
    class Entry internal constructor(val account: MailAccount, val revision: String, val mailboxRevision: String) {
        val summary = Summary(account.id, account.displayName, account.email, revision)
        override fun toString() = "AccountEntry(id=${account.id}, revision=$revision)"
    }
    class Roster internal constructor(val storeRevision: Long, entries: List<Entry>) {
        val entries: List<Entry> = java.util.Collections.unmodifiableList(entries.toList())
        private val byId = this.entries.associateBy { it.account.id }
        val summaries: List<Summary> = java.util.Collections.unmodifiableList(this.entries.map(Entry::summary))
        fun entry(id: String?): Entry? = id?.let(byId::get)
    }

    private val mutex = Mutex()
    @Volatile private var published: Roster? = null

    /** Cheap read safe on any thread; null means a worker must reload the roster. */
    fun current(): Roster? = published?.takeIf { it.storeRevision == AccountStore.revision() }

    suspend fun load(): Roster = current() ?: withContext(Dispatchers.IO) {
        mutex.withLock {
            current()?.let { return@withLock it }
            repeat(8) {
                val before = AccountStore.revision()
                val accounts = AccountStore.versioned(context)
                if (before != AccountStore.revision()) return@repeat
                val entries = accounts.map { Entry(it.account, it.configurationRevision, it.mailboxRevision) }
                val next = Roster(before, entries)
                // A concurrent edit makes current() reject this immediately.
                if (before == AccountStore.revision()) {
                    published = next
                    return@withLock next
                }
            }
            throw AccountStore.Unavailable()
        }
    }

    companion object {
        @Volatile private var singleton: Pair<Context, AccountDirectory>? = null
        fun get(context: Context): AccountDirectory {
            val app = context.applicationContext
            singleton?.takeIf { it.first === app }?.let { return it.second }
            return synchronized(this) {
                singleton?.takeIf { it.first === app }?.second ?: AccountDirectory(app).also {
                    singleton = app to it
                }
            }
        }
    }
}
