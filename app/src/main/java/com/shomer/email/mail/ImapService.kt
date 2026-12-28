package com.shomer.email.mail

import android.content.Context
import com.shomer.email.db.MetadataHeadProof
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import com.sun.mail.iap.Argument
import com.sun.mail.imap.protocol.BASE64MailboxEncoder
import com.sun.mail.imap.protocol.IMAPProtocol
import java.util.concurrent.atomic.AtomicLong
import java.util.Properties
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Session
import javax.mail.UIDFolder
import javax.mail.internet.InternetAddress
import javax.mail.search.BodyTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.OrTerm
import javax.mail.search.RecipientStringTerm
import javax.mail.search.SearchTerm
import javax.mail.search.SubjectTerm

class ImapService(
    private val account: MailAccount,
    private val folderName: String = "INBOX",
    private val expectedUidValidity: Long? = null
) {

    class MailboxChanged : Exception()
    class SafeDeleteUnavailable : Exception()
    companion object {
        private val observationSequence = AtomicLong()
        internal fun observationBarrier() = observationSequence.incrementAndGet()
        const val MAX_PREFETCH_BODIES = 25
    }

    data class Envelope(
        val uid: Long,
        val fromName: String,
        val fromEmail: String,
        val subject: String,
        val dateMillis: Long,
        val seen: Boolean,
        val flagged: Boolean,
        val hasAttachment: Boolean,
        /** Threading headers; "" when the fetch didn't ask for them. */
        val messageId: String = "",
        val inReplyTo: String = "",
        val refs: String = "",
        val uidValidity: Long = 0,
        val mailboxObservation: Long = 0,
        val replyToAddresses: String? = null,
        val originalToAddresses: String? = null,
        val originalCcAddresses: String? = null,
        val replied: Boolean = false,
        val forwarded: Boolean = false,
        val listUnsubscribe: String? = null,
        val attachmentState: AttachmentState = AttachmentState.UNKNOWN
    )

    data class FullMessage(
        val envelope: Envelope,
        val body: BodyExtractor.Extracted
    )

    /** One page of envelopes plus the info needed to page further back. */
    data class Page(
        val envelopes: List<Envelope>,
        val totalCount: Int,
        val nextBeforeUid: Long?,
        val uidValidity: Long,
        val mailboxObservation: Long,
        /** Inclusive UID range explicitly checked by the server; never set for search. */
        val verifiedRange: LongRange? = null,
        /** The server matched more messages than this bounded result contains. */
        val searchTruncated: Boolean = false,
        val searchIncomplete: Boolean = false
    )

    private fun session(idleSockets: IdleSocketOwner? = null): Session {
        val props = Properties()
        props["mail.store.protocol"] = "imap"
        props["mail.imap.host"] = account.imapHost
        props["mail.imap.ssl.checkserveridentity"] = "true"
        props["mail.imap.port"] = account.imapPort.toString()
        if (account.imapSsl) {
            props["mail.imap.ssl.enable"] = "true"
        } else {
            props["mail.imap.starttls.enable"] = "true"
            props["mail.imap.starttls.required"] = "true"
        }
        props["mail.imap.connectiontimeout"] = "15000"
        props["mail.imap.timeout"] = "30000"
        props["mail.imap.writetimeout"] = "30000"
        props["mail.imap.partialfetch"] = "true"
        // PEEK: reading a body must NOT implicitly mark the message seen —
        // offline prefetch depends on this. Seen is set explicitly.
        props["mail.imap.peek"] = "true"
        if (idleSockets != null) {
            // Track only raw sockets so cancellation can interrupt a blocked JavaMail IDLE.
            // JavaMail still wraps them using the platform TLS factory and validates the hostname.
            // A tracking failure must never fall back to an unowned socket.
            props["mail.imap.socketFactory"] = idleSockets
            props["mail.imap.socketFactory.fallback"] = "false"
        }
        return Session.getInstance(props)
    }

    private fun <T> withStore(block: (javax.mail.Store) -> T): T {
        val store = session().getStore("imap")
        store.connect(account.imapHost, account.imapUsername, account.password)
        try {
            return block(store)
        } finally {
            runCatching { store.close() }
        }
    }

    private fun <T> withFolder(
        readWrite: Boolean = false, uidTarget: Boolean = false, block: (IMAPFolder) -> T
    ): T = withObservedFolder(readWrite, uidTarget) { folder, _ -> block(folder) }

    private fun <T> withObservedFolder(
        readWrite: Boolean = false, uidTarget: Boolean = false, block: (IMAPFolder, Long) -> T
    ): T {
        if (uidTarget && (expectedUidValidity ?: 0L) <= 0) throw MailboxChanged()
        val stamp = observationBarrier()
        return withStore { store ->
            val folder = store.getFolder(folderName) as IMAPFolder
            folder.open(if (readWrite) Folder.READ_WRITE else Folder.READ_ONLY)
            try {
                val validity = folder.uidValidity
                if (validity <= 0 || (expectedUidValidity != null && expectedUidValidity != validity)) {
                    throw MailboxChanged()
                }
                if (readWrite && folder.mode != Folder.READ_WRITE) throw javax.mail.ReadOnlyFolderException(folder)
                block(folder, stamp)
            } finally {
                runCatching { folder.close(false) }
            }
        }
    }

    /** Read-only IDLE transport; arrivals are hints for the normal UID-verified notification worker.
     * The caller owns a deadline which closes all sockets even if the server stops responding. */
    internal fun idleInbox(sockets: IdleSocketOwner, ready: () -> Boolean, changed: () -> Boolean): Boolean {
        val store = session(sockets).getStore("imap") as IMAPStore
        var folder: IMAPFolder? = null
        try {
            store.connect(account.imapHost, account.imapUsername, account.password)
            if (!store.hasCapability("IDLE")) return false
            val inbox = store.getFolder("INBOX") as IMAPFolder
            folder = inbox
            inbox.open(Folder.READ_ONLY)
            check(inbox.uidValidity in 1..UidPaging.MAX_UID && inbox.mode == Folder.READ_ONLY)
            if (!ready()) return true
            while (!sockets.closed) {
                inbox.idle(true)
                if (sockets.closed || !changed()) break
            }
            return true
        } finally {
            // JavaMail's forceClose waits for IDLE on its own; close the raw sockets first.
            sockets.close()
            runCatching { folder?.forceClose() }
            runCatching { store.close() }
        }
    }

    /** Connect + open the folder and disconnect. Used by setup validation. */
    fun testConnection() {
        withFolder { /* connection + folder open is the test */ }
    }

    /** Bound materialized folder names and reject an oversized exact name rather than truncating it. */
    fun listFolders(): List<String> = folderListing().names

    data class FolderListing(val names: List<String>, val incomplete: Boolean)

    fun folderListing(): FolderListing = withStore { store ->
        val names = sortedSetOf<String>()
        var incomplete = false
        for (folder in store.defaultFolder.list("*")) {
            if ((folder.type and Folder.HOLDS_MESSAGES) == 0) continue
            val name = folder.fullName
            if (name.isBlank() || name.length > MailboxLimits.FOLDER_NAME) { incomplete = true; continue }
            if (!names.add(name)) continue
            if (names.size > MailboxLimits.FOLDERS) { names.remove(names.last()); incomplete = true }
        }
        FolderListing(names.toList(), incomplete)
    }

    /** Server-side unread count via STATUS (no folder open needed). */
    fun unreadCount(): Int = withStore { store ->
        store.getFolder(folderName).unreadMessageCount
    }

    /** Count-only account overview. No envelopes, body fetch, or paging side effects. */
    internal data class InboxUnreadTotal(val unread: Int, val uidValidity: Long?)

    internal fun inboxUnreadTotal(cutoffMillis: Long?, zone: java.util.TimeZone): InboxUnreadTotal = withStore { store ->
        require(folderName == "INBOX")
        val folder = store.getFolder(folderName) as IMAPFolder
        if (cutoffMillis == null) {
            val count = folder.unreadMessageCount
            check(count >= 0) { "Unread count unavailable" }
            val validity = runCatching { folder.uidValidity }.getOrNull()
                ?.takeIf { it in 1..UidPaging.MAX_UID }
            InboxUnreadTotal(count, validity)
        } else {
            folder.open(Folder.READ_ONLY)
            try {
                check(folder.mode == Folder.READ_ONLY)
                val count = UnreadCountPeriod.count(folder, cutoffMillis, zone)
                check(count >= 0) { "Unread count unavailable" }
                InboxUnreadTotal(count, folder.uidValidity.takeIf { it in 1..UidPaging.MAX_UID })
            } finally { runCatching { folder.close(false) } }
        }
    }

    /** A single SELECTed read-only INBOX observation: exact server count for
     * the requested period, and the complete verified bounded head. Neither
     * half is returned if the selected-mailbox observation is invalid. */
    internal data class InboxOverview(val count: InboxUnreadTotal, val page: Page) {
        companion object {
            fun verified(unread: Int, page: Page, pageSize: Int, selectedValidity: Long,
                         selectedTotal: Int, selectedNext: Long, finalValidity: Long,
                         finalTotal: Int, finalNext: Long): InboxOverview {
                if (selectedValidity != finalValidity || page.uidValidity != selectedValidity ||
                    selectedTotal != finalTotal || page.totalCount != selectedTotal ||
                    selectedNext != finalNext || unread !in 0..selectedTotal ||
                    MetadataHeadProof.from(page, pageSize) == null) throw MailboxChanged()
                return InboxOverview(InboxUnreadTotal(unread, selectedValidity), page)
            }
        }
    }

    internal fun inboxOverview(cutoff: Long?, zone: java.util.TimeZone, pageSize: Int): InboxOverview {
        require(folderName == "INBOX")
        val size = pageSize.coerceIn(1, UidPaging.MAX_PAGE_SIZE)
        return withObservedFolder { folder, stamp ->
            check(folder.mode == Folder.READ_ONLY)
            val validity = folder.uidValidity
            if (validity !in 1..UidPaging.MAX_UID) throw MailboxChanged()
            val total = folder.messageCount
            val next = folder.uidNext
            val page = fetchSelectedPage(folder, stamp, null, size)
            // Server-side UNSEEN [SINCE ...] across the whole scope, not the
            // cached window, using bounded native UID count/search commands.
            val unread = UnreadCountPeriod.count(folder, cutoff, zone)
            InboxOverview.verified(unread, page, size, validity, total, next,
                folder.uidValidity, folder.messageCount, folder.uidNext)
        }
    }

    internal data class NoticeHeader(val sender: String, val subject: String)
    internal data class NotificationBatch(
        val uidValidity: Long, val mailboxObservation: Long, val through: Long,
        val hasMore: Boolean, val unreadUids: List<Long>, val headers: Map<Long, NoticeHeader> = emptyMap(),
        val envelopes: List<Envelope> = emptyList()
    )

    /** Discovery verifies a bounded number of exact UID/flag results. Optional previews are tiny. */
    internal fun notificationBatch(
        prior: com.shomer.email.notify.NotificationCatchUp.Cursor?,
        previousPreviewUids: List<Long> = emptyList(),
        preview: Boolean = false
    ): NotificationBatch = withObservedFolder { folder, observation ->
        val validity = folder.uidValidity
        val count = folder.messageCount
        val next = folder.uidNext
        fun uidAt(position: Int) = folder.getUID(folder.getMessage(position)).also {
            check(it in 1..UidPaging.MAX_UID) { "Could not determine inbox state" }
        }
        val ceiling = if (next in 1..(UidPaging.MAX_UID + 1)) next - 1
            else if (count == 0) 0L else uidAt(count)
        val chunk = com.shomer.email.notify.NotificationCatchUp.window(prior, validity, ceiling, count, ::uidAt)
        val newUids = if (!chunk.fetch) emptyList() else {
            val after = checkNotNull(prior).through
            notificationUnreadUids(folder, (after + 1)..chunk.through)
        }
        val headers = if (preview && prior?.validity == validity) runCatching {
            val latest = (previousPreviewUids + newUids).distinct().sorted()
                .takeLast(com.shomer.email.notify.PendingMailNotice.PREVIEW_LIMIT)
            notificationHeaders(folder, latest)
        }.getOrDefault(emptyMap()) else emptyMap()
        // Cache only the exact already verified new unread UIDs. This metadata
        // fetch does not depend on the lock-screen preview preference, and a
        // failed metadata fetch must not prevent an otherwise valid notification.
        val envelopes = runCatching {
            InboxMetadataWindow.exact(newUids,
                resolve = { ids ->
                    folder.getMessagesByUID(ids).also { messages ->
                        if (messages.size == ids.size && messages.all { message -> message != null })
                            folder.fetch(messages, envelopeProfile())
                    }.toList()
                },
                uidOf = { folder.getUID(it) }
            ).map { toEnvelope(folder, it, observation) }
        }.getOrDefault(emptyList())
        NotificationBatch(validity, observation, chunk.through, chunk.more, newUids, headers, envelopes)
    }

    /**
     * Use the server's exact tagged-OK membership as the authority; flags are
     * required for every member. A JavaMail cache hit or default empty Flags
     * after an incomplete response is not enough to declare a message unread.
     */
    private fun notificationUnreadUids(folder: IMAPFolder, interval: LongRange): List<Long> {
        val memberLimit = com.shomer.email.notify.NotificationCatchUp.MAX_MEMBERS
        val flags = folder.doCommand { protocol ->
            NoticeUidFlags.fetch(protocol, "${interval.first}:${interval.last}", memberLimit)
        } as Map<*, *>
        val members = folder.doCommand { it.fetchSequenceNumbers(interval.first, interval.last) } as LongArray
        check(members.size <= memberLimit && members.toSet().size == members.size &&
            members.all { it in interval } && flags.keys == members.toSet()) {
            "Could not verify flags for each notification UID"
        }
        return members.filter { flags[it] == true }.sorted()
    }

    /** Optional low-volume previews never fetch message content or store another copy on disk. */
    private fun notificationHeaders(folder: IMAPFolder, uids: List<Long>): Map<Long, NoticeHeader> {
        if (uids.isEmpty()) return emptyMap()
        @Suppress("UNCHECKED_CAST")
        return folder.doCommand { NoticeUidFlags.fetchHeaders(it, uids) } as Map<Long, NoticeHeader>
    }

    /**
     * Fetch a page within a stable UID boundary (exclusive), regardless of
     * messages removed since the previous call. The sequence positions used
     * to find the lower edge never leave this connection. Separately verify
     * membership of the exact UID interval before replacing cached entries.
     */
    fun fetchPage(beforeUid: Long?, pageSize: Int): Page =
        withObservedFolder(uidTarget = beforeUid != null) { folder, stamp ->
            fetchSelectedPage(folder, stamp, beforeUid, pageSize)
        }

    private fun fetchSelectedPage(folder: IMAPFolder, stamp: Long, beforeUid: Long?, pageSize: Int): Page {
        require(beforeUid == null || beforeUid in 1..UidPaging.MAX_UID)
        val size = pageSize.coerceIn(1, UidPaging.MAX_PAGE_SIZE)
        val total = folder.messageCount
        val validity = folder.uidValidity
        val end = beforeUid?.let { boundary ->
            UidPaging.lastBefore(total, boundary) { folder.getUID(folder.getMessage(it)) }
        } ?: total
        val highestExisting = if (end > 0) folder.getUID(folder.getMessage(end)).also {
            check(it in 1..UidPaging.MAX_UID && (beforeUid == null || it < beforeUid))
        } else 0L
        // UIDNEXT bounds the checked snapshot so mail arriving during the
        // fetch isn't mistaken for missing mail. It also covers deletions
        // at the top (and previously nonempty mailboxes now empty).
        val upper = beforeUid?.minus(1) ?: maxOf(highestExisting,
            folder.uidNext.takeIf { it in 1..(UidPaging.MAX_UID + 1) }?.minus(1) ?: 0L)
        val start = maxOf(1, end - size + 1)
        val lower = if (start == 1) 1L else folder.getUID(folder.getMessage(start)).also {
            check(it in 1..highestExisting) { "Mailbox changed during paging" }
        }
        if (upper < lower) return Page(emptyList(), total, null, validity, stamp)
        val range = lower..upper
        // JavaMail's range API silently omits UIDs it could not map to
        // Message objects. Keep the actual tagged-OK protocol membership
        // separate, then require one validated envelope per returned UID.
        val messages = verifiedUidMessages(folder, range, size)
        val envelopes = messages.map { toEnvelope(folder, it, stamp) }.sortedByDescending { it.uid }
        return Page(envelopes, total, lower.takeIf { start > 1 }, validity, stamp, verifiedRange = range)
    }

    private fun verifiedUidMessages(folder: IMAPFolder, range: LongRange, max: Int): Array<Message> =
        UidPaging.verifiedMembers(
            range, max,
            authoritative = {
                folder.doCommand { it.fetchSequenceNumbers(range.first, range.last) } as LongArray
            },
            resolve = {
                folder.getMessagesByUID(it).also { messages ->
                    if (messages.size == it.size && messages.all { message -> message != null }) {
                        folder.fetch(messages, envelopeProfile())
                    }
                }.toList()
            },
            uidOf = { folder.getUID(it) }
        ).toTypedArray()

    /** Envelope, flags, BODYSTRUCTURE metadata and UID: never body bytes. */
    internal fun envelopeProfile(includeAttachmentIndicator: Boolean = true): FetchProfile {
        val fp = FetchProfile()
        fp.add(FetchProfile.Item.ENVELOPE)
        fp.add(FetchProfile.Item.FLAGS)
        if (includeAttachmentIndicator) fp.add(FetchProfile.Item.CONTENT_INFO) // BODYSTRUCTURE metadata only
        fp.add(UIDFolder.FetchProfileItem.UID)
        // Two header lines for conversation view (headers only, no body bytes).
        fp.add("Message-ID")
        fp.add("References")
        fp.add("In-Reply-To")
        fp.add("Reply-To")
        fp.add("To")
        fp.add("Cc")
        fp.add("List-Unsubscribe")
        return fp
    }

    /**
     * Server-side IMAP SEARCH over the WHOLE folder (not just the pages
     * loaded): subject, sender, To and body text. The server does the
     * matching; only envelopes of the newest [limit] hits come back.
     */
    fun search(query: String, limit: Int = 100): List<Envelope> = searchPage(query, limit).envelopes

    fun searchPage(query: String, limit: Int = 100): Page = withObservedFolder { folder, stamp ->
        val q = MailboxLimits.text(query.trim(), MailboxLimits.SEARCH_QUERY)
        if (q.isEmpty()) return@withObservedFolder Page(emptyList(), folder.messageCount, null, folder.uidValidity, stamp)
        val term: SearchTerm = OrTerm(
            arrayOf(
                SubjectTerm(q),
                FromStringTerm(q),
                RecipientStringTerm(Message.RecipientType.TO, q),
                BodyTerm(q)
            )
        )
        val cap = limit.coerceIn(1, UidPaging.MAX_SEARCH_HITS)
        val matches = folder.doCommand { ServerSearch.run(it, term, cap) } as ServerSearch.Result
        // An intervening expunge may remove a hit; resolve exact UIDs rather
        // than reusing sequence numbers, which can now refer to another mail.
        val hits = if (matches.newest.isEmpty()) emptyArray() else
            folder.getMessagesByUID(matches.newest).filterNotNull().toTypedArray()
        if (hits.isNotEmpty()) folder.fetch(hits, envelopeProfile())
        val selected = matches.newest.toSet()
        val envelopes = hits.mapNotNull {
            try { toEnvelope(folder, it, stamp).takeIf { e -> e.uid in selected } }
            catch (_: javax.mail.MessageRemovedException) { null }
        }.distinctBy { it.uid }.sortedByDescending { it.uid }
        Page(envelopes, folder.messageCount, null, folder.uidValidity, stamp, searchTruncated = matches.truncated,
            searchIncomplete = envelopes.size != selected.size)
    }

    /**
     * One bounded foreground visit to an account. A single connected store is reused across
     * a few read-only folders. Every result remains owned by its exact generation and UID.
     * A new search starts with empty cursors; Load more supplies the previous cursor map.
     */
    internal fun structuredSearch(
        criteria: SearchCriteria, folders: List<String>?, includeTrashJunk: Boolean,
        cursors: Map<String, StructuredSearchCursor>, shouldContinue: () -> Boolean,
        onBatch: (StructuredSearchBatch) -> Unit
    ): StructuredSearchSummary {
        if (!shouldContinue()) return StructuredSearchSummary(true, true)
        val term = StructuredServerSearch.term(criteria)
        val store = try { session().getStore("imap") } catch (_: Exception) {
            return StructuredSearchSummary(false, true, listingFailed = true)
        }
        try {
            try { store.connect(account.imapHost, account.imapUsername, account.password) }
            catch (_: Exception) { return StructuredSearchSummary(false, true, listingFailed = true) }
            if (!shouldContinue()) return StructuredSearchSummary(true, true)
            val listing = try {
                if (folders == null) structuredFolderListing(store, includeTrashJunk, shouldContinue)
                else {
                    val valid = folders.distinct().filter { it.isNotBlank() && it.length <= MailboxLimits.FOLDER_NAME }
                    StructuredFolderListing(valid.take(MailboxLimits.FOLDERS),
                        valid.size > MailboxLimits.FOLDERS || folders.distinct().size != valid.size)
                }
            } catch (_: Exception) {
                return StructuredSearchSummary(false, true, listingFailed = true)
            }
            val names = listing.names
            var partial = listing.incomplete || folders == null && names.isEmpty()
            val visited = cursors.toMutableMap()
            val cap = if (names.size == 1) UidPaging.MAX_SEARCH_HITS else StructuredServerSearch.MULTI_FOLDER_HITS
            val visitStart = System.nanoTime()
            var processed = 0
            for (name in StructuredServerSearch.foldersForVisit(names, visited)) {
                if (processed > 0 && (System.nanoTime() - visitStart) / 1_000_000L >= StructuredServerSearch.VISIT_BUDGET_MS) break
                if (!shouldContinue()) return StructuredSearchSummary(true, true)
                val previous = visited[name] ?: StructuredSearchCursor()
                val batch = try {
                    val folder = store.getFolder(name) as IMAPFolder
                    folder.open(Folder.READ_ONLY)
                    try {
                        check(folder.mode == Folder.READ_ONLY &&
                            (folder.fullName == name || folder.fullName.equals("INBOX", true) && name.equals("INBOX", true)))
                        val validity = folder.uidValidity
                        if (validity !in 1..UidPaging.MAX_UID) throw MailboxChanged()
                        val stamp = observationBarrier()
                        if (previous.validity > 0L && previous.validity != validity) {
                            // Observe the new generation without borrowing the old UID boundary.
                            // Cache commit can drop the old generation; user restarts to search the new one.
                            val page = Page(emptyList(), folder.messageCount, null, validity, stamp, searchIncomplete = true)
                            StructuredSearchBatch(name, page,
                                StructuredSearchCursor(validity, done = true, round = previous.round + 1), true)
                        } else structuredFolderPage(folder, stamp, criteria, term, previous, cap, shouldContinue)
                            .copy(folder = name)
                    } finally { runCatching { folder.close(false) } }
                } catch (_: Exception) {
                    if (!shouldContinue()) return StructuredSearchSummary(true, true)
                    // Do not endlessly retry a failing folder or reuse a cursor in a different
                    // generation. A fresh search can retry; this visit remains explicitly partial.
                    StructuredSearchBatch(name, null, previous.copy(done = true, round = previous.round + 1), true)
                }
                if (!shouldContinue()) return StructuredSearchSummary(true, true)
                visited[name] = batch.cursor
                partial = partial || batch.partial
                onBatch(batch)
                processed++
            }
            // If a previously visited folder vanished on a later listing, coverage changed.
            if (folders == null && cursors.keys.any { it !in names }) partial = true
            return StructuredSearchSummary(names.any { visited[it]?.done != true }, partial,
                excludedFolders = listing.excluded,
                includedFolders = names.toSet().takeIf { !listing.incomplete && (folders != null || names.isNotEmpty()) })
        } finally { runCatching { store.close() } }
    }

    private data class StructuredFolderListing(
        val names: List<String>, val incomplete: Boolean, val excluded: Set<String> = emptySet()
    )

    private fun structuredFolderListing(store: javax.mail.Store, includeTrashJunk: Boolean,
                                        shouldContinue: () -> Boolean): StructuredFolderListing {
        val names = sortedSetOf<String>()
        val excluded = sortedSetOf<String>()
        var incomplete = false
        for (folder in store.defaultFolder.list("*")) {
            if (!shouldContinue()) return StructuredFolderListing(names.toList(), true, excluded)
            if ((folder.type and Folder.HOLDS_MESSAGES) == 0) continue
            val name = folder.fullName
            if (name.isBlank() || name.length > MailboxLimits.FOLDER_NAME) { incomplete = true; continue }
            if (!includeTrashJunk) {
                val attrs = try { (folder as IMAPFolder).attributes.toList() }
                catch (_: Exception) { incomplete = true; continue }
                if (StructuredServerSearch.excludedFolder(name, attrs)) {
                    if (excluded.size < MailboxLimits.FOLDERS) excluded.add(name) else incomplete = true
                    continue
                }
            }
            if (!names.add(name)) continue
            if (names.size > MailboxLimits.FOLDERS) { names.remove(names.last()); incomplete = true }
        }
        return StructuredFolderListing(names.toList(), incomplete, excluded)
    }

    private fun structuredFolderPage(
        folder: IMAPFolder, stamp: Long, criteria: SearchCriteria, term: SearchTerm?,
        previous: StructuredSearchCursor, cap: Int, shouldContinue: () -> Boolean
    ): StructuredSearchBatch {
        fun active() { if (!shouldContinue()) throw java.util.concurrent.CancellationException() }
        active()
        val validity = folder.uidValidity
        val count = folder.messageCount
        // Scan a few sparse/empty native windows within this explicit page request, but
        // never ask JavaMail to materialize a huge unbounded SEARCH response. Candidate cap
        // is shared across windows; no automatic mailbox indexing or background continuation.
        var next = previous.beforeUid
        var exhausted = false
        val selected = LinkedHashSet<Long>()
        val started = System.nanoTime()
        for (windowIndex in 0 until StructuredServerSearch.MAX_NATIVE_WINDOWS) {
            active()
            val range = StructuredServerSearch.window(folder.messageCount, next) { position ->
                active()
                folder.getUID(folder.getMessage(position))
            }
            if (range == null) { exhausted = true; next = null; break }
            active()
            val matches = folder.doCommand { ServerSearch.runScoped(it, term, range, cap - selected.size) } as ServerSearch.Result
            check(matches.newest.all { selected.add(it) }) { "Search windows overlapped" }
            next = StructuredServerSearch.nextBoundary(range, matches)
            if (next == null) { exhausted = true; break }
            if (selected.size >= cap ||
                (System.nanoTime() - started) / 1_000_000L >= StructuredServerSearch.WINDOW_BUDGET_MS) break
        }
        val cursor = StructuredSearchCursor(validity, next, exhausted, previous.round + 1)
        active()
        val hits = if (selected.isEmpty()) emptyArray() else folder.getMessagesByUID(selected.toLongArray()).filterNotNull().toTypedArray()
        // Filtered searches fetch BODYSTRUCTURE once via the bounded raw UID command below;
        // unfiltered searches retain the existing metadata-only list indicator.
        val classifyAttachments = criteria.attachment != SearchChoice.ANY
        if (hits.isNotEmpty()) folder.fetch(hits, envelopeProfile(includeAttachmentIndicator = !classifyAttachments))
        active()
        val structureStates = mutableMapOf<Long, StructuredServerSearch.StructureObservation>()
        var structureFailure = false
        if (classifyAttachments) {
            for (chunk in selected.toList().chunked(StructuredServerSearch.STRUCTURE_BATCH)) {
                active()
                // Once the server rejects/loses a structure request, remaining candidates stay
                // unknown rather than opening content or repeatedly issuing a failing request.
                if (structureFailure) break
                try {
                    @Suppress("UNCHECKED_CAST")
                    val states = folder.doCommand { StructuredServerSearch.fetchStructures(it, chunk) }
                        as Map<Long, StructuredServerSearch.StructureObservation>
                    structureStates.putAll(states)
                } catch (_: Exception) { structureFailure = true }
            }
        }
        active()
        val all = ArrayList<Envelope>()
        val result = ArrayList<Envelope>()
        var partial = structureFailure
        val mapped = mutableSetOf<Long>()
        for (message in hits) {
            active()
            val envelope = try { toEnvelope(folder, message, stamp, includeAttachmentIndicator = !classifyAttachments) }
                catch (_: Exception) { partial = true; continue }
            if (envelope.uid !in selected || !mapped.add(envelope.uid)) { partial = true; continue }
            val structure = structureStates[envelope.uid]
            val state = structure?.state ?: AttachmentState.UNKNOWN
            val classified = envelope.copy(attachmentState = state,
                hasAttachment = when (state) {
                    AttachmentState.PRESENT -> true
                    AttachmentState.ABSENT -> false
                    AttachmentState.UNKNOWN -> structure?.legacyIndicator ?: envelope.hasAttachment
                })
            all.add(classified)
            val matchesSender = if (criteria.from.isBlank()) StructuredServerSearch.Match.YES else try {
                val from = message.from?.filterIsInstance<InternetAddress>().orEmpty()
                val exactAddress = criteria.exactFromAddress() != null
                if (from.any { criteria.matchesFrom(it.personal.orEmpty(), it.address.orEmpty()) })
                    StructuredServerSearch.Match.YES
                else if (from.isEmpty() || from.any { it.address.isNullOrBlank() && (exactAddress || it.personal.isNullOrBlank()) })
                    StructuredServerSearch.Match.UNKNOWN
                else StructuredServerSearch.Match.NO
            } catch (_: Exception) { StructuredServerSearch.Match.UNKNOWN }
            val dateFlags = StructuredServerSearch.dateAndFlags(criteria, classified.dateMillis, classified.seen, classified.flagged)
            val attachment = StructuredServerSearch.attachmentMatch(criteria.attachment, state)
            val checks = listOf(matchesSender, dateFlags, attachment)
            if (StructuredServerSearch.Match.NO in checks) continue
            if (StructuredServerSearch.Match.UNKNOWN in checks) { partial = true; continue }
            result.add(classified)
        }
        if (mapped != selected) partial = true
        check(folder.uidValidity == validity && folder.mode == Folder.READ_ONLY)
        val page = Page(result.sortedByDescending { it.uid }, count, null, validity, stamp,
            searchTruncated = !cursor.done, searchIncomplete = partial)
        return StructuredSearchBatch(folder.fullName, page, cursor, partial,
            page.copy(envelopes = all.sortedByDescending { it.uid }))
    }

    private fun toEnvelope(folder: IMAPFolder, m: Message, observation: Long,
                           includeAttachmentIndicator: Boolean = true): Envelope {
        val from = runCatching { m.from?.firstOrNull() as? InternetAddress }.getOrNull()
        return Envelope(
            uid = folder.getUID(m),
            fromName = MailboxLimits.text(from?.personal ?: from?.address ?: "(unknown)", MailboxLimits.NAME),
            fromEmail = from?.address?.takeIf { it.length <= MailboxLimits.ADDRESS }.orEmpty(),
            subject = MailboxLimits.text(runCatching { m.subject }.getOrNull() ?: "(no subject)", MailboxLimits.SUBJECT),
            dateMillis = (runCatching { m.receivedDate }.getOrNull()
                ?: runCatching { m.sentDate }.getOrNull())?.time ?: 0L,
            seen = m.isSet(Flags.Flag.SEEN),
            flagged = m.isSet(Flags.Flag.FLAGGED),
            replied = m.isSet(Flags.Flag.ANSWERED),
            forwarded = m.flags.contains("\$Forwarded"),
            // Heuristic from BODYSTRUCTURE only — indicator, nothing downloaded.
            hasAttachment = includeAttachmentIndicator &&
                runCatching { m.isMimeType("multipart/mixed") }.getOrDefault(false),
            messageId = MailboxLimits.thread(runCatching { (m as? javax.mail.internet.MimeMessage)?.messageID }
                .getOrNull()?.trim().orEmpty()),
            inReplyTo = header(m, "In-Reply-To"),
            refs = header(m, "References"),
            uidValidity = folder.uidValidity,
            mailboxObservation = observation,
            replyToAddresses = addressHeader(m, "Reply-To"),
            originalToAddresses = addressHeader(m, "To"),
            originalCcAddresses = addressHeader(m, "Cc"),
            listUnsubscribe = runCatching { ListUnsubscribe.cachedHeader(m.getHeader("List-Unsubscribe")) }.getOrNull()
        )
    }

    private fun addressHeader(m: Message, field: String): String? =
        runCatching { MailboxLimits.addressHeader(m.getHeader(field)) }.getOrNull()

    private fun header(m: Message, name: String): String = runCatching {
        val fields = m.getHeader(name) ?: return@runCatching ""
        MailboxLimits.threadChain(fields)
    }.getOrDefault("")

    /**
     * Fetch one message's TEXT parts only (see BodyExtractor for the kosher
     * guarantee). mail.imap.peek is on, so this does NOT mark the message
     * seen unless markSeen is true.
     */
    fun fetchMessage(uid: Long, markSeen: Boolean): FullMessage? =
        withObservedFolder(readWrite = markSeen, uidTarget = true) { folder, stamp ->
            val m = folder.getMessageByUID(uid) ?: return@withObservedFolder null
            // Fetch the exact envelope, UID, flag, MIME structure and required
            // headers in one metadata-only request instead of allowing
            // toEnvelope and the text extractor to trigger repeated lazy fetches.
            // The profile never includes body bytes; the same bounded PEEK
            // text extraction below still owns all actual body access.
            folder.fetch(arrayOf(m), envelopeProfile())
            if (folder.getUID(m) != uid) throw MailboxChanged()
            val body = BodyExtractor.extractRemote(m)
            val envelope = toEnvelope(folder, m, stamp)
            if (markSeen) {
                storeFlag(folder, listOf(uid), "\\Seen", true)
                FullMessage(envelope.copy(seen = true), body)
            } else FullMessage(envelope, body)
        }

    /** Exact UID/UIDVALIDITY and addressing headers; never retrieve body bytes. */
    fun fetchReplyEnvelope(uid: Long): Envelope? =
        withObservedFolder(uidTarget = true) { folder, stamp ->
            val m = folder.getMessageByUID(uid) ?: return@withObservedFolder null
            folder.fetch(arrayOf(m), envelopeProfile(includeAttachmentIndicator = false))
            toEnvelope(folder, m, stamp, includeAttachmentIndicator = false).takeIf { it.uid == uid }
        }

    /** Legacy cached message: only this exact header, no body or flags. */
    internal fun fetchListUnsubscribe(uid: Long): String? = withFolder(uidTarget = true) { folder ->
        val m = folder.getMessageByUID(uid) ?: return@withFolder null
        folder.fetch(arrayOf(m), FetchProfile().apply {
            add(UIDFolder.FetchProfileItem.UID)
            add("List-Unsubscribe")
        })
        if (folder.getUID(m) != uid) null else ListUnsubscribe.cachedHeader(m.getHeader("List-Unsubscribe"))
    }

    /** One bounded read-only connection; discard results immediately when the visitor departs. */
    fun fetchBodies(uids: Collection<Long>, shouldContinue: () -> Boolean, onBody: (FullMessage) -> Unit) {
        val selected = uids.asSequence().filter { it in 1..UidPaging.MAX_UID }.distinct()
            .take(MAX_PREFETCH_BODIES).toList()
        if (selected.isEmpty() || !shouldContinue()) return
        withObservedFolder(uidTarget = true) { folder, stamp ->
            for (uid in selected) {
                if (!shouldContinue()) break
                val full = try {
                    val m = folder.getMessageByUID(uid) ?: continue
                    folder.fetch(arrayOf(m), envelopeProfile())
                    if (folder.getUID(m) != uid) throw MailboxChanged()
                    if (!shouldContinue()) break
                    val body = BodyExtractor.extractRemote(m)
                    FullMessage(toEnvelope(folder, m, stamp), body).takeIf { it.envelope.uid == uid }
                } catch (_: javax.mail.MessageRemovedException) { null }
                catch (_: BodyExtractor.LimitExceeded) { null } // one oversized message must not starve its neighbors
                if (full != null && shouldContinue()) onBody(full)
            }
        }
    }

    fun setSeen(uid: Long, seen: Boolean): Boolean = setSeenBulk(listOf(uid), seen)
    fun setFlagged(uid: Long, flagged: Boolean): Boolean = setFlaggedBulk(listOf(uid), flagged)
    fun moveTo(context: Context, uid: Long, targetFolder: String): Boolean =
        moveBulk(context, listOf(uid), targetFolder)
    fun deletePermanent(context: Context, uid: Long): Boolean = deletePermanentBulk(context, listOf(uid))

    private fun uidArguments(uids: Collection<Long>) = Argument().apply {
        require(uids.isNotEmpty() && uids.all { it in 1..0xffffffffL })
        writeAtom(uids.distinct().sorted().joinToString(","))
    }

    private fun storeFlag(protocol: IMAPProtocol, uids: Collection<Long>, flag: String, add: Boolean) {
        val args = uidArguments(uids).apply {
            writeAtom(if (add) "+FLAGS.SILENT" else "-FLAGS.SILENT")
            writeArgument(Argument().apply { writeAtom(flag) })
        }
        protocol.simpleCommand("UID STORE", args)
    }

    private fun storeFlag(folder: IMAPFolder, uids: Collection<Long>, flag: String, add: Boolean) {
        folder.doCommand { protocol -> storeFlag(protocol, uids, flag, add); null }
    }

    private fun allPresent(folder: IMAPFolder, ids: Collection<Long>): Boolean =
        ids.isNotEmpty() && folder.getMessagesByUID(ids.distinct().toLongArray()).all { it != null }

    private fun setFlags(uids: Collection<Long>, flag: String, enabled: Boolean): Boolean =
        withFolder(readWrite = true, uidTarget = true) { folder ->
            if (!allPresent(folder, uids)) return@withFolder false
            val responseKey = when (flag) {
                "\\Seen" -> if (enabled) "SEEN" else "UNSEEN"
                "\\Flagged" -> if (enabled) "FLAGGED" else "UNFLAGGED"
                else -> error("Unsupported verified mailbox flag")
            }
            uids.distinct().chunked(MarkMailboxRead.WINDOW_SIZE).all { ids ->
                storeFlag(folder, ids, flag, enabled)
                val verified = folder.doCommand {
                    ServerSearch.scoped(it, ids.sorted().joinToString(","), responseKey, MarkMailboxRead.WINDOW_SIZE)
                } as ServerSearch.Result
                return@all !verified.truncated && verified.newest.toSet() == ids.toSet()
            }
        }

    /** Use IMAP permanent flags where supported; never alter Seen or other flags. */
    internal fun markResponse(uid: Long, forwarded: Boolean): Boolean =
        withFolder(readWrite = true, uidTarget = true) { folder ->
            val flag = if (forwarded) Flags("\$Forwarded") else Flags(Flags.Flag.ANSWERED)
            val allowed = folder.permanentFlags
            if (!allowed.contains(flag) && !(forwarded && allowed.contains(Flags.Flag.USER))) return@withFolder false
            if (!allPresent(folder, listOf(uid))) return@withFolder false
            storeFlag(folder, listOf(uid), if (forwarded) "\$Forwarded" else "\\Answered", true)
            true
        }

    internal enum class QueuedSeen { CONFIRMED, MISSING, UNCONFIRMED }

    /** Distinguish an absent UID from a failed verification. Never retry a STORE on a
     * replacement message, and never use a bare UID without expected UIDVALIDITY. */
    internal fun setQueuedSeen(uid: Long, seen: Boolean): QueuedSeen =
        withFolder(readWrite = true, uidTarget = true) { folder ->
            if (!allPresent(folder, listOf(uid))) return@withFolder QueuedSeen.MISSING
            storeFlag(folder, listOf(uid), "\\Seen", seen)
            val verified = folder.doCommand {
                ServerSearch.scoped(it, uid.toString(), if (seen) "SEEN" else "UNSEEN", 1)
            } as ServerSearch.Result
            if (!verified.truncated && verified.newest.contentEquals(longArrayOf(uid))) QueuedSeen.CONFIRMED
            else QueuedSeen.UNCONFIRMED
        }

    fun setSeenBulk(uids: Collection<Long>, seen: Boolean): Boolean = setFlags(uids, "\\Seen", seen)
    fun setFlaggedBulk(uids: Collection<Long>, flag: Boolean): Boolean = setFlags(uids, "\\Flagged", flag)

    fun moveBulk(context: Context, uids: Collection<Long>, targetFolder: String): Boolean =
        withFolder(readWrite = true, uidTarget = true) { folder ->
            val sameFolder = folder.fullName == targetFolder ||
                (folder.fullName.equals("INBOX", true) && targetFolder.equals("INBOX", true))
            if (sameFolder || !allPresent(folder, uids)) return@withFolder false
            val journal = LegacyMoveJournal(context, account.id, folder.fullName, folder.uidValidity, uids)
            journal.exclusive {
                checkMutationAccount(context)
                journal.existing()?.let { throw LegacyMove.Interrupted(it) }
                folder.doCommand { protocol ->
                    val nativeMove = protocol.hasCapability("MOVE")
                    if (!nativeMove && !protocol.hasCapability("UIDPLUS")) throw SafeDeleteUnavailable()
                    val args = uidArguments(uids).apply {
                        if (protocol.supportsUtf8()) writeString(targetFolder, Charsets.UTF_8)
                        else writeString(BASE64MailboxEncoder.encode(targetFolder))
                    }
                    if (nativeMove) {
                        protocol.simpleCommand("UID MOVE", args)
                    } else {
                        LegacyMove.run(journal, copy = {
                            val responses = protocol.command("UID COPY", args)
                            val done = responses.lastOrNull()
                            try {
                                when {
                                    done?.isTagged != true -> LegacyMove.CopyAck.UNCERTAIN
                                    done.isOK && LegacyMove.copyUidMatches(done.toString(), uids) ->
                                        LegacyMove.CopyAck.COMPLETE
                                    done.isNO || done.isBAD -> LegacyMove.CopyAck.REJECTED
                                    else -> LegacyMove.CopyAck.UNCERTAIN
                                }
                            } finally {
                                protocol.notifyResponseHandlers(responses)
                            }
                        }, deleteExact = { deleteExact(protocol, uids) })
                    }
                    null
                }
            }
            true
        }

    private fun checkMutationAccount(context: Context) {
        val current = com.shomer.email.security.AccountStore.get(context, account.id) ?: throw MailboxChanged()
        if (current.email != account.email || current.password != account.password ||
            current.imapHost != account.imapHost || current.imapPort != account.imapPort ||
            current.imapSsl != account.imapSsl || current.imapUsername != account.imapUsername) throw MailboxChanged()
    }

    private fun deleteExact(protocol: IMAPProtocol, uids: Collection<Long>) {
        if (!protocol.hasCapability("UIDPLUS")) throw SafeDeleteUnavailable()
        storeFlag(protocol, uids, "\\Deleted", true)
        protocol.simpleCommand("UID EXPUNGE", uidArguments(uids))
        val search = protocol.command("UID SEARCH", Argument().apply {
            writeAtom("UID")
            writeAtom(uids.distinct().sorted().joinToString(","))
        })
        try {
            val remaining = ServerSearch.collect(search, 1)
            check(remaining.newest.isEmpty() && !remaining.truncated) { "Exact deletion was not confirmed" }
        } finally {
            protocol.notifyResponseHandlers(search)
        }
    }

    fun deletePermanentBulk(context: Context, uids: Collection<Long>): Boolean =
        withFolder(readWrite = true, uidTarget = true) { folder ->
            if (!allPresent(folder, uids)) return@withFolder false
            val journal = LegacyMoveJournal(context, account.id, folder.fullName, folder.uidValidity, uids)
            journal.exclusive {
                checkMutationAccount(context)
                folder.doCommand { protocol -> deleteExact(protocol, uids); null }
                if (journal.existing() != null) runCatching { journal.finish() }
            }
            true
        }

    data class SeenBatch(val confirmed: Set<Long>, val complete: Boolean, val failure: Exception? = null)

    internal fun markAllSeen(shouldContinue: () -> Boolean = { true },
                             onVerified: ((Set<Long>) -> Unit)? = null): SeenBatch =
        withFolder(readWrite = true, uidTarget = true) { folder ->
            val next = folder.uidNext
            val ceiling = if (next in 1..(UidPaging.MAX_UID + 1)) next - 1
                else if (folder.messageCount == 0) 0L else folder.getUID(folder.getMessage(folder.messageCount))
            check(ceiling in 0..UidPaging.MAX_UID)
            fun scoped(ids: String, key: String): Set<Long> {
                val result = folder.doCommand {
                    ServerSearch.scoped(it, ids, key, MarkMailboxRead.WINDOW_SIZE)
                } as ServerSearch.Result
                check(!result.truncated) { "Mailbox changed during marking" }
                return result.newest.toSet()
            }
            MarkMailboxRead.run(ceiling, window = { through ->
                val end = UidPaging.lastBefore(folder.messageCount, through + 1) { folder.getUID(folder.getMessage(it)) }
                if (end == 0) null else {
                    val start = maxOf(1, end - MarkMailboxRead.WINDOW_SIZE + 1)
                    (if (start == 1) 1L else folder.getUID(folder.getMessage(start)))..through
                }
            }, unread = { scoped("${it.first}:${it.last}", "UNSEEN") },
                mark = { storeFlag(folder, it, "\\Seen", true) },
                verify = { scoped(it.sorted().joinToString(","), "SEEN") },
                shouldContinue = shouldContinue, onVerified = onVerified)
        }

    /** Download one attachment part to [dest]. Plus/Pro only. */
    fun fetchAttachmentTo(uid: Long, expected: BodyExtractor.AttachmentMeta, dest: java.io.File,
                          checkActive: () -> Unit = {}, onProgress: (Long) -> Unit = {}): Boolean =
        withFolder(uidTarget = true) { folder ->
            val m = folder.getMessageByUID(uid) ?: return@withFolder false
            val part = BodyExtractor.matchesAttachment(m, expected) ?: return@withFolder false
            checkActive()
            dest.parentFile?.mkdirs()
            part.inputStream.use { input ->
                dest.outputStream().use { output ->
                    com.shomer.email.attach.FileTransfer.copy(input, output, checkActive = checkActive,
                        checkSpace = com.shomer.email.attach.FileTransfer.diskGuard(dest), onProgress = onProgress)
                }
            }
            true
        }

    /** Bounded decoded bytes of an embedded cid: image. Image-enabled editions only. */
    internal fun fetchEmbeddedByCid(uid: Long, cid: String, maxBytes: Int, checkActive: () -> Unit = {}): ImageSource.Result {
        require(com.shomer.email.FlavorConfig.IMAGES)
        val limit = minOf(maxBytes, ImageSource.MAX_BYTES)
        if (limit <= 0) return ImageSource.Result.Failure.TOO_LARGE
        return withFolder(uidTarget = true) { folder ->
            checkActive()
            val m = folder.getMessageByUID(uid) ?: return@withFolder ImageSource.Result.Failure.UNSUPPORTED
            val part = (try { BodyExtractor.findCidPartChecked(m, cid) }
            catch (_: BodyExtractor.LimitExceeded) { return@withFolder ImageSource.Result.Failure.TOO_LARGE })
                ?: return@withFolder ImageSource.Result.Failure.UNSUPPORTED
            val mime = runCatching { part.contentType.substringBefore(';').trim().lowercase() }
                .getOrDefault("image/*")
            // BODYSTRUCTURE's reported size can include base64 overhead. Bound
            // the transfer estimate, and decide the real limit on decoded input.
            if (part.size > ImageSource.MAX_CID_WIRE_BYTES)
                return@withFolder ImageSource.Result.Failure.TOO_LARGE
            val bytes = part.inputStream.use { ImageSource.read(it, limit, checkActive) }
                ?: return@withFolder ImageSource.Result.Failure.TOO_LARGE
            if (bytes.isEmpty()) ImageSource.Result.Failure.UNSUPPORTED else ImageSource.Result.Data(bytes, mime)
        }
    }

    /** Stream exact transfer-decoded original CID to disk. BODYSTRUCTURE
     * size is not a decoded byte count, so reject only actual transfer bytes. */
    internal fun cidTo(uid: Long, cid: String, temp: java.io.File, preview: Boolean,
                       onProgress: (Long) -> Unit = {}, checkActive: () -> Unit = {}): ImageSource.Original {
        require(com.shomer.email.FlavorConfig.IMAGES &&
            (preview || com.shomer.email.FlavorConfig.ATTACHMENTS))
        val limit = if (preview) ImageSource.MAX_PREVIEW_FILE_BYTES else Long.MAX_VALUE
        return withFolder(uidTarget = true) { folder ->
            checkActive()
            val m = folder.getMessageByUID(uid)
                ?: return@withFolder ImageSource.Original.Refused(ImageSource.Result.Failure.UNSUPPORTED)
            val part = (try { BodyExtractor.findCidPartChecked(m, cid) }
            catch (_: BodyExtractor.LimitExceeded) {
                return@withFolder ImageSource.Original.Refused(ImageSource.Result.Failure.TOO_LARGE)
            }) ?: return@withFolder ImageSource.Original.Refused(ImageSource.Result.Failure.UNSUPPORTED)
            val mime = part.contentType.substringBefore(';').trim().lowercase()
            if (!mime.startsWith("image/"))
                return@withFolder ImageSource.Original.Refused(ImageSource.Result.Failure.UNSUPPORTED)
            part.inputStream.use { ImageSource.toFile(it, temp, mime, limit, checkActive, onProgress) }
        }
    }

    internal fun originalCidTo(uid: Long, cid: String, temp: java.io.File, checkActive: () -> Unit = {},
                               onProgress: (Long) -> Unit = {}) =
        cidTo(uid, cid, temp, preview = false, onProgress = onProgress, checkActive = checkActive)

    /** Best-effort Trash folder detection. */
    /** The server's Drafts folder: the \\Drafts special-use mark first, then by name. */
    fun findDraftsFolder(): String? = withStore { store ->
        val all = store.defaultFolder.list("*").asSequence()
            .filter { (it.type and Folder.HOLDS_MESSAGES) != 0 && it.fullName.length in 1..512 }
            .toList()
        val marked = all.filter { f ->
            (f as? IMAPFolder)?.attributes?.any { it.equals("\\Drafts", true) } == true
        }.map { it.fullName }
        chooseDraftFolder(marked, all.map { it.fullName })
    }

    data class DraftCopy(val uid: Long, val uidValidity: Long)

    class DraftCopyUnconfirmed : java.io.IOException("Server draft copy couldn't be verified")

    /** Confirm exact identity, not merely IMAP SEARCH's substring match. */
    private fun exactDraftUid(folder: IMAPFolder, messageId: String): Long? {
        val search = folder.doCommand {
            ServerSearch.run(it, javax.mail.search.HeaderTerm("Message-ID", messageId), UidPaging.MAX_SEARCH_HITS)
        } as ServerSearch.Result
        val hits = if (search.newest.isEmpty()) emptyArray()
            else folder.getMessagesByUID(search.newest).filterNotNull().toTypedArray()
        if (search.truncated || hits.map { folder.getUID(it) }.toSet() != search.newest.toSet())
            throw DraftCopyUnconfirmed()
        if (hits.isNotEmpty()) folder.fetch(hits, FetchProfile().apply {
            add(UIDFolder.FetchProfileItem.UID)
            add(FetchProfile.Item.FLAGS)
            add("Message-ID")
        })
        val candidates = hits.map {
            val header = SentMessageIdentity.expected(it.getHeader("Message-ID")) ?: throw DraftCopyUnconfirmed()
            Triple(folder.getUID(it), header, it.isSet(Flags.Flag.DRAFT) && !it.isSet(Flags.Flag.DELETED))
        }.filter { it.second == messageId }
        if (candidates.isEmpty()) return null
        return candidates.singleOrNull()?.takeIf { it.third }?.first ?: throw DraftCopyUnconfirmed()
    }

    /** No automatic second APPEND after an ambiguous handoff. */
    fun appendDraftCopy(
        msg: javax.mail.internet.MimeMessage, messageId: String, old: DraftCopy?,
        beforeAppend: (Long) -> Unit
    ): DraftCopy = withFolder(readWrite = true) { folder ->
        val validity = folder.uidValidity
        if (old != null && old.uidValidity == validity && folder.getMessageByUID(old.uid) != null) {
            folder.doCommand { protocol ->
                if (!protocol.hasCapability("UIDPLUS")) throw SafeDeleteUnavailable()
                null
            }
        }
        msg.setHeader("Message-ID", messageId)
        msg.setFlag(Flags.Flag.DRAFT, true)
        msg.setFlag(Flags.Flag.SEEN, true)
        beforeAppend(validity)
        val append = folder.appendUIDMessages(arrayOf(msg))?.firstOrNull()
        val uid = append?.takeIf { it.uidvalidity == validity && it.uid > 0 }?.uid
            ?: exactDraftUid(folder, messageId) ?: throw DraftCopyUnconfirmed()
        DraftCopy(uid, validity)
    }

    fun findDraftCopy(messageId: String): DraftCopy? = withFolder { folder ->
        exactDraftUid(folder, messageId)?.let { DraftCopy(it, folder.uidValidity) }
    }

    fun knownDraftCopy(uid: Long): DraftCopy? = withFolder(uidTarget = true) { folder ->
        val message = folder.getMessageByUID(uid) ?: return@withFolder null
        if (message.isSet(Flags.Flag.DRAFT) && !message.isSet(Flags.Flag.DELETED)) DraftCopy(uid, folder.uidValidity)
        else null
    }

    /** Already missing is success only after an authoritative exact UID query. */
    fun removeDraftCopy(uid: Long) = withFolder(readWrite = true, uidTarget = true) { folder ->
        require(uid in 1..UidPaging.MAX_UID)
        folder.doCommand { protocol ->
            val reply = protocol.command("UID SEARCH", Argument().apply {
                writeAtom("UID")
                writeAtom(uid.toString())
            })
            val hits = try { ServerSearch.collect(reply, 1) } finally { protocol.notifyResponseHandlers(reply) }
            if (hits.truncated || hits.newest.any { it != uid }) throw DraftCopyUnconfirmed()
            if (hits.newest.any()) deleteExact(protocol, listOf(uid))
            null
        }
        Unit
    }

    /** What [appendSent] did. */
    enum class SentCopy { SAVED, ALREADY_THERE, WAIT_FOR_AUTOFILING, NO_SENT_FOLDER }

    /** Read-only lookup of the original frozen MIME Message-ID. A complete
     * negative is useful for duplicate warnings, never proof that SMTP failed. */
    internal fun verifySent(raw: java.io.InputStream): SentMessageIdentity.Result = withStore { store ->
        val mid = SentMessageIdentity.expected(javax.mail.internet.MimeMessage(session(), raw).getHeader("Message-ID"))
            ?: return@withStore SentMessageIdentity.Result.UNVERIFIED
        val name = findSentFolder(store) ?: return@withStore SentMessageIdentity.Result.UNVERIFIED
        val folder = store.getFolder(name) as IMAPFolder
        folder.open(Folder.READ_ONLY)
        try {
            exactSentIdentity(folder, mid)
        } finally {
            runCatching { folder.close(false) }
        }
    }

    /**
     * Verify exact filing, never infer success from IMAP provider alone. For mail actually
     * submitted through Google SMTP, do not auto-append into a Google mailbox if the
     * provider's automatic filing cannot yet be verified; retain the staged copy.
     */
    fun appendSent(raw: ByteArray): SentCopy = appendSent(raw.inputStream())

    fun appendSent(raw: java.io.InputStream, googleSmtp: Boolean = false): SentCopy = withStore { store ->
        val expectedAutoFile = googleSmtp && (isGmailHost(account.imapHost) ||
            (store as? com.sun.mail.imap.IMAPStore)?.hasCapability("X-GM-EXT-1") == true)
        val name = findSentFolder(store) ?: return@withStore SentCopy.NO_SENT_FOLDER
        val msg = javax.mail.internet.MimeMessage(session(), raw)
        val folder = store.getFolder(name) as IMAPFolder
        folder.open(Folder.READ_WRITE)
        try {
            val mid = SentMessageIdentity.expected(msg.getHeader("Message-ID"))
                ?: throw java.io.IOException("Could not identify the staged Sent copy")
            when (exactSentIdentity(folder, mid)) {
                SentMessageIdentity.Result.PRESENT -> return@withStore SentCopy.ALREADY_THERE
                SentMessageIdentity.Result.ABSENT -> if (expectedAutoFile) return@withStore SentCopy.WAIT_FOR_AUTOFILING else Unit
                SentMessageIdentity.Result.UNVERIFIED -> throw java.io.IOException("Could not verify a Sent copy")
            }
            msg.setFlag(Flags.Flag.SEEN, true)
            folder.appendMessages(arrayOf(msg))
            SentCopy.SAVED
        } finally {
            runCatching { folder.close(false) }
        }
    }

    private fun exactSentIdentity(folder: IMAPFolder, mid: String): SentMessageIdentity.Result {
        // UID SEARCH is server-only. HEADER searches by substring, so
        // resolve exact UIDs and retrieve headers before deciding.
        val search = folder.doCommand {
            ServerSearch.run(it, javax.mail.search.HeaderTerm("Message-ID", mid), UidPaging.MAX_SEARCH_HITS)
        } as ServerSearch.Result
        val hits = if (search.newest.isEmpty()) emptyArray() else
            folder.getMessagesByUID(search.newest).filterNotNull().toTypedArray()
        if (hits.isNotEmpty()) folder.fetch(hits, FetchProfile().apply {
            add(UIDFolder.FetchProfileItem.UID)
            add(FetchProfile.Item.FLAGS)
            add("Message-ID")
        })
        val candidates = hits.map {
            SentMessageIdentity.Candidate(folder.getUID(it), it.getHeader("Message-ID").orEmpty().toList(),
                it.isSet(Flags.Flag.DELETED))
        }
        return SentMessageIdentity.check(mid, search.newest, search.truncated, candidates)
    }

    private fun findSentFolder(store: javax.mail.Store): String? {
        val all = store.defaultFolder.list("*").asSequence()
            .filter { (it.type and Folder.HOLDS_MESSAGES) != 0 && it.fullName.length in 1..512 }
            .toList()
        val marked = all.filter { f ->
            (f as? IMAPFolder)?.attributes?.any { it.equals("\\Sent", true) } == true
        }.map { it.fullName }
        return chooseSentFolder(marked, all.map { it.fullName })
    }

    fun findTrashFolder(): String? = withStore { store ->
        val all = store.defaultFolder.list("*").filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }
        (all.firstOrNull { folder ->
            (folder as? IMAPFolder)?.attributes?.any { it.equals("\\Trash", true) } == true
        } ?: all.firstOrNull { it.name.equals("Trash", true) || it.name.equals("Deleted Items", true) })?.fullName
    }
}

