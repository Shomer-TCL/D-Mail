package com.shomer.email.ui

import com.shomer.email.db.MailDb
import com.shomer.email.mail.MailText
import com.shomer.email.mail.UidPaging

/** Identity and result checks shared by the worker-to-reader delivery boundaries. */
internal object ReaderCachePolicy {
    fun matches(row: MailDb.CachedMessage, accountId: String, folder: String,
                validity: Long, uid: Long): Boolean =
        validity > 0L && uid in 1L..UidPaging.MAX_UID && row.accountId == accountId &&
            row.folder == folder && row.uidValidity == validity && row.uid == uid

    fun failure(result: Result<MailDb.CachedMessage?>, accountId: String, folder: String,
                validity: Long, uid: Long): ReaderBodyFailure? {
        result.exceptionOrNull()?.let { return ReaderBodyFailure.from(it) }
        val row = result.getOrNull() ?: return ReaderBodyFailure.MISSING
        if (!matches(row, accountId, folder, validity, uid)) return ReaderBodyFailure.MAILBOX_CHANGED
        return when {
            row.bodyTooLarge -> ReaderBodyFailure.TOO_LARGE
            !row.bodyFetched -> ReaderBodyFailure.SERVER
            else -> null
        }
    }

    /** Preserve the existing exact reply/forward quote conversion without
     * reopening an evictable DB row or performing it on the UI thread. */
    fun prepareCompose(source: MailDb.CachedMessage): MessageComposeActions.PreparedSource {
        val copy = if (!source.bodyTooLarge && source.bodyFetched && source.bodyPlain.isNullOrBlank())
            source.bodyHtml?.takeUnless { it.isBlank() }?.let(MailText::htmlToPlainCopy)
        else null
        return MessageComposeActions.PreparedSource(source, copy?.text ?: source.bodyPlain, copy?.truncated == true)
    }
}
