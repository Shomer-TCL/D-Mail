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
                    val saved = db.saveBody(account.id, source.folder, source.uid, full.body.plain, full.body.html, full.body.blockedParts,
                        AttachmentOps.metasToJson(full.body.attachments), source.uidValidity,
                        plainPartial = full.body.plainPartial, htmlPartial = full.body.htmlPartial,
                        attachmentsPartial = full.body.attachmentsPartial)
                    current()?.takeIf { saved || it.bodyFetched }
                }
                if (loaded != null && !needsFetch(loaded, replying)) return prepare(loaded)
                if (!replying && loaded == null) return null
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

    private fun prepare(source: MailDb.CachedMessage): PreparedSource =
        ReaderCachePolicy.prepareCompose(source)

    suspend fun reply(context: Context, account: MailAccount, source: MailDb.CachedMessage, all: Boolean,
              valid: () -> Boolean = { true }): AlertDialog? = reply(context, account, prepare(source), all, valid)

    suspend fun reply(context: Context, account: MailAccount, prepared: PreparedSource, all: Boolean,
              valid: () -> Boolean = { true }): AlertDialog? {
        val source = prepared.message
        if (!source.hasReplyHeaders || !valid()) { unavailable(context); return null }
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
        // Only actual selected outgoing headers count against the pending
        // budget. A large unused original Cc must not block normal Reply.
        if (listOf(recipients.to, recipients.cc, prefixed(source.subject, "Re:"), source.messageId, refs)
                .sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() } > com.shomer.email.mail.PendingTextBudget.MAX_HEADER_BYTES) {
            headerTooLarge(context)
            return null
        }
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
        val staged = ArrayList<ComposeLaunchSeed.Prepared>()
        var extraMore: ComposeLaunchSeed.Prepared? = null
        var extraNone: ComposeLaunchSeed.Prepared? = null
        var withoutAnyQuote = false
        val prepared = try {
            withContext(Dispatchers.IO) {
                fun stage(history: ComposeSeed.History): ComposeLaunchSeed.Prepared? =
                    store.stage(draft, account, prefix, text, quote, history,
                        completeSource = !sourceShortened)?.also(staged::add)
                val normal = stage(ComposeSeed.History.LATEST) ?: return@withContext null
                if (normal.retainedOlder < normal.knownOlder) {
                    extraMore = stage(ComposeSeed.History.MORE)?.takeIf { it.retainedOlder > normal.retainedOlder }
                    if (normal.retainedOlder > 0)
                        extraNone = stage(ComposeSeed.History.CURRENT_ONLY)
                }
                if (extraNone == null && quote && (normal.currentShortened || sourceShortened)) {
                    // Current text alone may not fit or be complete. A reply
                    // without a quotation remains useful and preserves original mail.
                    extraNone = stage(ComposeSeed.History.NONE)
                    withoutAnyQuote = extraNone != null
                }
                normal
            }
        } catch (e: CancellationException) { staged.forEach { store.retireSoon(it.token) }; throw e }
        catch (_: Exception) { null }
        if (prepared == null) {
            staged.forEach { store.retireSoon(it.token) }
            unavailable(context)
            return null
        }
        var started: String? = null
        fun retireUnused() = staged.filter { it.token != started }.forEach { store.retireSoon(it.token) }
        fun open(choice: ComposeLaunchSeed.Prepared): Boolean {
            if (!valid() || started != null) { retireUnused(); return false }
            draft.putExtra(ComposeLaunchSeed.EXTRA, choice.token)
            val opened = runCatching { context.startActivity(draft) }.isSuccess
            if (opened) started = choice.token
            retireUnused()
            return opened
        }
        if (!valid()) { retireUnused(); return null }
        fun notes(choice: ComposeLaunchSeed.Prepared): List<String> = buildList {
            if (unquoted) add(context.getString(R.string.compose_original_not_available))
            if (sourceShortened && !(withoutAnyQuote && choice == extraNone))
                add(context.getString(R.string.compose_quote_partial_source))
            if (choice.currentShortened) add(context.getString(R.string.compose_quote_truncated))
            if (choice.retainedOlder < choice.knownOlder)
                add(context.getString(R.string.compose_quote_older_omitted, choice.knownOlder - choice.retainedOlder))
            if (attachmentsExcluded) add(context.getString(R.string.forward_text_only_explanation))
        }
        val warning = notes(prepared)
        if (warning.isEmpty()) {
            open(prepared)
            return null
        }

        val choices = buildList {
            if (extraMore != null || extraNone != null) {
                val normalLabel = if (prepared.knownOlder > 0)
                    context.getString(R.string.compose_quote_keep_recent, prepared.retainedOlder)
                    else context.getString(R.string.compose_quote_keep_available)
                add(normalLabel to prepared)
                extraMore?.let { add(context.getString(R.string.compose_quote_include_more, it.retainedOlder) to it) }
                extraNone?.let {
                    val label = if (withoutAnyQuote) R.string.compose_quote_no_quote else R.string.compose_quote_current_only
                    add(context.getString(label) to it)
                }
            }
        }
        // Dismiss listener belongs to the caller. All inactive alternatives are
        // retired on cancellation/ownership loss. Only the selected exact seed
        // reaches the new editor and its durable recovery checkpoint.
        val dialog = if (choices.isEmpty()) AlertDialog.Builder(context).setMessage(warning.joinToString("\n\n"))
            .setPositiveButton(R.string.compose_continue) { _, _ -> open(prepared) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> retireUnused() }
            .setOnCancelListener { retireUnused() }
            .show().apply { wireExplicitConfirmationKeys(focusPositive = true) }
        else AlertDialog.Builder(context).setTitle(R.string.compose_quote_history_options)
            .setItems(choices.mapIndexed { index, pair ->
                val details = if (index == 0) warning else notes(pair.second)
                (listOf(pair.first) + details).joinToString("\n")
            }.toTypedArray()) { _, index -> choices.getOrNull(index)?.second?.let(::open) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> retireUnused() }
            .setOnCancelListener { retireUnused() }
            .showWithSoftKeys().apply {
                listView?.apply { isFocusableInTouchMode = true; requestFocus(); setSelection(0) }
            }
        return dialog.apply {
            window?.decorView?.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) = Unit
                override fun onViewDetachedFromWindow(v: android.view.View) {
                    v.removeOnAttachStateChangeListener(this)
                    if (started == null) retireUnused()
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
