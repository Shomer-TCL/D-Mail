package io.github.theonionsarewatching.shtigletz.mail

import com.sun.mail.imap.IMAPFolder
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
    private val folderName: String = "INBOX"
) {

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
        val refs: String = ""
    )

    data class FullMessage(
        val envelope: Envelope,
        val body: BodyExtractor.Extracted
    )

    /** One page of envelopes plus the info needed to page further back. */
    data class Page(
        val envelopes: List<Envelope>,
        val totalCount: Int,
        val windowStart: Int   // lowest sequence number fetched; >1 means older mail exists
    )

    private fun session(): Session {
        val props = Properties()
        props["mail.store.protocol"] = "imap"
        props["mail.imap.host"] = account.imapHost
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

    private fun <T> withFolder(readWrite: Boolean = false, block: (IMAPFolder) -> T): T =
        withStore { store ->
            val folder = store.getFolder(folderName) as IMAPFolder
            folder.open(if (readWrite) Folder.READ_WRITE else Folder.READ_ONLY)
            try {
                block(folder)
            } finally {
                runCatching { folder.close(false) }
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

    /**
     * Envelope metadata only — no bodies, no attachment bytes.
     * Pass beforeSeq=null for the newest page; pass the previous Page's
     * windowStart to load the next older page.
     */
    fun fetchPage(beforeSeq: Int?, pageSize: Int): Page = withFolder { folder ->
        val total = folder.messageCount
        val end = (beforeSeq?.minus(1) ?: total)
        if (total <= 0 || end < 1) return@withFolder Page(emptyList(), total, 1)
        val start = maxOf(1, end - pageSize + 1)
        val msgs = folder.getMessages(start, end)
        folder.fetch(msgs, envelopeProfile())
        Page(msgs.map { toEnvelope(folder, it) }.reversed(), total, start)
    }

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
        return fp
    }

    /**
     * Server-side IMAP SEARCH over the WHOLE folder (not just the pages
     * loaded): subject, sender, To and body text. The server does the
     * matching; only envelopes of the newest [limit] hits come back.
     */
    fun search(query: String, limit: Int = 100): List<Envelope> = withFolder { folder ->
        val q = query.trim()
        if (q.isEmpty()) return@withFolder emptyList()
        val term: SearchTerm = OrTerm(
            arrayOf(
                SubjectTerm(q),
                FromStringTerm(q),
                RecipientStringTerm(Message.RecipientType.TO, q),
                BodyTerm(q)
            )
        )
        val hits = folder.search(term)
            .sortedByDescending { it.messageNumber }
            .take(limit)
            .toTypedArray()
        if (hits.isEmpty()) return@withFolder emptyList()
        folder.fetch(hits, envelopeProfile())
        hits.map { toEnvelope(folder, it) }
    }

    private fun toEnvelope(folder: IMAPFolder, m: Message): Envelope {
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
            refs = header(m, "References")
        )
    }

    private fun header(m: Message, name: String): String =
        runCatching { m.getHeader(name)?.joinToString(" ") }.getOrNull()
            ?.replace(Regex("\\s+"), " ")?.trim() ?: ""

    /**
     * Fetch one message's TEXT parts only (see BodyExtractor for the kosher
     * guarantee). mail.imap.peek is on, so this does NOT mark the message
     * seen unless markSeen is true.
     */
    fun fetchMessage(uid: Long, markSeen: Boolean): FullMessage? =
        withFolder(readWrite = markSeen) { folder ->
            val m = folder.getMessageByUID(uid) ?: return@withFolder null
            val body = BodyExtractor.extract(m)
            if (markSeen) {
                runCatching { folder.setFlags(arrayOf(m), Flags(Flags.Flag.SEEN), true) }
            }
            FullMessage(toEnvelope(folder, m), body)
        }

    fun setSeen(uid: Long, seen: Boolean): Boolean = withFolder(readWrite = true) { folder ->
        val m = folder.getMessageByUID(uid) ?: return@withFolder false
        folder.setFlags(arrayOf(m), Flags(Flags.Flag.SEEN), seen)
        true
    }

    fun setFlagged(uid: Long, flagged: Boolean): Boolean = withFolder(readWrite = true) { folder ->
        val m = folder.getMessageByUID(uid) ?: return@withFolder false
        folder.setFlags(arrayOf(m), Flags(Flags.Flag.FLAGGED), flagged)
        true
    }

    fun deletePermanent(uid: Long): Boolean = withFolder(readWrite = true) { folder ->
        val m = folder.getMessageByUID(uid) ?: return@withFolder false
        folder.setFlags(arrayOf(m), Flags(Flags.Flag.DELETED), true)
        folder.expunge()
        true
    }

    /** MOVE if the server supports it, otherwise COPY + delete + expunge. */
    fun moveTo(uid: Long, targetFolder: String): Boolean = withFolder(readWrite = true) { folder ->
        val m = folder.getMessageByUID(uid) ?: return@withFolder false
        val dest = folder.store.getFolder(targetFolder)
        try {
            folder.moveMessages(arrayOf(m), dest)
        } catch (e: Exception) {
            folder.copyMessages(arrayOf(m), dest)
            folder.setFlags(arrayOf(m), Flags(Flags.Flag.DELETED), true)
            folder.expunge()
        }
        true
    }

    // ---- Bulk actions (multi-select, mark all read) ----

    private fun byUids(folder: IMAPFolder, uids: Collection<Long>): Array<Message> =
        folder.getMessagesByUID(uids.toLongArray()).filterNotNull().toTypedArray()

    fun setSeenBulk(uids: Collection<Long>, seen: Boolean): Boolean = withFolder(readWrite = true) { folder ->
        val ms = byUids(folder, uids)
        if (ms.isNotEmpty()) folder.setFlags(ms, Flags(Flags.Flag.SEEN), seen)
        true
    }

    fun setFlaggedBulk(uids: Collection<Long>, flagged: Boolean): Boolean = withFolder(readWrite = true) { folder ->
        val ms = byUids(folder, uids)
        if (ms.isNotEmpty()) folder.setFlags(ms, Flags(Flags.Flag.FLAGGED), flagged)
        true
    }

    fun moveBulk(uids: Collection<Long>, targetFolder: String): Boolean = withFolder(readWrite = true) { folder ->
        val ms = byUids(folder, uids)
        if (ms.isEmpty()) return@withFolder true
        val dest = folder.store.getFolder(targetFolder)
        try {
            folder.moveMessages(ms, dest)
        } catch (e: Exception) {
            folder.copyMessages(ms, dest)
            folder.setFlags(ms, Flags(Flags.Flag.DELETED), true)
            folder.expunge()
        }
        true
    }

    fun deletePermanentBulk(uids: Collection<Long>): Boolean = withFolder(readWrite = true) { folder ->
        val ms = byUids(folder, uids)
        if (ms.isNotEmpty()) {
            folder.setFlags(ms, Flags(Flags.Flag.DELETED), true)
            folder.expunge()
        }
        true
    }

    /** Every unread message in the folder, not only the loaded pages. */
    fun markAllSeen(): Boolean = withFolder(readWrite = true) { folder ->
        val unread = folder.search(javax.mail.search.FlagTerm(Flags(Flags.Flag.SEEN), false))
        if (unread.isNotEmpty()) folder.setFlags(unread, Flags(Flags.Flag.SEEN), true)
        true
    }

    /** Download one attachment part to [dest]. Plus/Pro only. */
    fun fetchAttachmentTo(uid: Long, index: Int, dest: java.io.File): Boolean =
        withFolder { folder ->
            val m = folder.getMessageByUID(uid) ?: return@withFolder false
            val part = BodyExtractor.findBlockedPart(m, index) ?: return@withFolder false
            dest.parentFile?.mkdirs()
            part.inputStream.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            true
        }

    /** Bytes + mime of an embedded cid: image. Pro only. */
    fun fetchEmbeddedByCid(uid: Long, cid: String, maxBytes: Int = 3_000_000): Pair<ByteArray, String>? =
        withFolder { folder ->
            val m = folder.getMessageByUID(uid) ?: return@withFolder null
            val part = BodyExtractor.findCidPart(m, cid) ?: return@withFolder null
            val mime = runCatching { part.contentType.substringBefore(';').trim().lowercase() }
                .getOrDefault("image/*")
            val bytes = part.inputStream.use { it.readBytes() }
            if (bytes.size > maxBytes) null else bytes to mime
        }

    /** Best-effort Trash folder detection. */
    /** The server's Drafts folder: the \\Drafts special-use mark first, then by name. */
    fun findDraftsFolder(): String? = withStore { store ->
        val all = store.defaultFolder.list("*")
            .filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }
        val marked = all.firstOrNull { f ->
            (f as? IMAPFolder)?.attributes?.any { it.equals("\\Drafts", true) } == true
        }
        (marked ?: all.firstOrNull { it.name.equals("Drafts", true) || it.name.equals("Draft", true) }
            ?: all.firstOrNull { it.name.contains("draft", true) })?.fullName
    }

    /**
     * Put [msg] in [draftsFolder] with the \\Draft flag and remove our older
     * copy [oldUid] (if any). Returns the new UID, or -1 if the server gave none.
     */
    fun saveDraft(msg: javax.mail.internet.MimeMessage, draftsFolder: String, oldUid: Long): Long =
        withStore { store ->
            val folder = store.getFolder(draftsFolder) as IMAPFolder
            folder.open(Folder.READ_WRITE)
            try {
                msg.setFlag(Flags.Flag.DRAFT, true)
                msg.setFlag(Flags.Flag.SEEN, true)
                val uids = folder.appendUIDMessages(arrayOf(msg))
                if (oldUid > 0) {
                    folder.getMessageByUID(oldUid)?.let {
                        it.setFlag(Flags.Flag.DELETED, true)
                        folder.expunge()
                    }
                }
                uids?.firstOrNull()?.uid ?: -1L
            } finally {
                runCatching { folder.close(false) }
            }
        }

    fun findTrashFolder(): String? {
        val names = runCatching { listFolders() }.getOrDefault(emptyList())
        return names.firstOrNull { it.equals("Trash", true) }
            ?: names.firstOrNull { it.substringAfterLast('/').equals("Trash", true) }
            ?: names.firstOrNull { it.contains("trash", true) }
            ?: names.firstOrNull { it.contains("deleted", true) }
    }
}
