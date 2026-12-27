package com.shomer.email.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.shomer.email.R
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailText
import com.shomer.email.mail.ReplyRouting

internal object MessageComposeActions {
    fun needsFetch(source: MailDb.CachedMessage, replying: Boolean): Boolean =
        !source.bodyFetched || (replying && !source.hasReplyHeaders)

    data class PreparedSource(val message: MailDb.CachedMessage, val bodyText: String?, val shortened: Boolean)

    fun loadSource(context: Context, db: MailDb, account: MailAccount, source: MailDb.CachedMessage,
                   replying: Boolean, preferHeaders: Boolean = false): MailDb.CachedMessage? =
        loadPreparedSource(context, db, account, source, replying, preferHeaders)?.let {
            it.message.copy(bodyPlain = it.bodyText)
        }

    fun loadPreparedSource(context: Context, db: MailDb, account: MailAccount, source: MailDb.CachedMessage,
                           replying: Boolean, preferHeaders: Boolean = false): PreparedSource? {
        if (source.accountId != account.id || source.uidValidity <= 0) return null
        if (db.mailboxUidValidity(account.id, source.folder) != source.uidValidity) return null
        val cached = db.message(account.id, source.folder, source.uid, source.uidValidity) ?: return null
        if (!cached.bodyTooLarge && !needsFetch(cached, replying)) return prepare(cached)
        val service = ImapService(account, source.folder, source.uidValidity)
        fun current() = db.message(account.id, source.folder, source.uid, source.uidValidity)
        if (!cached.bodyTooLarge && !preferHeaders) {
            try {
                val full = service.fetchMessage(source.uid, markSeen = false) ?: return null
                if (full.envelope.uid != source.uid || full.envelope.uidValidity != source.uidValidity) return null
                val loaded = AccountRemoval.withCurrentAccount(context, account) {
                    db.upsertEnvelope(account.id, source.folder, full.envelope)
                    db.saveBody(account.id, source.folder, source.uid, full.body.plain, full.body.html, full.body.blockedParts,
                        AttachmentOps.metasToJson(full.body.attachments), source.uidValidity)
                    current()
                }
                if (loaded == null || !needsFetch(loaded, replying)) return loaded?.let(::prepare)
            } catch (e: CancellationException) { throw e }
            catch (e: AccountStore.Unavailable) { throw e }
            catch (e: ImapService.MailboxChanged) { throw e }
            catch (e: Exception) { if (!replying) throw e }
        }
        if (!replying) return null
        // Recheck the exact live UID and get addressing/thread headers without
        // downloading text or trusting a possibly reused UID from another epoch.
        val envelope = service.fetchReplyEnvelope(source.uid) ?: return null
        if (envelope.uid != source.uid || envelope.uidValidity != source.uidValidity) return null
        return AccountRemoval.withCurrentAccount(context, account) {
            db.upsertEnvelope(account.id, source.folder, envelope.copy(hasAttachment = cached.hasAttachment))
            current()?.takeIf { it.hasReplyHeaders && !needsFreshMailbox(db, source) }
        }?.let(::prepare)
    }

    private fun needsFreshMailbox(db: MailDb, source: MailDb.CachedMessage) =
        db.mailboxUidValidity(source.accountId, source.folder) != source.uidValidity

    private fun prepare(source: MailDb.CachedMessage): PreparedSource {
        val copy = if (!source.bodyTooLarge && source.bodyFetched && source.bodyPlain.isNullOrBlank())
            source.bodyHtml?.takeUnless { it.isBlank() }?.let(MailText::htmlToPlainCopy)
        else null
        return PreparedSource(source, copy?.text ?: source.bodyPlain, copy?.truncated == true)
    }

    suspend fun reply(context: Context, account: MailAccount, source: MailDb.CachedMessage, all: Boolean,
              valid: () -> Boolean = { true }): AlertDialog? = reply(context, account, prepare(source), all, valid)

    suspend fun reply(context: Context, account: MailAccount, prepared: PreparedSource, all: Boolean,
              valid: () -> Boolean = { true }): AlertDialog? {
        val source = prepared.message
        if (!source.hasReplyHeaders || !valid()) { unavailable(context); return null }
        val metadata = listOf(account.id, account.email, source.subject, source.fromEmail,
            source.replyToAddresses.orEmpty(), source.originalToAddresses.orEmpty(),
            source.originalCcAddresses.orEmpty(), source.messageId, source.refs, source.inReplyTo)
        if (metadata.sumOf { it.length.toLong() } > ComposeSeed.MAX_HEADER_CHARS) {
            headerTooLarge(context)
            return null
        }
        val recipients = ReplyRouting.pick(account.email, source.fromEmail, source.replyToAddresses.orEmpty(),
            source.originalToAddresses.orEmpty(), source.originalCcAddresses.orEmpty(), all)
        if (recipients == null) {
            Toast.makeText(context, R.string.reply_recipient_missing, Toast.LENGTH_LONG).show()
            return null
        }
        val original = if (source.bodyTooLarge || !source.bodyFetched) null
            else prepared.bodyText?.takeIf { it.isNotBlank() }
        val unquoted = source.bodyTooLarge || !source.bodyFetched || (prepared.shortened && original == null)
        val refs = (source.refs.ifBlank { source.inReplyTo }.split(Regex("\\s+")) + source.messageId)
            .filter { it.isNotBlank() }.distinct().joinToString(" ")
        val draft = composer(context, account)
            .putExtra(ComposeActivity.EXTRA_FOCUS_REPLY_BODY, true)
            .putExtra(ComposeActivity.EXTRA_RESPONSE_ORIGIN, com.shomer.email.mail.ResponseOrigin.of(account, source, false))
            .putExtra(ComposeActivity.EXTRA_TO, recipients.to).putExtra(ComposeActivity.EXTRA_CC, recipients.cc)
            .putExtra(ComposeActivity.EXTRA_SUBJECT, prefixed(source.subject, "Re:"))
            .putExtra(ComposeActivity.EXTRA_IN_REPLY_TO, source.messageId).putExtra(ComposeActivity.EXTRA_REFERENCES, refs)
        return launch(context, account, draft, if (original == null) "" else "\n\n", original.orEmpty(),
            quote = original != null, attachmentsExcluded = false, unquoted = unquoted,
            sourceShortened = prepared.shortened, valid = valid)
    }

