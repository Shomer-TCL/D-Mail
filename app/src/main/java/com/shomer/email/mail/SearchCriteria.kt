package com.shomer.email.mail

import javax.mail.internet.InternetAddress

/** A positive or negative criterion; ANY leaves the field unconstrained. */
enum class SearchChoice { ANY, YES, NO }

/** Unlike the historical multipart/mixed display hint, UNKNOWN is not absence. */
enum class AttachmentState(val stored: Int) {
    UNKNOWN(0), PRESENT(1), ABSENT(2);

    companion object {
        fun fromStorage(value: Int): AttachmentState = values().firstOrNull { it.stored == value } ?: UNKNOWN
    }
}

enum class SearchScope { CURRENT_FOLDER, SPECIFIC_FOLDER, ACCOUNT_FOLDERS, ALL_ACCOUNTS }

data class SearchOrigin(val accountId: String, val folder: String, val uidValidity: Long, val uid: Long)

/**
 * Nonempty fields combine with AND; [general] matches sender, recipients, subject OR body.
 * Time bounds are exact millis, inclusive lower and exclusive upper, on the received
 * timestamp (sent timestamp fallback), the same timestamp shown in the mail list.
 */
data class SearchCriteria(
    val general: String = "",
    val from: String = "",
    val toCc: String = "",
    val subject: String = "",
    val body: String = "",
    val read: SearchChoice = SearchChoice.ANY,
    val starred: SearchChoice = SearchChoice.ANY,
    val attachment: SearchChoice = SearchChoice.ANY,
    val fromMillis: Long? = null,
    val toExclusiveMillis: Long? = null
) {
    init {
        require(listOf(general, from, toCc, subject, body).all { it.length <= MailboxLimits.SEARCH_QUERY })
        require(fromMillis == null || toExclusiveMillis == null || fromMillis < toExclusiveMillis)
    }

    /** A typed address must not accidentally match another address or display name. */
    fun exactFromAddress(): String? {
        val typed = from.trim()
        if ('@' !in typed) return null
        return runCatching {
            val parsed = InternetAddress(typed, true)
            parsed.validate()
            parsed.address?.takeIf { it.equals(typed, ignoreCase = true) }
        }.getOrNull()
    }

    fun matchesFrom(name: String?, address: String?): Boolean {
        val term = from.trim()
        if (term.isEmpty()) return true
        if ('@' in term) return exactFromAddress()?.let {
            address?.trim()?.equals(it, ignoreCase = true)
        } == true
        return name.containsTerm(term) || address.containsTerm(term)
    }

    fun matchesDate(millis: Long): Boolean =
        if (fromMillis == null && toExclusiveMillis == null) true
        else millis != 0L && (fromMillis == null || millis >= fromMillis) &&
            (toExclusiveMillis == null || millis < toExclusiveMillis)

    /** Returns null when metadata does not establish the requested answer. */
    fun matchesAttachment(state: AttachmentState): Boolean? = when (attachment) {
        SearchChoice.ANY -> true
        SearchChoice.YES -> when (state) {
            AttachmentState.UNKNOWN -> null
            AttachmentState.PRESENT -> true
            AttachmentState.ABSENT -> false
        }
        SearchChoice.NO -> when (state) {
            AttachmentState.UNKNOWN -> null
            AttachmentState.PRESENT -> false
            AttachmentState.ABSENT -> true
        }
    }

    internal val hasBodySearch: Boolean get() = general.isNotBlank() || body.isNotBlank()

    /** Cached information can omit server text, recipients, attachments, dates or additional From addresses. */
    internal val mayNeedRemoteEvidence: Boolean get() =
        hasBodySearch || from.isNotBlank() || toCc.isNotBlank() || subject.isNotBlank() ||
            attachment != SearchChoice.ANY || fromMillis != null || toExclusiveMillis != null
}

internal fun String?.containsTerm(term: String): Boolean = this?.contains(term, ignoreCase = true) == true

internal fun SearchChoice.matches(value: Boolean): Boolean =
    this == SearchChoice.ANY || (this == SearchChoice.YES) == value

/** Parameterized SQLite prefilter. Unicode and HTML candidates are checked on bounded
 *  cached metadata/text after this query; no SQL is constructed from a typed term. */
internal data class SearchSql(val where: String, val args: List<String>)

internal fun SearchCriteria.cacheSql(): SearchSql {
    val clauses = mutableListOf<String>()
    val args = mutableListOf<String>()

    fun like(field: String, term: String): String {
        args.add("%" + term.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
        // SQLite LIKE only case-folds ASCII. Retain non-ASCII text for exact Unicode post-check.
        return "($field LIKE ? ESCAPE '\\' OR length(CAST(COALESCE($field,'') AS BLOB)) > length(COALESCE($field,'')))"
    }

    fun flag(field: String, choice: SearchChoice) {
        if (choice == SearchChoice.ANY) return
        clauses.add("$field=?")
        args.add(if (choice == SearchChoice.YES) "1" else "0")
    }

    fun bodyCandidate(term: String): String {
        val plain = like("bodyPlain", term)
        // Entity references and inline tags can split a matching phrase; HTML needs a text post-check.
        return "(bodyFetched<>0 AND ($plain OR bodyHtml IS NOT NULL))"
    }

    if (general.isNotBlank()) {
        val fields = listOf("fromName", "fromEmail", "subject", "originalToAddresses", "originalCcAddresses")
        clauses.add("(" + (fields.map { like(it, general) } + bodyCandidate(general)).joinToString(" OR ") + ")")
    }
    if (from.isNotBlank()) {
        if ('@' in from) {
            val exact = exactFromAddress()
            if (exact == null) clauses.add("0")
            else {
                clauses.add("(fromEmail=? COLLATE NOCASE OR length(CAST(fromEmail AS BLOB))>length(fromEmail))")
                args.add(exact)
            }
        } else clauses.add("(${like("fromName", from)} OR ${like("fromEmail", from)})")
    }
    if (toCc.isNotBlank()) clauses.add("(${like("originalToAddresses", toCc)} OR ${like("originalCcAddresses", toCc)})")
    if (subject.isNotBlank()) clauses.add(like("subject", subject))
    if (body.isNotBlank()) clauses.add(bodyCandidate(body))
    flag("seen", read)
    flag("flagged", starred)
    if (attachment != SearchChoice.ANY) {
        clauses.add("attachmentState=?")
        args.add(if (attachment == SearchChoice.YES) AttachmentState.PRESENT.stored.toString() else AttachmentState.ABSENT.stored.toString())
    }
    if (fromMillis != null || toExclusiveMillis != null) clauses.add("dateMillis<>0")
    fromMillis?.let { clauses.add("dateMillis>=?"); args.add(it.toString()) }
    toExclusiveMillis?.let { clauses.add("dateMillis<?"); args.add(it.toString()) }
    return SearchSql(if (clauses.isEmpty()) "1" else clauses.joinToString(" AND "), args)
}
