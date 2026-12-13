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
        val metadata = listOf(account.id, account.email, source.subject, source.fromEmail,
            source.replyToAddresses.orEmpty(), source.originalToAddresses.orEmpty(),
            source.originalCcAddresses.orEmpty(), source.messageId, source.refs, source.inReplyTo)
        if (metadata.sumOf { it.length.toLong() } > ComposeSeed.MAX_HEADER_CHARS) {
            headerTooLarge(context)
            return
        }
        val recipients = ReplyRouting.pick(account.email, source.fromEmail, source.replyToAddresses.orEmpty(),
            source.originalToAddresses.orEmpty(), source.originalCcAddresses.orEmpty(), all)
        if (recipients == null) {
            Toast.makeText(context, R.string.reply_recipient_missing, Toast.LENGTH_LONG).show()
            return
        }
        val original = text(source)?.takeIf { it.isNotBlank() }
        val refs = (source.refs.ifBlank { source.inReplyTo }.split(Regex("\\s+")) + source.messageId)
            .filter { it.isNotBlank() }.distinct().joinToString(" ")
        val draft = composer(context, account)
            .putExtra(ComposeActivity.EXTRA_TO, recipients.to).putExtra(ComposeActivity.EXTRA_CC, recipients.cc)
            .putExtra(ComposeActivity.EXTRA_SUBJECT, prefixed(source.subject, "Re:"))
            .putExtra(ComposeActivity.EXTRA_IN_REPLY_TO, source.messageId).putExtra(ComposeActivity.EXTRA_REFERENCES, refs)
        launch(context, draft, if (original == null) "" else "\n\n", original.orEmpty(),
            quote = original != null, attachmentsExcluded = false)
    }

    fun forward(context: Context, account: MailAccount, source: MailDb.CachedMessage) {
        if (needsFetch(source, false)) { unavailable(context); return }
        val metadata = listOf(account.id, source.subject, source.fromName, source.fromEmail)
        if (metadata.sumOf { it.length.toLong() } > ComposeSeed.MAX_HEADER_CHARS) {
            headerTooLarge(context)
            return
        }
        val body = text(source)
        if (body.isNullOrBlank()) {
            Toast.makeText(context, R.string.forward_no_text, Toast.LENGTH_LONG).show()
            return
        }
        val header = context.getString(R.string.forward_header, source.fromName, source.fromEmail, source.subject)
        val draft = composer(context, account).putExtra(ComposeActivity.EXTRA_SUBJECT, prefixed(source.subject, "Fwd:"))
        launch(context, draft, "\n\n$header\n\n", body,
            quote = false, attachmentsExcluded = source.blockedParts > 0 || source.hasAttachment)
    }

    private fun launch(context: Context, draft: Intent, prefix: String, text: String,
                       quote: Boolean, attachmentsExcluded: Boolean) {
        val body = ComposeSeed.putBody(draft, prefix, text, quote)
        if (body == null) {
            headerTooLarge(context)
            return
        }
        val notes = buildList {
            if (body.truncated) add(context.getString(R.string.compose_quote_truncated))
            if (attachmentsExcluded) add(context.getString(R.string.forward_text_only_explanation))
        }
        if (notes.isEmpty()) context.startActivity(draft)
        else {
            val dialog = AlertDialog.Builder(context).setMessage(notes.joinToString("\n\n"))
                .setPositiveButton(if (body.truncated) R.string.compose_use_shortened_text
                    else R.string.forward_without_attachments) { _, _ -> context.startActivity(draft) }
                .setNegativeButton(android.R.string.cancel, null).show()
            dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).apply {
                isFocusableInTouchMode = true
                requestFocus()
            }
        }
    }

    private fun headerTooLarge(context: Context) =
        Toast.makeText(context, R.string.compose_headers_too_large, Toast.LENGTH_LONG).show()

    fun unavailable(context: Context) =
        Toast.makeText(context, R.string.compose_source_unavailable, Toast.LENGTH_LONG).show()

    private fun composer(context: Context, account: MailAccount) =
        Intent(context, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)

    private fun prefixed(subject: String, prefix: String) =
        if (subject.startsWith(prefix, ignoreCase = true)) subject else "$prefix $subject"
}
