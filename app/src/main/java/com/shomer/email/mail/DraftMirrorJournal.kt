package com.shomer.email.mail

import android.content.Context
import com.shomer.email.db.MailDb
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** Records only the sync operation, never a second copy of the draft body. */
internal class DraftMirrorJournal(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("draft_mirror_v1", Context.MODE_PRIVATE)
    data class Entry(
        val account: String, val version: String, val folder: String = "",
        val messageId: String = "", val validity: Long = 0, val uid: Long = 0, val status: String = ""
    ) {
        val staged get() = messageId.isNotEmpty()
    }

    fun get(id: Long): Entry? = prefs.getString(id.toString(), null)?.let {
        val j = JSONObject(it)
        Entry(j.getString("account"), j.getString("version"), j.getString("folder"),
            j.getString("messageId"), j.getLong("validity"), j.getLong("uid"), j.getString("status"))
    }

    fun put(id: Long, entry: Entry) = check(prefs.edit().putString(id.toString(), JSONObject()
        .put("account", entry.account).put("version", entry.version).put("folder", entry.folder)
        .put("messageId", entry.messageId).put("validity", entry.validity).put("uid", entry.uid)
        .put("status", entry.status).toString()).commit()) { "Draft sync journal not saved" }

    fun clear(id: Long) = check(prefs.edit().remove(id.toString()).commit())

    companion object {
        const val SYNCED = "synced"
        const val UNCONFIRMED = "unconfirmed"
        const val NO_FOLDER = "no_folder"
        const val NO_SAFE_DELETE = "no_safe_delete"
        const val ACCOUNT = "account"
        const val FAILED = "failed"
        const val GENERATION_CHANGED = "generation_changed"

        fun reconcile(entry: Entry, found: ImapService.DraftCopy?): ImapService.DraftCopy {
            check(entry.staged)
            if (found == null || found.uid <= 0 || found.uidValidity != entry.validity ||
                (entry.uid > 0 && found.uid != entry.uid)) throw ImapService.DraftCopyUnconfirmed()
            return found
        }

        fun token() = "<dmail-draft-${UUID.randomUUID()}@draft.local>"
        fun version(p: MailDb.Pending): String {
            val fields = JSONArray(listOf(p.accountId, p.to, p.cc, p.subject, p.body, p.inReplyTo, p.refs))
            p.files.forEach { fields.put(JSONArray(listOf(it.path, it.name, it.mime))) }
            return MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
