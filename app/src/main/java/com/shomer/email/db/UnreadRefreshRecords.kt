package com.shomer.email.db

import com.shomer.email.mail.UnreadCountPeriod

/** Exact durable count scope. Both revisions are opaque account-store tokens, never credentials. */
internal data class UnreadSummaryScope(
    val accountId: String, val days: Int, val cutoffMillis: Long?, val zoneId: String,
    val configurationRevision: String, val mailboxRevision: String
) {
    init {
        require(days in UnreadCountPeriod.choices && (days == 0) == (cutoffMillis == null))
        require(accountId.isNotBlank() && validRevision(configurationRevision) && validRevision(mailboxRevision))
        require(zoneId.isNotBlank() && zoneId.length <= 256)
        require(cutoffMillis != Long.MIN_VALUE)
    }
    internal val cutoffKey get() = cutoffMillis ?: Long.MIN_VALUE
}

internal data class UnreadSummaryView(
    /** Null means no exact server count was verified for this precise scope. Never substituted by local count. */
    val serverCount: Int?,
    val verifiedAtWallMillis: Long?,
    val dirty: Boolean,
    val serverUidValidity: Long?,
    /** Null means the local mailbox route is not proved/current. */
    val localCachedCount: Int?,
    val localDelta: Long = 0,
    /** Exact current INBOX generation with an unresolved local flag write.
     * The metadata head may be fresh while the authoritative total is deferred. */
    val pendingSeenGeneration: Long? = null
) {
    // An old count without a verified generation cannot safely accept a UID-local delta.
    val prefersCached: Boolean get() = serverCount == null || (dirty && serverUidValidity == null && localCachedCount != null)
    val displayCount: Int? get() = if (prefersCached) localCachedCount else serverCount?.let {
        (it.toLong() + localDelta).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }
    fun fresh(nowWallMillis: Long, maxAgeMillis: Long): Boolean =
        pendingSeenGeneration == null && !dirty && serverCount != null && verifiedAtWallMillis != null &&
            maxAgeMillis > 0 && verifiedAtWallMillis >= 0L && nowWallMillis >= verifiedAtWallMillis &&
            nowWallMillis - verifiedAtWallMillis < maxAgeMillis
}

/** A durable ordering fence; no mailbox password or account object enters SQLite. */
internal data class UnreadSummaryTicket internal constructor(
    val scope: UnreadSummaryScope, val epoch: String, val dirtyFence: Long,
    val requestSequence: Long, val cacheGeneration: Long
)

internal data class MetadataHeadScope(
    val accountId: String, val configurationRevision: String, val mailboxRevision: String,
    val folder: String, val pageSize: Int
) {
    init {
        require(accountId.isNotBlank() && validRevision(configurationRevision) && validRevision(mailboxRevision))
        require(folder.isNotBlank() && folder.length <= com.shomer.email.mail.MailboxLimits.FOLDER_NAME)
        require(pageSize in 1..com.shomer.email.mail.UidPaging.MAX_PAGE_SIZE)
    }
}

internal data class MetadataHeadTicket internal constructor(
    val scope: MetadataHeadScope, val epoch: String, val dirtyFence: Long,
    val requestSequence: Long, val cacheGeneration: Long
)

/** Only a verified bounded head, never a completed whole-mailbox paging window. */
internal data class MetadataHeadCheckpoint(
    val uidValidity: Long, val newestUid: Long, val totalCount: Int,
    val nextBeforeUid: Long?, val verifiedRange: LongRange?,
    val verifiedAtWallMillis: Long, val cacheCoverageValid: Boolean,
    val dirtySinceVerification: Boolean = false
)

internal fun validRevision(value: String): Boolean =
    value.isNotBlank() && value.length <= 128 && value.none { it.isISOControl() }

/** Both observations are admitted against one durable account fence. */
internal data class InboxRefreshTicket internal constructor(
    val count: UnreadSummaryTicket, val head: MetadataHeadTicket
)
