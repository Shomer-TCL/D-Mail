package com.shomer.email.mail

import com.sun.mail.iap.Argument
import com.sun.mail.imap.protocol.FLAGS
import com.sun.mail.imap.protocol.FetchResponse
import com.sun.mail.imap.protocol.IMAPProtocol
import com.sun.mail.imap.protocol.UID
import javax.mail.Flags

/** Server-only notification metadata. No client SEARCH fallback or message bodies. */
internal object NoticeUidFlags {
    fun fetch(protocol: IMAPProtocol, uidSet: String, limit: Int): Map<Long, Boolean> {
        val arguments = Argument().apply {
            writeAtom(uidSet)
            writeArgument(Argument().apply { writeAtom("UID"); writeAtom("FLAGS") })
        }
        val responses = protocol.command("UID FETCH", arguments)
        try {
            val completion = responses.lastOrNull() ?: error("Notification flags have no completion")
            protocol.handleResult(completion)
            check(completion.isTagged && completion.isOK) { "Notification flags did not finish successfully" }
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
                result[uid] = !flags.contains(Flags.Flag.SEEN) && !flags.contains(Flags.Flag.DELETED)
            }
            return result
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
