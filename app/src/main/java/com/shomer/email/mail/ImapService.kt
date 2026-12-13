package com.shomer.email.mail

import android.content.Context
import com.sun.mail.imap.IMAPFolder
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
    companion object { private val observationSequence = AtomicLong() }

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
        val originalCcAddresses: String? = null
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
        val searchTruncated: Boolean = false
    )

    private fun session(): Session {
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
        props["mail.imap.partialfetch"] = "true"
        // PEEK: reading a body must NOT implicitly mark the message seen —
        // offline prefetch depends on this. Seen is set explicitly.
        props["mail.imap.peek"] = "true"
        return Session.getInstance(props)
    }

    private fun <T> withStore(block: (javax.mail.Store) -> T): T {
        val store = session().getStore("imap")
        store.connect(account.imapHost, account.email, account.password)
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
        val stamp = observationSequence.incrementAndGet()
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

    /** Connect + open the folder and disconnect. Used by setup validation. */
    fun testConnection() {
        withFolder { /* connection + folder open is the test */ }
    }

    /** All selectable folders on the server. */
    fun listFolders(): List<String> = withStore { store ->
        store.defaultFolder.list("*")
            .filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }
            .map { it.fullName }
            .sorted()
    }

    /** Server-side unread count via STATUS (no folder open needed). */
    fun unreadCount(): Int = withStore { store ->
        store.getFolder(folderName).unreadMessageCount
    }

    internal data class NotificationBatch(
        val uidValidity: Long, val mailboxObservation: Long, val through: Long,
        val hasMore: Boolean, val unread: List<Envelope>
    )

    /** A bounded UID window, unaffected by shifting IMAP sequence numbers. */
    internal fun notificationBatch(
        prior: com.shomer.email.notify.NotificationCatchUp.Cursor?
    ): NotificationBatch = withObservedFolder { folder, observation ->
        val validity = folder.uidValidity
        val next = folder.uidNext
        val ceiling = if (next > 0) next - 1 else {
            val count = folder.messageCount
            if (count == 0) 0L else folder.getUID(folder.getMessage(count)).also {
                check(it > 0L) { "Could not determine inbox state" }
            }
        }
        val chunk = com.shomer.email.notify.NotificationCatchUp.window(prior, validity, ceiling)
        val unread = if (!chunk.fetch) emptyList() else {
            val after = checkNotNull(prior).through
            val range = (after + 1)..chunk.through
            val messages = verifiedUidMessages(folder, range, (chunk.through - after).toInt())
            messages.filterNot { it.isSet(Flags.Flag.SEEN) || it.isSet(Flags.Flag.DELETED) }
                .map { toEnvelope(folder, it, observation) }
                .sortedByDescending { it.uid }
        }
        NotificationBatch(validity, observation, chunk.through, chunk.more, unread)
    }

    /**
     * Fetch a page within a stable UID boundary (exclusive), regardless of
     * messages removed since the previous call. The sequence positions used
     * to find the lower edge never leave this connection. Separately verify
     * membership of the exact UID interval before replacing cached entries.
     */
    fun fetchPage(beforeUid: Long?, pageSize: Int): Page =
        withObservedFolder(uidTarget = beforeUid != null) { folder, stamp ->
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
            if (upper < lower) return@withObservedFolder Page(emptyList(), total, null, validity, stamp)
            val range = lower..upper
            // JavaMail's range API silently omits UIDs it could not map to
            // Message objects. Keep the actual tagged-OK protocol membership
            // separate, then require one validated envelope per returned UID.
            val messages = verifiedUidMessages(folder, range, size)
            val envelopes = messages.map { toEnvelope(folder, it, stamp) }.sortedByDescending { it.uid }
            Page(envelopes, total, lower.takeIf { start > 1 }, validity, stamp, verifiedRange = range)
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
    private fun envelopeProfile(): FetchProfile {
        val fp = FetchProfile()
        fp.add(FetchProfile.Item.ENVELOPE)
        fp.add(FetchProfile.Item.FLAGS)
        fp.add(FetchProfile.Item.CONTENT_INFO) // BODYSTRUCTURE metadata only
        fp.add(UIDFolder.FetchProfileItem.UID)
        // Two header lines for conversation view (headers only, no body bytes).
        fp.add("References")
        fp.add("In-Reply-To")
        fp.add("Reply-To")
        fp.add("To")
        fp.add("Cc")
        return fp
    }

    /**
     * Server-side IMAP SEARCH over the WHOLE folder (not just the pages
     * loaded): subject, sender, To and body text. The server does the
     * matching; only envelopes of the newest [limit] hits come back.
     */
    fun search(query: String, limit: Int = 100): List<Envelope> = searchPage(query, limit).envelopes

    fun searchPage(query: String, limit: Int = 100): Page = withObservedFolder { folder, stamp ->
        val q = query.trim()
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
        val envelopes = hits.map { toEnvelope(folder, it, stamp) }.filter { it.uid in selected }
            .sortedByDescending { it.uid }
        Page(envelopes, folder.messageCount, null, folder.uidValidity, stamp, searchTruncated = matches.truncated)
    }

    private fun toEnvelope(folder: IMAPFolder, m: Message, observation: Long): Envelope {
        val from = runCatching { m.from?.firstOrNull() as? InternetAddress }.getOrNull()
        return Envelope(
            uid = folder.getUID(m),
            fromName = from?.personal ?: from?.address ?: "(unknown)",
            fromEmail = from?.address ?: "",
            subject = runCatching { m.subject }.getOrNull() ?: "(no subject)",
            dateMillis = (runCatching { m.receivedDate }.getOrNull()
                ?: runCatching { m.sentDate }.getOrNull())?.time ?: 0L,
            seen = m.isSet(Flags.Flag.SEEN),
            flagged = m.isSet(Flags.Flag.FLAGGED),
            // Heuristic from BODYSTRUCTURE only — indicator, nothing downloaded.
            hasAttachment = runCatching { m.isMimeType("multipart/mixed") }.getOrDefault(false),
            messageId = runCatching { (m as? javax.mail.internet.MimeMessage)?.messageID }.getOrNull()?.trim() ?: "",
            inReplyTo = header(m, "In-Reply-To"),
            refs = header(m, "References"),
            uidValidity = folder.uidValidity,
            mailboxObservation = observation,
            replyToAddresses = addressHeader(m, "Reply-To"),
            originalToAddresses = addressHeader(m, "To"),
            originalCcAddresses = addressHeader(m, "Cc")
        )
    }

    private fun addressHeader(m: Message, field: String): String? =
        runCatching { m.getHeader(field)?.joinToString(", ")?.replace(Regex("[\r\n]+"), " ") ?: "" }
            .getOrNull()

    private fun header(m: Message, name: String): String =
        runCatching { m.getHeader(name)?.joinToString(" ") }.getOrNull()
            ?.replace(Regex("\\s+"), " ")?.trim() ?: ""

    /**
     * Fetch one message's TEXT parts only (see BodyExtractor for the kosher
     * guarantee). mail.imap.peek is on, so this does NOT mark the message
     * seen unless markSeen is true.
     */
    fun fetchMessage(uid: Long, markSeen: Boolean): FullMessage? =
        withObservedFolder(readWrite = markSeen, uidTarget = true) { folder, stamp ->
            val m = folder.getMessageByUID(uid) ?: return@withObservedFolder null
            val body = BodyExtractor.extract(m)
            val envelope = toEnvelope(folder, m, stamp)
            if (markSeen) {
                storeFlag(folder, listOf(uid), "\\Seen", true)
                FullMessage(envelope.copy(seen = true), body)
            } else FullMessage(envelope, body)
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
            storeFlag(folder, uids, flag, enabled)
            true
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
            current.imapSsl != account.imapSsl) throw MailboxChanged()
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

    fun markAllSeen(): Boolean = withFolder(readWrite = true, uidTarget = true) { folder ->
        val unread = folder.search(javax.mail.search.FlagTerm(Flags(Flags.Flag.SEEN), false))
        if (unread.isNotEmpty()) {
            val profile = FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID) }
            folder.fetch(unread, profile)
            unread.map { folder.getUID(it) }.filter { it > 0 }.chunked(200).forEach {
                storeFlag(folder, it, "\\Seen", true)
            }
        }
        true
    }

    /** Download one attachment part to [dest]. Plus/Pro only. */
    fun fetchAttachmentTo(uid: Long, index: Int, dest: java.io.File): Boolean =
        withFolder(uidTarget = true) { folder ->
            val m = folder.getMessageByUID(uid) ?: return@withFolder false
            val part = BodyExtractor.findBlockedPart(m, index) ?: return@withFolder false
            dest.parentFile?.mkdirs()
            part.inputStream.use { input ->
                dest.outputStream().use { output ->
                    com.shomer.email.attach.AttachmentCache.copyBounded(input, output)
                }
            }
            true
        }

    /** Bytes + mime of an embedded cid: image. Pro only. */
    fun fetchEmbeddedByCid(uid: Long, cid: String, maxBytes: Int = 3_000_000): Pair<ByteArray, String>? =
        withFolder(uidTarget = true) { folder ->
            val m = folder.getMessageByUID(uid) ?: return@withFolder null
            val part = BodyExtractor.findCidPart(m, cid) ?: return@withFolder null
            val mime = runCatching { part.contentType.substringBefore(';').trim().lowercase() }
                .getOrDefault("image/*")
            if (part.size > maxBytes) return@withFolder null
            val output = java.io.ByteArrayOutputStream()
            part.inputStream.use { input ->
                com.shomer.email.attach.AttachmentCache.copyBounded(input, output, maxBytes.toLong())
            }
            output.toByteArray() to mime
        }

    /** Best-effort Trash folder detection. */
    /** The server's Drafts folder: the \\Drafts special-use mark first, then by name. */
    fun findDraftsFolder(): String? = withStore { store ->
        val all = store.defaultFolder.list("*")
            .filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }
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
        val matches = hits.filter { m ->
            val headers = m.getHeader("Message-ID") ?: throw DraftCopyUnconfirmed()
            if (headers.size != 1) throw DraftCopyUnconfirmed()
            headers.single().trim() == messageId && m.isSet(Flags.Flag.DRAFT) && !m.isSet(Flags.Flag.DELETED)
        }
        if (matches.size > 1) throw DraftCopyUnconfirmed()
        return matches.singleOrNull()?.let { folder.getUID(it).takeIf { uid -> uid > 0 } ?: throw DraftCopyUnconfirmed() }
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
            when (SentMessageIdentity.check(mid, search.newest, search.truncated, candidates)) {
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

    private fun findSentFolder(store: javax.mail.Store): String? {
        val all = store.defaultFolder.list("*")
            .filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }
        all.firstOrNull { f ->
            (f as? IMAPFolder)?.attributes?.any { it.equals("\\Sent", true) } == true
        }?.let { return it.fullName }
        val known = listOf("Sent", "Sent Items", "Sent Mail", "[Gmail]/Sent Mail", "INBOX.Sent", "INBOX/Sent", "Sent Messages")
        for (k in known) all.firstOrNull { it.fullName.equals(k, true) }?.let { return it.fullName }
        for (k in known) all.firstOrNull { it.name.equals(k, true) }?.let { return it.fullName }
        return null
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

/** Gmail / Googlemail IMAP host (Workspace on a custom domain is caught by X-GM-EXT-1). */
fun isGmailHost(host: String): Boolean {
    val h = host.trim().lowercase()
    return h == "imap.gmail.com" || h == "imap.googlemail.com" ||
        h.endsWith(".gmail.com") || h.endsWith(".googlemail.com")
}
