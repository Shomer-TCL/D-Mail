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

    /** Worker metadata may refresh after the disposable body was evicted.
     * Preserve the immutable, qualified body already being shown, including
     * completeness flags, never borrow text across UID or mailbox epochs. */
    fun preserveDisplayedBody(latest: MailDb.CachedMessage, displayed: MailDb.CachedMessage?): MailDb.CachedMessage {
        if (displayed == null || latest.bodyFetched && !latest.bodyTooLarge ||
            !displayed.bodyFetched || displayed.bodyTooLarge ||
            !matches(displayed, latest.accountId, latest.folder, latest.uidValidity, latest.uid)) return latest
        return latest.copy(bodyPlain = displayed.bodyPlain, bodyHtml = displayed.bodyHtml,
            bodyFetched = true, bodyTooLarge = false, blockedParts = displayed.blockedParts,
            attachmentsJson = displayed.attachmentsJson, bodyPlainPartial = displayed.bodyPlainPartial,
            bodyHtmlPartial = displayed.bodyHtmlPartial, attachmentMetadataPartial = displayed.attachmentMetadataPartial)
    }

    /** Choose a complete usable alternate before a partial preferred one.
     * The selected source's actual coverage controls the reply/forward
     * shortening acknowledgement, including plain text and cache eviction. */
    fun prepareCompose(source: MailDb.CachedMessage): MessageComposeActions.PreparedSource {
        if (source.bodyTooLarge || !source.bodyFetched)
            return MessageComposeActions.PreparedSource(source, null, false)
        val plain = source.bodyPlain?.takeIf { it.isNotBlank() }
        if (plain != null && !source.bodyPlainPartial)
            return MessageComposeActions.PreparedSource(source, plain, false)
        val html = source.bodyHtml?.takeIf { it.isNotBlank() }
        // Preserve an available plain prefix if the alternative is also
        // incomplete, or contains no readable text (e.g. image-only HTML).
        if (html != null && (plain == null || !source.bodyHtmlPartial)) {
            val copy = MailText.htmlToPlainCopy(html)
            if (copy.text.isNotBlank() || plain == null) {
                return MessageComposeActions.PreparedSource(source, copy.text,
                    source.bodyHtmlPartial || copy.truncated)
            }
        }
        return MessageComposeActions.PreparedSource(source, plain,
            source.bodyPlainPartial || (plain == null && source.bodyHtmlPartial) || source.attachmentMetadataPartial)
    }
}
