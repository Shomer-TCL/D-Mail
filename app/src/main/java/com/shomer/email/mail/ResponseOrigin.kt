package com.shomer.email.mail

import com.shomer.email.db.MailDb
import org.json.JSONObject
import java.security.MessageDigest

/** Exact source identity, carried locally through draft and outbox, never in outgoing MIME. */
internal data class ResponseOrigin(val folder: String, val generation: Long, val uid: Long,
                                   val forwarded: Boolean, val route: String) {
    fun encode(): String = JSONObject().put("folder", folder).put("generation", generation)
        .put("uid", uid).put("forwarded", forwarded).put("route", route).toString()

    fun matches(account: MailAccount) = route == mailboxRoute(account)

    companion object {
        private fun mailboxRoute(account: MailAccount): String =
            MessageDigest.getInstance("SHA-256").digest(JSONObject()
                .put("id", account.id).put("host", account.imapHost).put("port", account.imapPort)
                .put("ssl", account.imapSsl).put("user", account.imapUsername).toString()
                .toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

        fun of(account: MailAccount, source: MailDb.CachedMessage, forwarded: Boolean): String =
            if (source.accountId == account.id && source.uidValidity > 0L && source.uid in 1..UidPaging.MAX_UID &&
                source.folder.isNotBlank() && source.folder.length <= 1024)
                ResponseOrigin(source.folder, source.uidValidity, source.uid, forwarded, mailboxRoute(account)).encode()
            else ""

        fun decode(raw: String): ResponseOrigin? = runCatching {
            if (raw.length > 8192) return null
            val j = JSONObject(raw)
            ResponseOrigin(j.getString("folder"), j.getLong("generation"), j.getLong("uid"),
                j.getBoolean("forwarded"), j.getString("route")).takeIf {
                it.folder.isNotBlank() && it.folder.length <= 1024 && it.generation > 0L &&
                    it.uid in 1..UidPaging.MAX_UID && it.route.matches(Regex("[0-9a-f]{64}"))
            }
        }.getOrNull()
    }
}