    suspend fun forward(context: Context, account: MailAccount, source: MailDb.CachedMessage,
                valid: () -> Boolean = { true }): AlertDialog? = forward(context, account, prepare(source), valid)

    suspend fun forward(context: Context, account: MailAccount, prepared: PreparedSource,
                valid: () -> Boolean = { true }): AlertDialog? {
        val source = prepared.message
        if (needsFetch(source, false) || !valid()) { unavailable(context); return null }
        val metadata = listOf(account.id, source.subject, source.fromName, source.fromEmail)
        if (metadata.sumOf { it.length.toLong() } > ComposeSeed.MAX_HEADER_CHARS) {
            headerTooLarge(context)
            return null
        }
        val body = prepared.bodyText
        if (body.isNullOrBlank()) {
            val notice = if (prepared.shortened) R.string.forward_no_text_after_shortening else R.string.forward_no_text
            Toast.makeText(context, notice, Toast.LENGTH_LONG).show()
            return null
        }
        val header = context.getString(R.string.forward_header, source.fromName, source.fromEmail, source.subject)
        val draft = composer(context, account).putExtra(ComposeActivity.EXTRA_SUBJECT, prefixed(source.subject, "Fwd:"))
            .putExtra(ComposeActivity.EXTRA_RESPONSE_ORIGIN, com.shomer.email.mail.ResponseOrigin.of(account, source, true))
        return launch(context, account, draft, "\n\n$header\n\n", body,
            quote = false, attachmentsExcluded = source.blockedParts > 0 || source.hasAttachment,
            unquoted = false, sourceShortened = prepared.shortened, valid = valid)
    }

    private suspend fun launch(context: Context, account: MailAccount, draft: Intent, prefix: String, text: String,
                       quote: Boolean, attachmentsExcluded: Boolean, unquoted: Boolean,
                       sourceShortened: Boolean, valid: () -> Boolean): AlertDialog? {
        if (!valid()) return null
        val store = ComposeLaunchSeed(context)
        var staged: ComposeLaunchSeed.Prepared? = null
        val prepared = try {
            withContext(Dispatchers.IO) { staged = store.stage(draft, account, prefix, text, quote); staged }
        } catch (e: CancellationException) { staged?.let { store.retireSoon(it.token) }; throw e }
        catch (_: Exception) { null }
        if (prepared == null) {
            unavailable(context)
            return null
        }
        draft.putExtra(ComposeLaunchSeed.EXTRA, prepared.token)
        // Cleanup is small, private and independent of Activity lifetime.
        fun retire() = store.retireSoon(prepared.token)
        var started = false
        fun open(): Boolean {
            if (!valid()) { retire(); return false }
            started = runCatching { context.startActivity(draft) }.isSuccess
            if (!started) retire()
            return started
        }
        if (!valid()) { retire(); return null }
        val notes = buildList {
            if (unquoted) add(context.getString(R.string.compose_original_not_available))
            if (sourceShortened || prepared.shortened) add(context.getString(R.string.compose_quote_truncated))
            if (attachmentsExcluded) add(context.getString(R.string.forward_text_only_explanation))
        }
        if (notes.isEmpty()) {
            open()
            return null
        }
        // Dismiss listener is owned by the caller; explicit cancel and Back
        // clean up immediately. Other obsolete launches expire automatically.
        return AlertDialog.Builder(context).setMessage(notes.joinToString("\n\n"))
            .setPositiveButton(R.string.compose_continue) { _, _ -> open() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> retire() }
            .setOnCancelListener { retire() }
            .show().apply {
                wireExplicitConfirmationKeys(focusPositive = true)
                // The calling screen owns OnDismissListener. Retire a canceled
                // or obsolete dialog handoff even when it uses dismiss() not cancel().
                window?.decorView?.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: android.view.View) = Unit
                    override fun onViewDetachedFromWindow(v: android.view.View) {
                        v.removeOnAttachStateChangeListener(this)
                        if (!started) retire()
                    }
                })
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
