package com.shomer.email.ui

import android.content.Context
import android.util.AtomicFile
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingTextBudget
import com.shomer.email.security.AccountStore
import org.json.JSONObject
import java.io.File

/** Incoming Share already crossed an Android intent. Do not parcel its
 * full text a second time; bind the private copy to the explicitly chosen
 * account revision and retire it after the editor journal is durable. */
internal class ShareTextSeed(context: Context) {
    private val ctx = context.applicationContext
    private val root = File(ctx.noBackupFilesDir, "share-text")

    fun stage(account: MailAccount, text: String): String? = AccountRemoval.withCurrentAccount(ctx, account) {
        if (text.toByteArray(Charsets.UTF_8).size > PendingTextBudget.MAX_BODY_BYTES) return@withCurrentAccount null
        val entry = AccountStore.versioned(ctx).firstOrNull { it.account == account } ?: return@withCurrentAccount null
        synchronized(lock) {
            if (!root.isDirectory && !root.mkdirs()) return@synchronized null
            root.listFiles().orEmpty().filter { expired(it) }.forEach { AtomicFile(it).delete() }
            if (root.listFiles().orEmpty().size >= 16) return@synchronized null
            val token = ComposerJournal.newKey()
            val bytes = JSONObject().put("account", account.id).put("revision", entry.configurationRevision)
                .put("text", text).toString().toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_FILE_BYTES) return@synchronized null
            val out = AtomicFile(file(token))
            val stream = out.startWrite()
            try {
                stream.write(bytes); stream.fd.sync(); out.finishWrite(stream)
                check(out.readFully().contentEquals(bytes))
                token
            } catch (e: Exception) {
                out.failWrite(stream); out.delete(); throw e
            }
        }
    }

    fun load(token: String, account: MailAccount): String? = AccountRemoval.withCurrentAccount(ctx, account) {
        if (!TOKEN.matches(token)) return@withCurrentAccount null
        val entry = AccountStore.versioned(ctx).firstOrNull { it.account == account } ?: return@withCurrentAccount null
        synchronized(lock) {
            val f = file(token)
            if (!f.isFile || expired(f) || f.length() !in 1L..MAX_FILE_BYTES.toLong()) return@synchronized null
            runCatching {
                val obj = JSONObject(AtomicFile(f).readFully().toString(Charsets.UTF_8))
                if (obj.getString("account") != account.id || obj.getString("revision") != entry.configurationRevision)
                    return@synchronized null
                obj.getString("text").takeIf { it.toByteArray(Charsets.UTF_8).size <= PendingTextBudget.MAX_BODY_BYTES }
            }.getOrNull()
        }
    }

    /** Account removal also purges unopened incoming text handoffs. */
    fun clearAccount(accountId: String) = synchronized(lock) {
        root.listFiles().orEmpty().forEach { f ->
            if (!f.name.removeSuffix(".json").matches(TOKEN) || f.length() !in 1L..MAX_FILE_BYTES.toLong())
                return@forEach
            val owner = runCatching { JSONObject(AtomicFile(f).readFully().toString(Charsets.UTF_8)).getString("account") }.getOrNull()
            if (owner == accountId) {
                AtomicFile(f).delete()
                check(!f.exists()) { "Could not remove account share text" }
            }
        }
    }

    fun retire(token: String) {
        if (TOKEN.matches(token)) synchronized(lock) { AtomicFile(file(token)).delete() }
    }
    fun retireSoon(token: String) = cleanup.execute { retire(token) }

    private fun file(token: String) = File(root, "$token.json")
    private fun expired(f: File) = System.currentTimeMillis() - f.lastModified() > 24L * 60 * 60 * 1000

    companion object {
        const val EXTRA = "shareTextSeed"
        private const val MAX_FILE_BYTES = 3 * 1024 * 1024
        private val TOKEN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val lock = Any()
        private val cleanup = java.util.concurrent.Executors.newSingleThreadExecutor()

        /** Exact UTF-8 prefix. No orphan surrogate and no wholesale loss via an EditText filter. */
        fun fit(text: String, maxBytes: Int): Pair<String, Boolean> {
            var i = 0
            var bytes = 0
            val limit = maxBytes.coerceAtLeast(0)
            while (i < text.length) {
                val ch = text[i]
                val pair = ch.isHighSurrogate() && text.getOrNull(i + 1)?.isLowSurrogate() == true
                val n = when {
                    pair -> 4
                    ch.code < 128 -> 1
                    ch.code < 2048 -> 2
                    ch.isSurrogate() -> 1 // Java's UTF-8 replacement for malformed UTF-16
                    else -> 3
                }
                if (bytes + n > limit) break
                bytes += n
                i += if (pair) 2 else 1
            }
            return text.substring(0, i) to (i < text.length)
        }
    }
}