/** No fallback to a fuzzy basename or an unknown shared hierarchy. */
internal fun chooseDraftFolder(specialUse: List<String>, names: List<String>): String? {
    val special = specialUse.distinct()
    if (special.isNotEmpty()) return special.singleOrNull()
    val exact = setOf("drafts", "draft", "inbox.drafts", "inbox/drafts", "[gmail]/drafts", "[google mail]/drafts")
    return names.distinct().filter { it.lowercase(java.util.Locale.ROOT) in exact }.singleOrNull()
}

/** A local Sent copy must not be filed into an inferred shared mailbox. */
internal fun chooseSentFolder(specialUse: List<String>, names: List<String>): String? {
    val special = specialUse.distinct()
    if (special.isNotEmpty()) return special.singleOrNull()
    val exact = setOf("sent", "sent items", "sent mail", "[gmail]/sent mail", "[google mail]/sent mail",
        "inbox.sent", "inbox/sent", "sent messages")
    return names.distinct().filter { it.lowercase(java.util.Locale.ROOT) in exact }.singleOrNull()
}

/** Gmail / Googlemail IMAP host (Workspace on a custom domain is caught by X-GM-EXT-1). */
fun isGmailHost(host: String): Boolean {
    val h = host.trim().lowercase()
    return h == "imap.gmail.com" || h == "imap.googlemail.com" ||
        h.endsWith(".gmail.com") || h.endsWith(".googlemail.com")
}
