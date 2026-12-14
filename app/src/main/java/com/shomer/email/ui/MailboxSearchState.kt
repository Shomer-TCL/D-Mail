package com.shomer.email.ui

/** Valid only within the same account/folder and IMAP UIDVALIDITY. Account/folder
 * transitions discard the anchor; UIDs are never portable across generations. */
internal data class MailboxSearchReturn(val validity: Long, val offset: Int, val uid: Long, val digits: String) {
    fun matches(currentValidity: Long) = validity > 0L && validity == currentValidity
}

internal enum class MailboxSearchSummary { STALE, PARTIAL, CAPPED, COMPLETE }

internal data class MailboxSearchResult(val validity: Long, val partial: Boolean, val capped: Boolean) {
    fun summary(currentValidity: Long, cachedHasMore: Boolean): MailboxSearchSummary = when {
        validity <= 0 || validity != currentValidity -> MailboxSearchSummary.STALE
        partial -> MailboxSearchSummary.PARTIAL
        capped || cachedHasMore -> MailboxSearchSummary.CAPPED
        else -> MailboxSearchSummary.COMPLETE
    }
}
