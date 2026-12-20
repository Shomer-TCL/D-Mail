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

    // Keep only the initialized preferences handles, not decoded accounts. Reads
    // and compare-before-write still observe the most recent persisted values.
    private val prefsHandles = HashMap<String, SharedPreferences>()

    @Synchronized
    private fun prefs(context: Context, name: String = "dmail_accounts"): SharedPreferences =
        prefsHandles.getOrPut(name) {
            val app = context.applicationContext
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app, name, key, EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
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
        writeAccounts(p, list)
    }

    @Synchronized
    fun move(context: Context, id: String, delta: Int) = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        val current = read(p).toMutableList()
        val i = current.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in current.indices) return@checked
        val tmp = current[i]; current[i] = current[j]; current[j] = tmp
        writeAccounts(p, current)
    }

    /** Remove credentials and record a replayable cache purge in the same checked commit. */
    @Synchronized
    internal fun remove(context: Context, id: String) = checked {
        val p = prefs(context)
        migrateLegacy(context, p)
        val oldRaw = p.getString(ACCOUNTS, null)
        val remaining = read(p).filter { it.id != id }
        val oldCleanup = cleanupIds(p)
        val ok = p.edit().putString(ACCOUNTS, encode(remaining))
            .putStringSet(CLEANUP, oldCleanup + id).commit()
        if (!ok) {
            // A failed SharedPreferences commit can still update its in-memory map.
            p.edit().putString(ACCOUNTS, oldRaw).putStringSet(CLEANUP, oldCleanup).commit()
            throw Unavailable()
        }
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

    private fun writeAccounts(p: SharedPreferences, accounts: List<MailAccount>) {
        val old = p.getString(ACCOUNTS, null)
        if (!p.edit().putString(ACCOUNTS, encode(accounts)).commit()) {
            p.edit().putString(ACCOUNTS, old).commit()
            throw Unavailable()
        }
    }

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
            smtpUsername = nonBlank(field("smtpUsername", email))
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
        migrateLegacy(context, p)
    }
}
