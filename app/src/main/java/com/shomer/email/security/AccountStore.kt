package com.shomer.email.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.shomer.email.mail.MailAccount
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Credentials live only in encrypted preferences backed by Android Keystore.
 * A malformed or unreadable store is not an empty store: never overwrite it.
 */
object AccountStore {
    class Unavailable : IllegalStateException("The encrypted account store is unavailable")

    private const val ACCOUNTS = "accounts"
    private const val LEGACY_DONE = "legacy_migrated"
    private const val LEGACY_CLEANUP = "legacy_cleanup_pending"
    private const val CLEANUP = "removed_pending_cleanup"
    private const val CONFIG_REVISIONS = "account_config_revisions"
    private const val MAILBOX_REVISIONS = "account_mailbox_revisions"

    // A process-only revision signal. Reading it never opens encrypted prefs or
    // blocks behind a writer; it contains no account data or credentials.
    private val rosterRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    internal val revisions: kotlinx.coroutines.flow.StateFlow<Long> = rosterRevision
    internal fun revision(): Long = rosterRevision.value
    private fun changed() { rosterRevision.value = rosterRevision.value + 1L }

    private fun prefs(context: Context, name: String = "dmail_accounts"): SharedPreferences {
        val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            context, name, key, EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun newId(): String = UUID.randomUUID().toString()

    private inline fun <T> checked(action: () -> T): T = try {
        action()
    } catch (e: Unavailable) {
        throw e
    } catch (_: Exception) {
        // Never propagate decoder/provider errors that could contain stored values.
        throw Unavailable()
    }

    @Synchronized
    fun list(context: Context): List<MailAccount> = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        read(p)
    }

    fun get(context: Context, id: String?): MailAccount? =
        id?.let { key -> list(context).firstOrNull { it.id == key } }

    internal data class Versioned(val account: MailAccount, val configurationRevision: String, val mailboxRevision: String)

