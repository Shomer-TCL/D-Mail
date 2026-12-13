package com.shomer.email.mail

import com.sun.mail.iap.Argument
import com.sun.mail.iap.Response
import com.sun.mail.imap.protocol.BODY
import com.sun.mail.imap.protocol.FLAGS
import com.sun.mail.imap.protocol.FetchResponse
import com.sun.mail.imap.protocol.IMAPProtocol
import com.sun.mail.imap.protocol.UID
import javax.mail.Flags
import javax.mail.internet.InternetAddress
import javax.mail.internet.InternetHeaders
import javax.mail.internet.MimeUtility

/** Server-only notification metadata. No client SEARCH fallback or message bodies. */
internal object NoticeUidFlags {
    private const val MAX_HEADER_BYTES = 1024

    fun fetch(protocol: IMAPProtocol, uidSet: String, limit: Int): Map<Long, Boolean> =
        response(protocol, uidSet, "UID", "FLAGS") { collectFlags(it, limit) }

    internal fun collectFlags(responses: Array<Response?>, limit: Int): Map<Long, Boolean> {
        val result = LinkedHashMap<Long, Boolean>()
        for (response in responses) {
            val fetched = response as? FetchResponse ?: continue
            // Flag updates for other messages may arrive unsolicited, without a UID.
            val uid = fetched.getItem(UID::class.java)?.uid ?: continue
            val flags = fetched.getItem(FLAGS::class.java)
                ?: error("Notification UID is missing flags")
            check(uid in 1..UidPaging.MAX_UID && uid !in result && result.size < limit) {
                "Could not verify notification flag response"
            }
            result[uid] = unread(flags)
        }
        return result
    }

    fun fetchHeaders(protocol: IMAPProtocol, uids: List<Long>): Map<Long, ImapService.NoticeHeader> =
        response(protocol, uids.joinToString(","), "UID", "FLAGS",
            "BODY.PEEK[HEADER.FIELDS (FROM SUBJECT)]<0.$MAX_HEADER_BYTES>") { answers ->
            val latest = mutableMapOf<Long, ImapService.NoticeHeader>()
            val seen = mutableSetOf<Long>()
            for (answer in answers) {
                val fetched = answer as? FetchResponse ?: continue
                val uid = fetched.getItem(UID::class.java)?.uid ?: continue
                check(uid in uids && seen.add(uid))
                val flags = fetched.getItem(FLAGS::class.java) ?: continue
                val body = fetched.getItem(BODY::class.java) ?: continue
                if (unread(flags)) parseHeader(body)?.let { latest[uid] = it }
            }
            latest
        }

    private fun parseHeader(body: BODY): ImapService.NoticeHeader? {
        if (!body.section.trim().equals("HEADER.FIELDS (FROM SUBJECT)", true) || body.origin > 0) return null
        val bytes = body.byteArray ?: return null
        if (bytes.count !in 2..MAX_HEADER_BYTES) return null
        // Don't decode a partial Subject/From or folded continuation. The
        // server's selected header block ends with a blank CRLF line.
        val raw = bytes.newBytes
        if (raw.size < 4 || raw[raw.size - 4] != 13.toByte() || raw[raw.size - 3] != 10.toByte() ||
            raw[raw.size - 2] != 13.toByte() || raw[raw.size - 1] != 10.toByte()) return null
        val headers = InternetHeaders(raw.inputStream())
        val from = headers.getHeader("From")?.singleOrNull()?.let {
            runCatching { InternetAddress.parseHeader(MimeUtility.unfold(it), true).firstOrNull() }.getOrNull()
        }
        val subject = headers.getHeader("Subject")?.singleOrNull()?.let {
            runCatching { MimeUtility.decodeText(MimeUtility.unfold(it)) }.getOrDefault("")
        }
        return ImapService.NoticeHeader(previewText(from?.let { it.personal ?: it.address }, 160),
            previewText(subject, 240))
    }

    private fun unread(flags: Flags) = !flags.contains(Flags.Flag.SEEN) && !flags.contains(Flags.Flag.DELETED)

    private fun <T> response(
        protocol: IMAPProtocol, uidSet: String, vararg items: String, read: (Array<Response?>) -> T
    ): T {
        val arguments = Argument().apply {
            writeAtom(uidSet)
            writeArgument(Argument().apply { items.forEach { writeAtom(it) } })
        }
        val responses: Array<Response?> = protocol.command("UID FETCH", arguments)
        try {
            val completion = responses.lastOrNull() ?: error("Notification flags have no completion")
            protocol.handleResult(completion)
            check(completion.isTagged && completion.isOK) { "Notification flags did not finish successfully" }
            return read(responses)
        } finally {
            protocol.notifyResponseHandlers(responses)
        }
    }

    /** Keep short, readable, single-line display values. Never copy raw headers into a notice. */
    fun previewText(value: String?, limit: Int): String = buildString {
        val text = value.orEmpty()
        var i = 0
        while (i < text.length && length < limit) {
            val code = text.codePointAt(i)
            val width = Character.charCount(code)
            i += width
            when {
                Character.isWhitespace(code) || Character.isSpaceChar(code) ->
                    if (isNotEmpty() && last() != ' ') append(' ')
                Character.isISOControl(code) || Character.getType(code) == Character.FORMAT.toInt() ||
                    Character.getType(code) == Character.SURROGATE.toInt() -> Unit
                length + width <= limit -> appendCodePoint(code)
                else -> break
            }
        }
    }.trimEnd()
}
