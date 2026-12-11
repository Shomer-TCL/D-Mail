package com.shomer.email.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.shomer.email.R
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailText
import com.shomer.email.mail.ReplyRouting

internal object MessageComposeActions {
    fun needsFetch(source: MailDb.CachedMessage, replying: Boolean): Boolean =
        !source.bodyFetched || (replying && !source.hasReplyHeaders)

    fun loadSource(db: MailDb, account: MailAccount, source: MailDb.CachedMessage, replying: Boolean): MailDb.CachedMessage? {
        if (source.accountId != account.id || source.uidValidity <= 0) return null
        val cached = db.message(account.id, source.folder, source.uid, source.uidValidity) ?: return null
        if (cached.bodyTooLarge) return null
        if (!needsFetch(cached, replying)) return cached
        val full = ImapService(account, source.folder, source.uidValidity)
            .fetchMessage(source.uid, markSeen = false) ?: return null
        if (full.envelope.uid != source.uid || full.envelope.uidValidity != source.uidValidity) return null
        db.upsertEnvelope(account.id, source.folder, full.envelope)
        db.saveBody(account.id, source.folder, source.uid, full.body.plain, full.body.html, full.body.blockedParts,
            AttachmentOps.metasToJson(full.body.attachments), source.uidValidity)
        return db.message(account.id, source.folder, source.uid, source.uidValidity)
            ?.takeUnless { needsFetch(it, replying) }
    }

    private fun text(source: MailDb.CachedMessage): String? =
        source.bodyPlain?.takeIf { it.isNotBlank() } ?: source.bodyHtml?.let(MailText::htmlToPlain) ?: source.bodyPlain

    fun reply(context: Context, account: MailAccount, source: MailDb.CachedMessage, all: Boolean) {
        if (needsFetch(source, true)) { unavailable(context); return }
        val recipients = ReplyRouting.pick(account.email, source.fromEmail, source.replyToAddresses.orEmpty(),
            source.originalToAddresses.orEmpty(), source.originalCcAddresses.orEmpty(), all)
        if (recipients == null) {
            Toast.makeText(context, R.string.reply_recipient_missing, Toast.LENGTH_LONG).show()
            return
        }
        val quoted = text(source)?.takeIf { it.isNotBlank() }?.lines()?.joinToString("\n") { "> $it" }
        val refs = (source.refs.ifBlank { source.inReplyTo }.split(Regex("\\s+")) + source.messageId)
            .filter { it.isNotBlank() }.distinct().joinToString(" ")
        context.startActivity(composer(context, account)
            .putExtra(ComposeActivity.EXTRA_TO, recipients.to).putExtra(ComposeActivity.EXTRA_CC, recipients.cc)
            .putExtra(ComposeActivity.EXTRA_SUBJECT, prefixed(source.subject, "Re:"))
            .putExtra(ComposeActivity.EXTRA_BODY, quoted?.let { "\n\n$it" }.orEmpty())
            .putExtra(ComposeActivity.EXTRA_IN_REPLY_TO, source.messageId).putExtra(ComposeActivity.EXTRA_REFERENCES, refs))
    }

    fun forward(context: Context, account: MailAccount, source: MailDb.CachedMessage) {
        if (needsFetch(source, false)) { unavailable(context); return }
        val body = text(source)
        if (body.isNullOrBlank()) {
            Toast.makeText(context, R.string.forward_no_text, Toast.LENGTH_LONG).show()
            return
        }
        val header = context.getString(R.string.forward_header, source.fromName, source.fromEmail, source.subject)
        val draft = composer(context, account).putExtra(ComposeActivity.EXTRA_SUBJECT, prefixed(source.subject, "Fwd:"))
            .putExtra(ComposeActivity.EXTRA_BODY, "\n\n$header\n\n$body")
        if (source.blockedParts > 0 || source.hasAttachment) {
            AlertDialog.Builder(context).setMessage(R.string.forward_text_only_explanation)
                .setPositiveButton(R.string.forward_without_attachments) { _, _ -> context.startActivity(draft) }
                .setNegativeButton(android.R.string.cancel, null).show()
        } else context.startActivity(draft)
    }

    fun unavailable(context: Context) =
        Toast.makeText(context, R.string.compose_source_unavailable, Toast.LENGTH_LONG).show()

    private fun composer(context: Context, account: MailAccount) =
        Intent(context, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)

    private fun prefixed(subject: String, prefix: String) =
        if (subject.startsWith(prefix, ignoreCase = true)) subject else "$prefix $subject"
}
