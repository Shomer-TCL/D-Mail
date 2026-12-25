package com.shomer.email.ui

import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.shomer.email.R
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ListUnsubscribe
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.AccountRemoval
import android.content.Context
import android.content.DialogInterface
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.SenderIdentity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only the selected message's advertised safe mailto; never opens a URL or sends without confirmation. */
internal object ReaderUnsubscribe {
    /** One read-only legacy header refresh on cached Reader entry; never a polling loop. */
    suspend fun refreshMissingHeader(context: Context, db: MailDb, account: MailAccount,
        source: MailDb.CachedMessage) = withContext(Dispatchers.IO) {
        if (source.accountId != account.id || source.uidValidity <= 0L || source.listUnsubscribe != null ||
            db.mailboxUidValidity(account.id, source.folder) != source.uidValidity ||
            !runCatching { PendingMail.isOnline(context) }.getOrDefault(false)) return@withContext
        if (runCatching { AccountRemoval.withCurrentAccount(context, account) { true } }.getOrNull() != true)
            return@withContext
        val header = runCatching {
            ImapService(account, source.folder, source.uidValidity).fetchListUnsubscribe(source.uid)
        }.getOrNull() ?: return@withContext
        runCatching { AccountRemoval.withCurrentAccount(context, account) { db.fillListUnsubscribe(source, header) } }
        Unit
    }

    fun offer(activity: ReadActivity, db: MailDb, account: MailAccount, source: MailDb.CachedMessage,
        isCurrent: () -> Boolean): AlertDialog? {
        if (!isCurrent()) return null
        val request = ListUnsubscribe.parse(source.listUnsubscribe) ?: return null
        val previous = runCatching { db.unsubscribeStatus(source) }.getOrElse {
            toast(activity, R.string.unsubscribe_unavailable)
            return null
        }
        if (previous != null) {
            toast(activity, previous.message())
            return null
        }
        val confirmation = activity.getString(R.string.unsubscribe_confirmation,
            SenderIdentity.effectiveName(account), account.email, request.recipient,
            request.subject.ifEmpty { activity.getString(R.string.unsubscribe_empty) },
            request.body.ifEmpty { activity.getString(R.string.unsubscribe_empty) })
        var confirmed = false
        return AlertDialog.Builder(activity)
            .setTitle(R.string.action_unsubscribe)
            .setMessage(confirmation)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.unsubscribe_send) { _, _ ->
                // Dialog owns the window; foreground/current-message guard excludes window focus.
                if (confirmed || !isCurrent()) return@setPositiveButton
                confirmed = true
                val ctx = activity.applicationContext
                activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val result = withContext(Dispatchers.IO + NonCancellable) {
                        // Once explicitly confirmed, persist even if the activity closes.
                        runCatching { PendingMail.queueUnsubscribe(ctx, account, source, request) }
                    }
                    if (result.isFailure) toast(activity, R.string.unsubscribe_unavailable)
                    else if (result.getOrNull() == null) {
                        val status = runCatching { db.unsubscribeStatus(source) }.getOrNull()
                        toast(activity, status?.message() ?: R.string.unsubscribe_already_requested)
                    } else {
                        val online = runCatching { PendingMail.isOnline(ctx) }.getOrDefault(false)
                        toast(activity, if (online) R.string.outbox_queued else R.string.outbox_queued_offline)
                    }
                }
            }
            .showWithSoftKeys().also { dialog ->
                dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.apply {
                    isFocusableInTouchMode = true
                    requestFocus()
                }
            }
    }

    private fun MailDb.UnsubscribeStatus.message() = when (this) {
        MailDb.UnsubscribeStatus.QUEUED -> R.string.unsubscribe_already_requested
        MailDb.UnsubscribeStatus.ACCEPTED -> R.string.unsubscribe_already_accepted
        MailDb.UnsubscribeStatus.UNCERTAIN -> R.string.unsubscribe_uncertain
    }

    private fun toast(activity: ReadActivity, message: Int) =
        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()
}