    /**
     * Worker-only roster: old installations receive opaque revision tokens
     * without changing their credentials or account IDs. Each successful
     * record edit writes the account and its token in the same prefs commit.
     */
    @Synchronized
    internal fun versioned(context: Context): List<Versioned> = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        val accounts = read(p)
        val old = revisionMap(p)
        val oldMailboxes = revisionMap(p, MAILBOX_REVISIONS)
        val current = accounts.associate { it.id to (old[it.id] ?: newId()) }
        val mailboxes = accounts.associate { it.id to (oldMailboxes[it.id] ?: newId()) }
        if (current != old || mailboxes != oldMailboxes) {
            val raw = p.getString(CONFIG_REVISIONS, null)
            val mailboxRaw = p.getString(MAILBOX_REVISIONS, null)
            if (!p.edit().putString(CONFIG_REVISIONS, encodeRevisions(current))
                    .putString(MAILBOX_REVISIONS, encodeRevisions(mailboxes)).commit()) {
                p.edit().putString(CONFIG_REVISIONS, raw)
                    .putString(MAILBOX_REVISIONS, mailboxRaw).commit()
                throw Unavailable()
            }
            changed()
        }
        accounts.map { Versioned(it, current.getValue(it.id), mailboxes.getValue(it.id)) }
    }

    private fun revisionMap(p: SharedPreferences, key: String = CONFIG_REVISIONS): Map<String, String> = runCatching {
        val json = JSONObject(p.getString(key, null) ?: "{}")
        require(json.length() <= 256)
        json.keys().asSequence().mapNotNull { id ->
            val token = json.optString(id, "")
            val parsed = runCatching { UUID.fromString(token) }.getOrNull()
            if (parsed != null && parsed.toString() == token) id to token else null
        }.toMap()
    }.getOrDefault(emptyMap()) // corrupted metadata can only invalidate cached totals, not credentials

    private fun encodeRevisions(map: Map<String, String>) =
        JSONObject().apply { map.forEach { (id, token) -> put(id, token) } }.toString()

    /** Insert or replace by id, preserving list order. Caller does durable writes off-main. */
    @Synchronized
    fun save(context: Context, account: MailAccount) = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        replace(p, read(p), account)
    }

    /** Save only the exact record that was validated; null expected means insert-only. */
    @Synchronized
    internal fun saveIfCurrent(context: Context, account: MailAccount, expected: MailAccount?): Boolean = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        val stored = read(p)
        if (stored.firstOrNull { it.id == account.id } != expected) return@checked false
        replace(p, stored, account)
        true
    }

    private fun replace(p: SharedPreferences, previous: List<MailAccount>, account: MailAccount) {
        check(account.id !in cleanupIds(p))
        val list = previous.toMutableList()
        val index = list.indexOfFirst { it.id == account.id }
        if (index >= 0) list[index] = account else list.add(account)
        decode(encode(list))
        writeAccounts(p, list, previous)
        changed()
    }

    @Synchronized
    fun move(context: Context, id: String, delta: Int) = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        val previous = read(p)
        val current = previous.toMutableList()
        val i = current.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in current.indices) return@checked
        val tmp = current[i]; current[i] = current[j]; current[j] = tmp
        writeAccounts(p, current, previous)
        changed()
    }

    /** Remove credentials and record a replayable cache purge in the same checked commit. */
    @Synchronized
    internal fun remove(context: Context, id: String) = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        val oldRaw = p.getString(ACCOUNTS, null)
        val remaining = read(p).filter { it.id != id }
        val oldCleanup = cleanupIds(p)
        val oldRevisions = p.getString(CONFIG_REVISIONS, null)
        val oldMailboxes = p.getString(MAILBOX_REVISIONS, null)
        val revisions = revisionMap(p).filterKeys { it != id }
        val mailboxes = revisionMap(p, MAILBOX_REVISIONS).filterKeys { it != id }
        val ok = p.edit().putString(ACCOUNTS, encode(remaining))
            .putString(CONFIG_REVISIONS, encodeRevisions(revisions))
            .putString(MAILBOX_REVISIONS, encodeRevisions(mailboxes))
            .putStringSet(CLEANUP, oldCleanup + id).commit()
        if (!ok) {
            // A failed SharedPreferences commit can still update its in-memory map.
            p.edit().putString(ACCOUNTS, oldRaw).putString(CONFIG_REVISIONS, oldRevisions)
                .putString(MAILBOX_REVISIONS, oldMailboxes).putStringSet(CLEANUP, oldCleanup).commit()
            throw Unavailable()
        }
        changed()
    }

    @Synchronized
    internal fun pendingRemovals(context: Context): Set<String> = checked { cleanupIds(prefs(context)) }

    @Synchronized
    internal fun finishRemoval(context: Context, id: String) = checked {
        val p = prefs(context)
        val old = cleanupIds(p)
        if (id in old && !p.edit().putStringSet(CLEANUP, old - id).commit()) {
            p.edit().putStringSet(CLEANUP, old).commit()
            throw Unavailable()
        }
    }

    private fun cleanupIds(p: SharedPreferences): Set<String> = p.getStringSet(CLEANUP, emptySet()).orEmpty().toSet()

    private fun writeAccounts(p: SharedPreferences, accounts: List<MailAccount>, previous: List<MailAccount>) {
        val old = p.getString(ACCOUNTS, null)
        val oldRevisions = p.getString(CONFIG_REVISIONS, null)
        val oldMailboxes = p.getString(MAILBOX_REVISIONS, null)
        val known = revisionMap(p)
        val knownMailboxes = revisionMap(p, MAILBOX_REVISIONS)
        val prior = previous.associateBy { it.id }
        val revisions = accounts.associate { account ->
            account.id to (known[account.id]?.takeIf { prior[account.id] == account } ?: newId())
        }
        val mailboxes = accounts.associate { account ->
            account.id to (knownMailboxes[account.id]?.takeIf { sameMailbox(prior[account.id], account) } ?: newId())
        }
        if (!p.edit().putString(ACCOUNTS, encode(accounts))
                .putString(CONFIG_REVISIONS, encodeRevisions(revisions))
                .putString(MAILBOX_REVISIONS, encodeRevisions(mailboxes)).commit()) {
            p.edit().putString(ACCOUNTS, old).putString(CONFIG_REVISIONS, oldRevisions)
                .putString(MAILBOX_REVISIONS, oldMailboxes).commit()
            throw Unavailable()
        }
    }

    private fun sameMailbox(before: MailAccount?, after: MailAccount): Boolean =
        before != null && before.id == after.id && before.email == after.email &&
            before.imapHost == after.imapHost && before.imapPort == after.imapPort &&
            before.imapSsl == after.imapSsl && before.imapUsername == after.imapUsername

    private fun read(p: SharedPreferences) = p.getString(ACCOUNTS, null)?.let(::decode) ?: emptyList()

    internal fun encode(accounts: List<MailAccount>): String =
        JSONArray().apply { accounts.forEach { put(toJson(it)) } }.toString()

    /** Reject the entire record set on repairable corruption rather than allowing lossy edits. */
    internal fun decode(value: String): List<MailAccount> = checked {
        val arr = JSONArray(value)
        require(arr.length() <= 256)
        val rows = (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
        require(rows.distinctBy { it.id }.size == rows.size)
        rows
    }

    private fun toJson(a: MailAccount) = JSONObject().apply {
        put("id", a.id)
        put("displayName", a.displayName)
        put("senderName", a.senderName)
        put("email", a.email)
        put("password", a.password)
        put("imapHost", a.imapHost)
        put("imapPort", a.imapPort)
        put("imapSsl", a.imapSsl)
        put("smtpHost", a.smtpHost)
        put("smtpPort", a.smtpPort)
        put("smtpSsl", a.smtpSsl)
        put("imapUsername", a.imapUsername)
        put("smtpUsername", a.smtpUsername)
    }

    private fun fromJson(o: JSONObject): MailAccount {
        fun field(name: String, default: String? = null) =
            (if (o.has(name)) o.get(name) as? String else default)?.takeUnless { it.contains('\u0000') }
                ?: throw Unavailable()
        fun port(name: String, default: Int): Int {
            val value = if (o.has(name)) o.get(name) as? Int else default
            return value?.takeIf { it in 1..65535 } ?: throw Unavailable()
        }
        fun tls(name: String): Boolean =
            (if (o.has(name)) o.get(name) as? Boolean else true) ?: throw Unavailable()
        fun nonBlank(value: String) = value.also { require(it.isNotBlank()) }
        val email = nonBlank(field("email"))
        return MailAccount(
            id = nonBlank(field("id")),
            displayName = field("displayName", ""),
            email = email,
            password = nonBlank(field("password")),
            imapHost = nonBlank(field("imapHost")),
            imapPort = port("imapPort", 993),
            imapSsl = tls("imapSsl"),
            smtpHost = nonBlank(field("smtpHost")),
            smtpPort = port("smtpPort", 465),
            smtpSsl = tls("smtpSsl"),
            imapUsername = nonBlank(field("imapUsername", email)),
            smtpUsername = nonBlank(field("smtpUsername", email)),
            senderName = field("senderName", "").also { require(com.shomer.email.mail.SenderIdentity.validName(it)) }
        )
    }

    private fun migrateLegacy(context: Context, p: SharedPreferences) {
        if (p.getBoolean(LEGACY_CLEANUP, false)) {
            // The migrated credential/account ID has already committed. Retrying
            // legacy deletion can never create a second account or change its ID.
            runCatching {
                val old = prefs(context, "dmail_credentials")
                if (old.edit().clear().commit()) p.edit().remove(LEGACY_CLEANUP).commit()
            }
            return
        }
        if (p.contains(ACCOUNTS) || p.getBoolean(LEGACY_DONE, false)) return
        val old = prefs(context, "dmail_credentials")
        val keys = listOf("email", "password", "imapHost", "smtpHost")
        if (keys.none(old::contains)) {
            if (!p.edit().putBoolean(LEGACY_DONE, true).commit()) {
                p.edit().remove(LEGACY_DONE).commit()
                throw Unavailable()
            }
            return
        }
        val required = keys.associateWith {
            old.getString(it, null)?.takeIf(String::isNotBlank) ?: throw Unavailable()
        }
        val record = MailAccount(
            newId(), old.getString("displayName", "").orEmpty(), required.getValue("email"),
            required.getValue("password"), required.getValue("imapHost"),
            old.getInt("imapPort", 993), old.getBoolean("imapSsl", true), required.getValue("smtpHost"),
            old.getInt("smtpPort", 465), old.getBoolean("smtpSsl", true)
        )
        val raw = encode(listOf(record))
        decode(raw) // ensure no malformed legacy data replaces an unreadable store
        if (!p.edit().putString(ACCOUNTS, raw).putBoolean(LEGACY_DONE, true)
                .putBoolean(LEGACY_CLEANUP, true).commit()) {
            p.edit().remove(ACCOUNTS).remove(LEGACY_DONE).remove(LEGACY_CLEANUP).commit()
            throw Unavailable()
        }
        changed()
        migrateLegacy(context, p)
    }
}
