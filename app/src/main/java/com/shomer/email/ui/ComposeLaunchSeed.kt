package com.shomer.email.ui

import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import com.shomer.email.db.MailDb
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingTextBudget
import com.shomer.email.mail.ResponseOrigin
import com.shomer.email.security.AccountStore
import org.json.JSONObject
import java.io.File

/**
 * Private bounded handoff for a prepared reply/forward. The Intent only carries
 * a random token and small presentation extras. The exact text is never
 * squeezed to fit Binder, never fetched again on editor entry, and the seed
 * is retired only after an initial recovery checkpoint is durable.
 */
internal class ComposeLaunchSeed(context: Context) {
    private val ctx = context.applicationContext
    private val root = File(ctx.noBackupFilesDir, "compose-launch")
    data class Prepared(val token: String, val shortened: Boolean, val knownOlder: Int = 0,
                        val retainedOlder: Int = 0, val currentShortened: Boolean = false)
    data class Load(val pending: MailDb.Pending, val configurationRevision: String, val mailboxRevision: String)

    fun stage(intent: Intent, account: MailAccount, prefix: String, source: String, quote: Boolean,
              history: ComposeSeed.History = ComposeSeed.History.LATEST, completeSource: Boolean = true): Prepared? =
        AccountRemoval.withCurrentAccount(ctx, account) {
            val entry = AccountStore.versioned(ctx).firstOrNull { it.account == account } ?: return@withCurrentAccount null
            val origin = intent.getStringExtra(ComposeActivity.EXTRA_RESPONSE_ORIGIN).orEmpty()
            val response = ResponseOrigin.decode(origin) ?: return@withCurrentAccount null
            if (!response.matches(account) || MailDb.get(ctx).mailboxUidValidity(account.id, response.folder) != response.generation)
                return@withCurrentAccount null
            val signature = com.shomer.email.Settings.signature(ctx, account.id)
            val result = ComposeSeed.prepare(prefix, source, quote, signature, splitForward = response.forwarded,
                history = history, completeSource = completeSource) ?: return@withCurrentAccount null
            val pending = MailDb.Pending(accountId = account.id,
                to = intent.getStringExtra(ComposeActivity.EXTRA_TO).orEmpty(),
                cc = intent.getStringExtra(ComposeActivity.EXTRA_CC).orEmpty(),
                subject = intent.getStringExtra(ComposeActivity.EXTRA_SUBJECT).orEmpty(),
                body = result.split.full, replyQuoteOffset = result.split.offset,
                inReplyTo = intent.getStringExtra(ComposeActivity.EXTRA_IN_REPLY_TO).orEmpty(),
                refs = intent.getStringExtra(ComposeActivity.EXTRA_REFERENCES).orEmpty(), responseOrigin = origin)
            if (!PendingTextBudget.accepts(pending)) return@withCurrentAccount null
            synchronized(lock) {
                if (!root.isDirectory && !root.mkdirs()) return@synchronized null
                prune()
                if ((root.listFiles()?.size ?: MAX_SEEDS) >= MAX_SEEDS) return@synchronized null
                val token = ComposerJournal.newKey()
                val json = JSONObject().put("account", pending.accountId).put("configuration", entry.configurationRevision)
                    .put("mailbox", entry.mailboxRevision).put("to", pending.to).put("cc", pending.cc)
                    .put("subject", pending.subject).put("body", pending.body).put("offset", pending.replyQuoteOffset)
                    .put("inReplyTo", pending.inReplyTo).put("references", pending.refs).put("origin", pending.responseOrigin)
                val bytes = json.toString().toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_BYTES) return@synchronized null
                val target = AtomicFile(file(token))
                val stream = target.startWrite()
                try {
                    stream.write(bytes)
                    stream.fd.sync()
                    target.finishWrite(stream)
                    check(target.readFully().contentEquals(bytes))
                    Prepared(token, result.shortened, result.knownOlder, result.retainedOlder, result.currentShortened)
                } catch (e: Exception) {
                    target.failWrite(stream)
                    target.delete()
                    throw e
                }
            }
        }

    fun load(token: String, account: String?): Load? {
        if (!TOKEN.matches(token) || account.isNullOrBlank()) return null
        val json = synchronized(lock) {
            val f = file(token)
            if (!f.isFile || expired(f) || f.length() !in 1L..MAX_BYTES.toLong()) return null
            runCatching { JSONObject(AtomicFile(f).readFully().toString(Charsets.UTF_8)) }.getOrNull()
        } ?: return null
        return runCatching {
            if (json.getString("account") != account) return null
            val entry = AccountStore.versioned(ctx).firstOrNull { it.account.id == account } ?: return null
            val revision = json.getString("configuration")
            val mailbox = json.getString("mailbox")
            if (entry.configurationRevision != revision || entry.mailboxRevision != mailbox) return null
            val origin = json.getString("origin")
            val response = ResponseOrigin.decode(origin) ?: return null
            if (!response.matches(entry.account) ||
                MailDb.get(ctx).mailboxUidValidity(account, response.folder) != response.generation) return null
            val pending = MailDb.Pending(accountId = account, to = json.getString("to"), cc = json.getString("cc"),
                subject = json.getString("subject"), body = json.getString("body"), replyQuoteOffset = json.getInt("offset"),
                inReplyTo = json.getString("inReplyTo"), refs = json.getString("references"), responseOrigin = origin, updatedMillis = 0L)
            if (!PendingTextBudget.accepts(pending)) return null
            Load(pending, revision, mailbox)
        }.getOrNull()
    }

    fun retireSoon(token: String) {
        if (TOKEN.matches(token)) cleanup.execute { retire(token) }
    }

    fun retire(token: String) {
        if (TOKEN.matches(token)) synchronized(lock) { AtomicFile(file(token)).delete() }
    }

    private fun file(token: String) = File(root, "$token.json")
    private fun expired(file: File): Boolean = System.currentTimeMillis() - file.lastModified() > TTL
    private fun prune() {
        root.listFiles()?.forEach { file ->
            if (file.name.removeSuffix(".json").matches(TOKEN) && expired(file)) AtomicFile(file).delete()
        }
    }

    companion object {
        const val EXTRA = "composeLaunchSeed"
        private const val MAX_SEEDS = 16
        // JSON may escape controls, so allowance exceeds the independently
        // checked UTF-8 draft/header budget. Nothing here enters Binder.
        private const val MAX_BYTES = 3 * 1024 * 1024
        private const val TTL = 24 * 60 * 60 * 1000L
        private val TOKEN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val lock = Any()
        private val cleanup = java.util.concurrent.Executors.newSingleThreadExecutor()
    }
}
