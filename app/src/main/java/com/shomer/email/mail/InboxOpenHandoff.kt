package com.shomer.email.mail

import java.util.UUID

/** A recently observed server head, not a completed foreground paging window. */
internal data class InboxMetadataHead(val validity: Long, val newest: Long, val total: Int, val observation: Long) {
    fun coveredBy(cache: InboxMetadataCache, pageSize: Int, fetchedUids: Collection<Long>): Boolean =
        validity in 1..UidPaging.MAX_UID && newest in 0..UidPaging.MAX_UID && total >= 0 &&
            (total == 0) == (newest == 0L) && observation > 0 &&
            cache.validity == validity && cache.observation <= observation &&
            pageSize in 1..InboxMetadataWindow.MAX_MEMBERS &&
            cache.rowCount in minOf(total, pageSize)..total &&
            cache.newestUids.size == minOf(cache.rowCount, InboxMetadataWindow.MAX_MEMBERS) &&
            (cache.newestUids.firstOrNull() ?: 0L) == newest &&
            cache.newestUids.containsAll(fetchedUids)
}

/** Exact bounded head of this generation. No message bodies, flags or addresses. */
internal data class InboxMetadataCache(
    val validity: Long, val observation: Long, val rowCount: Int, val newestUids: List<Long>
)

/** Only a direct, newly opened Inbox can consume an in-process account-picker receipt. */
internal data class InboxOpenReceipt(
    val account: MailAccount, val head: InboxMetadataHead, val cache: InboxMetadataCache,
    val pageSize: Int, val completedAt: Long
) {
    fun matches(account: MailAccount, folder: String, pageSize: Int, now: Long,
                currentCache: InboxMetadataCache): Boolean =
        this.account == account && folder == "INBOX" && this.pageSize == pageSize &&
            now >= completedAt && now - completedAt <= FRESH_MS && cache == currentCache &&
            head.coveredBy(currentCache, pageSize, emptyList())

    companion object {
        const val FRESH_MS = 20_000L

        fun create(account: MailAccount, head: InboxMetadataHead?, accepted: Boolean, cache: InboxMetadataCache,
                   pageSize: Int, fetchedUids: Collection<Long>, now: Long): InboxOpenReceipt? =
            if (accepted && head != null && head.coveredBy(cache, pageSize, fetchedUids))
                InboxOpenReceipt(account, head, cache, pageSize, now)
            else null
    }
}

/** Never serialize a receipt (which includes account credentials) into an Intent. */
internal class InboxOpenHandoff {
    private var pending: Pair<String, InboxOpenReceipt>? = null

    @Synchronized
    fun offer(receipt: InboxOpenReceipt?): String? {
        pending = receipt?.let { UUID.randomUUID().toString() to it }
        return pending?.first
    }

    @Synchronized
    fun takeForEntry(token: String?, newEntry: Boolean, notification: Boolean): InboxOpenReceipt? {
        val match = pending?.takeIf { token != null && token == it.first } ?: return null
        pending = null
        return match.second.takeIf { newEntry && !notification }
    }

    companion object {
        val process = InboxOpenHandoff()
    }
}
