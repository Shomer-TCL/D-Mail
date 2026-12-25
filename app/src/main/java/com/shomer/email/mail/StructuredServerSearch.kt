package com.shomer.email.mail

import com.sun.mail.iap.Argument
import com.sun.mail.iap.ProtocolException
import com.sun.mail.iap.Response
import com.sun.mail.imap.protocol.BODYSTRUCTURE
import com.sun.mail.imap.protocol.FetchResponse
import com.sun.mail.imap.protocol.IMAPProtocol
import com.sun.mail.imap.protocol.UID
import java.util.Date
import java.util.Locale
import javax.mail.Flags
import javax.mail.Message
import javax.mail.search.AndTerm
import javax.mail.search.BodyTerm
import javax.mail.search.ComparisonTerm
import javax.mail.search.FlagTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.OrTerm
import javax.mail.search.ReceivedDateTerm
import javax.mail.search.RecipientStringTerm
import javax.mail.search.SearchTerm
import javax.mail.search.SubjectTerm

/** Cursor belongs exclusively to a selected mailbox generation and one search visit. */
internal data class StructuredSearchCursor(
    val validity: Long = 0, val beforeUid: Long? = null, val done: Boolean = false, val round: Int = 0
)

internal data class StructuredSearchBatch(
    val folder: String, val page: ImapService.Page?, val cursor: StructuredSearchCursor, val partial: Boolean,
    val cachePage: ImapService.Page? = page
)

internal data class StructuredSearchSummary(
    val pending: Boolean, val partial: Boolean, val listingFailed: Boolean = false,
    val excludedFolders: Set<String> = emptySet(), val includedFolders: Set<String>? = null
)

/** Name fallback for cached folders; server scope also checks SPECIAL-USE attributes. */
internal fun isTrashJunkFolderName(name: String): Boolean {
    val leaf = name.substringAfterLast('/').substringAfterLast('.').trim().lowercase(Locale.ROOT)
    return leaf in setOf("trash", "junk", "junk email", "junk e-mail", "spam", "deleted",
        "deleted items", "deleted messages", "bin")
}

/** Bounded native search planning and metadata-only post-filtering. */
internal object StructuredServerSearch {
    const val WINDOW_MESSAGES = 1024
    const val MAX_NATIVE_WINDOWS = 4
    const val WINDOW_BUDGET_MS = 20_000L
    const val VISIT_BUDGET_MS = 35_000L
    const val MAX_FOLDER_PAGES = 4
    const val MULTI_FOLDER_HITS = 25
    const val STRUCTURE_BATCH = 16
    private const val DATE_MARGIN_MS = 2 * 86_400_000L

    fun foldersForVisit(names: List<String>, cursors: Map<String, StructuredSearchCursor>): List<String> =
        names.distinct().filter { cursors[it]?.done != true }
            .sortedWith(compareBy<String> { cursors[it]?.round ?: -1 }
                .thenBy { if (it.equals("INBOX", true)) 0 else 1 }.thenBy { it })
            .take(MAX_FOLDER_PAGES)

    fun excludedFolder(name: String, attributes: Collection<String>): Boolean {
        val special = setOf("\\trash", "\\junk", "\\spam")
        if (attributes.any { it.lowercase(Locale.ROOT) in special }) return true
        return isTrashJunkFolderName(name)
    }

