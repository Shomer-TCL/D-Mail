package com.shomer.email.mail

import com.sun.mail.iap.ProtocolException
import com.sun.mail.iap.Response
import com.sun.mail.imap.protocol.IMAPProtocol
import com.sun.mail.imap.protocol.IMAPResponse
import com.sun.mail.imap.protocol.SearchSequence
import java.util.TreeSet
import javax.mail.search.SearchTerm

/** An explicit server-only UID SEARCH. IMAPFolder.search can retry rejected
 * BodyTerm searches on the client, which would read message content. */
internal object ServerSearch {
    data class Result(val newest: LongArray, val truncated: Boolean)

    fun run(protocol: IMAPProtocol, term: SearchTerm, cap: Int): Result =
        runScoped(protocol, term, null, cap)

    /** Bound the native command to one selected-mailbox UID interval. No client-side fallback. */
    fun runScoped(protocol: IMAPProtocol, term: SearchTerm?, range: LongRange?, cap: Int): Result {
        require(range == null || (!range.isEmpty() && range.first in 1..UidPaging.MAX_UID && range.last in range.first..UidPaging.MAX_UID))
        require(term != null || range != null)
        val ascii = term == null || SearchSequence.isAscii(term)
        val command = if (ascii || protocol.supportsUtf8()) "UID SEARCH" else "UID SEARCH CHARSET UTF-8"
        val charset = if (ascii) null else "UTF-8"
        val args = com.sun.mail.iap.Argument()
        if (range != null) {
            args.writeAtom("UID")
            args.writeAtom("${range.first}:${range.last}")
        }
        if (term != null) args.append(SearchSequence(protocol).generateSequence(term, charset))
        val responses: Array<Response?> = protocol.command(command, args)
        val completion = responses.lastOrNull() ?: throw ProtocolException("Missing IMAP search completion")
        // Dispatch EXISTS, EXPUNGE, BYE, etc. even when search fails. Never
        // take a cache hit or download content in response to server NO/BAD.
        try {
            if (!completion.isOK) {
                protocol.handleResult(completion)
                throw ProtocolException("IMAP search did not complete")
            }
            return collect(responses, cap, range)
        } finally {
            protocol.notifyResponseHandlers(responses)
        }
    }

    /** Server-only search for an exact owned UID scope; no client-side fallback. */
    fun scoped(protocol: IMAPProtocol, uidSet: String, flagKey: String, cap: Int): Result {
        require(uidSet.matches(Regex("[0-9,:]+")) && flagKey in setOf("SEEN", "UNSEEN", "FLAGGED", "UNFLAGGED"))
        val args = com.sun.mail.iap.Argument().apply {
            writeAtom("UID")
            writeAtom(uidSet)
            writeAtom(flagKey)
        }
        val responses: Array<Response?> = protocol.command("UID SEARCH", args)
        try { return collect(responses, cap) }
        finally { protocol.notifyResponseHandlers(responses) }
    }

    internal fun collect(responses: Array<Response?>, cap: Int, range: LongRange? = null): Result {
        require(cap in 1..UidPaging.MAX_SEARCH_HITS)
        val completion = responses.lastOrNull()
        if (completion?.isTagged != true || !completion.isOK) throw ProtocolException("IMAP search did not complete")
        val newest = TreeSet<Long>()
        var sawSearch = false
        var truncated = false
        for (i in responses.indices) {
            val answer = responses[i] as? IMAPResponse ?: continue
            if (!answer.keyEquals("SEARCH")) continue
            responses[i] = null
            sawSearch = true
            while (true) {
                answer.skipSpaces()
                if (answer.peekByte() == 0.toByte()) break
                val uid = answer.readLong()
                if (uid !in 1..UidPaging.MAX_UID || range != null && uid !in range)
                    throw ProtocolException("Invalid IMAP search UID")
                if (newest.add(uid) && newest.size > cap) {
                    newest.pollFirst()
                    truncated = true
                }
            }
        }
        if (!sawSearch) throw ProtocolException("Missing IMAP search results")
        return Result(newest.descendingSet().toLongArray(), truncated)
    }
}
