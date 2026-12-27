package com.shomer.email.ui

import com.shomer.email.R
import com.shomer.email.mail.MailSyncEngine

/** Display only: a cached count is never presented as a verified whole-Inbox total. */
internal object MailboxUx {
    enum class CountKind { VERIFIED, STALE, CACHED, UNKNOWN }
    fun countKind(row: MailSyncEngine.AccountRow, fresh: Boolean): CountKind = when {
        row.summary.prefersCached && row.summary.localCachedCount != null -> CountKind.CACHED
        row.summary.serverCount != null && fresh -> CountKind.VERIFIED
        row.summary.serverCount != null -> CountKind.STALE
        row.summary.localCachedCount != null -> CountKind.CACHED
        else -> CountKind.UNKNOWN
    }

    fun count(context: android.content.Context, row: MailSyncEngine.AccountRow, fresh: Boolean): String =
        when (countKind(row, fresh)) {
            CountKind.VERIFIED -> row.summary.serverCount.toString()
            CountKind.STALE -> context.getString(R.string.mailbox_count_stale, row.summary.displayCount)
            CountKind.CACHED -> context.getString(R.string.mailbox_count_cached, row.summary.localCachedCount)
            CountKind.UNKNOWN -> context.getString(R.string.mailbox_count_unavailable)
        }
}