    /** Native AND terms; general search remains OR. Attachment is deliberately not a SEARCH key. */
    fun term(criteria: SearchCriteria): SearchTerm? {
        val terms = mutableListOf<SearchTerm>()
        fun q(value: String): String = value.trim().also {
            require(it.length <= MailboxLimits.SEARCH_QUERY && it.none { c -> c == '\r' || c == '\n' || c == '\u0000' })
        }
        fun recipients(value: String): SearchTerm = OrTerm(arrayOf(
            RecipientStringTerm(Message.RecipientType.TO, value),
            RecipientStringTerm(Message.RecipientType.CC, value)
        ))
        q(criteria.general).takeIf { it.isNotEmpty() }?.let {
            terms += OrTerm(arrayOf(FromStringTerm(it), recipients(it), SubjectTerm(it), BodyTerm(it)))
        }
        q(criteria.from).takeIf { it.isNotEmpty() }?.let { terms += FromStringTerm(criteria.exactFromAddress() ?: it) }
        q(criteria.toCc).takeIf { it.isNotEmpty() }?.let { terms += recipients(it) }
        q(criteria.subject).takeIf { it.isNotEmpty() }?.let { terms += SubjectTerm(it) }
        q(criteria.body).takeIf { it.isNotEmpty() }?.let { terms += BodyTerm(it) }
        if (criteria.read != SearchChoice.ANY)
            terms += FlagTerm(Flags(Flags.Flag.SEEN), criteria.read == SearchChoice.YES)
        if (criteria.starred != SearchChoice.ANY)
            terms += FlagTerm(Flags(Flags.Flag.FLAGGED), criteria.starred == SearchChoice.YES)
        // IMAP compares INTERNALDATE calendar days (server/message offset may differ from the
        // device's day boundaries). Widen the native day interval, then test exact milliseconds.
        criteria.fromMillis?.let {
            require(it > Long.MIN_VALUE + DATE_MARGIN_MS)
            terms += ReceivedDateTerm(ComparisonTerm.GE, Date(it - DATE_MARGIN_MS))
        }
        criteria.toExclusiveMillis?.let {
            require(it < Long.MAX_VALUE - DATE_MARGIN_MS)
            terms += ReceivedDateTerm(ComparisonTerm.LT, Date(it + DATE_MARGIN_MS))
        }
        return when (terms.size) { 0 -> null; 1 -> terms[0]; else -> AndTerm(terms.toTypedArray()) }
    }

    enum class Match { YES, NO, UNKNOWN }

    /** Post-check values the envelope can reliably establish after the server search snapshot. */
    fun dateAndFlags(criteria: SearchCriteria, dateMillis: Long, seen: Boolean, flagged: Boolean): Match {
        if (criteria.read != SearchChoice.ANY && seen != (criteria.read == SearchChoice.YES)) return Match.NO
        if (criteria.starred != SearchChoice.ANY && flagged != (criteria.starred == SearchChoice.YES)) return Match.NO
        if (criteria.fromMillis != null || criteria.toExclusiveMillis != null) {
            if (dateMillis == 0L) return Match.UNKNOWN
            if (!criteria.matchesDate(dateMillis)) return Match.NO
        }
        return Match.YES
    }

    fun attachmentMatch(choice: SearchChoice, state: AttachmentState): Match = when {
        choice == SearchChoice.ANY -> Match.YES
        state == AttachmentState.UNKNOWN -> Match.UNKNOWN
        (choice == SearchChoice.YES) == (state == AttachmentState.PRESENT) -> Match.YES
        else -> Match.NO
    }

    /** Conservative BODYSTRUCTURE tree: explicit attachment or named non-inline part is present;
     * a body or a known inline related resource is absent. Ambiguous/missing data stays unknown. */
    fun classify(root: BODYSTRUCTURE): AttachmentState {
        var count = 0
        fun walk(node: BODYSTRUCTURE, related: Boolean, depth: Int): AttachmentState {
            if (++count > 256 || depth > 24) return AttachmentState.UNKNOWN
            val type = node.type?.lowercase(Locale.ROOT) ?: return AttachmentState.UNKNOWN
            val subtype = node.subtype?.lowercase(Locale.ROOT) ?: return AttachmentState.UNKNOWN
            val disposition = node.disposition?.lowercase(Locale.ROOT)
            val filename = node.dParams?.get("filename") ?: node.cParams?.get("name")
            val inlineResource = (disposition == "inline" || related) && !node.id.isNullOrBlank()
            if (disposition == "attachment" || (!filename.isNullOrBlank() && !inlineResource))
                return AttachmentState.PRESENT
            if (type == "multipart") {
                val children = node.bodies?.takeIf { it.isNotEmpty() } ?: return AttachmentState.UNKNOWN
                var unknown = false
                for (child in children) {
                    if (count >= 256) return AttachmentState.UNKNOWN
                    when (walk(child, related || subtype == "related", depth + 1)) {
                        AttachmentState.PRESENT -> return AttachmentState.PRESENT
                        AttachmentState.UNKNOWN -> unknown = true
                        AttachmentState.ABSENT -> Unit
                    }
                }
                return if (unknown) AttachmentState.UNKNOWN else AttachmentState.ABSENT
            }
            if (inlineResource || disposition == "inline") return AttachmentState.ABSENT
            if (type == "text" && subtype in setOf("plain", "html")) return AttachmentState.ABSENT
            // Unnamed non-body MIME parts without a disposition have no definitive attachment label.
            return AttachmentState.UNKNOWN
        }
        return walk(root, false, 0)
    }

    internal data class StructureObservation(val state: AttachmentState, val legacyIndicator: Boolean)

    /** Ask explicitly for only UID + BODYSTRUCTURE. Never call getContent(), getInputStream(),
     * IMAPFolder.search(), or issue a BODY[] request to classify attachments. */
    fun fetchStructures(protocol: IMAPProtocol, uids: Collection<Long>): Map<Long, StructureObservation> {
        require(uids.isNotEmpty() && uids.size <= STRUCTURE_BATCH &&
            uids.distinct().size == uids.size && uids.all { it in 1..UidPaging.MAX_UID })
        val args = Argument().apply {
            writeAtom(uids.sorted().joinToString(","))
            val fields = Argument().apply { writeAtom("UID"); writeAtom("BODYSTRUCTURE") }
            writeArgument(fields)
        }
        val responses: Array<Response?> = protocol.command("UID FETCH", args)
        try {
            val completion = responses.lastOrNull() ?: throw ProtocolException("Missing BODYSTRUCTURE completion")
            if (!completion.isTagged || !completion.isOK) {
                protocol.handleResult(completion)
                throw ProtocolException("BODYSTRUCTURE not confirmed")
            }
            return structureResponses(responses, uids.toSet())
        } finally { protocol.notifyResponseHandlers(responses) }
    }

    internal fun structureResponses(responses: Array<Response?>, expected: Set<Long>): Map<Long, StructureObservation> {
        val result = mutableMapOf<Long, StructureObservation>()
        val duplicate = mutableSetOf<Long>()
        for (response in responses) {
            val fetch = response as? FetchResponse ?: continue
            val uid = fetch.getItem(UID::class.java)?.uid ?: continue
            if (uid !in expected) continue
            val structure = fetch.getItem(BODYSTRUCTURE::class.java) ?: continue
            if (result.containsKey(uid)) duplicate += uid
            else result[uid] = StructureObservation(
                runCatching { classify(structure) }.getOrDefault(AttachmentState.UNKNOWN),
                structure.type.equals("multipart", true) && structure.subtype.equals("mixed", true)
            )
        }
        val unknown = StructureObservation(AttachmentState.UNKNOWN, false)
        return expected.associateWith { if (it in duplicate) unknown else result[it] ?: unknown }
    }

    /** Bound each native UID response by selected-message positions, not UID width. */
    fun window(count: Int, beforeUid: Long?, uidAt: (Int) -> Long): LongRange? {
        require(count >= 0 && (beforeUid == null || beforeUid in 1..UidPaging.MAX_UID))
        val end = beforeUid?.let { UidPaging.lastBefore(count, it, uidAt) } ?: count
        if (end == 0) return null
        val highest = uidAt(end).also { check(it in 1..UidPaging.MAX_UID && (beforeUid == null || it < beforeUid)) }
        val start = maxOf(1, end - WINDOW_MESSAGES + 1)
        val lower = if (start == 1) 1L else uidAt(start).also { check(it in 1..highest) }
        return lower..highest
    }

    fun nextBoundary(range: LongRange, hits: ServerSearch.Result): Long? {
        check(hits.newest.all { it in range })
        val next = if (hits.truncated) hits.newest.minOrNull()
            ?: error("Truncated search has no UID boundary") else range.first
        return next.takeIf { it > 1L }
    }
}
