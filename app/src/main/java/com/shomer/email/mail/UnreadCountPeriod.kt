package com.shomer.email.mail

import com.sun.mail.iap.Argument
import com.sun.mail.iap.ProtocolException
import com.sun.mail.iap.Response
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.protocol.IMAPProtocol
import com.sun.mail.imap.protocol.IMAPResponse
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** The selected number of calendar days includes today. IMAP SINCE compares
 * INTERNALDATE calendar dates, not the Date header. Offline values use the
 * cached received timestamp and are therefore explicitly labelled cached. */
internal object UnreadCountPeriod {
    val choices = listOf(0, 7, 30, 90, 180, 365)
    fun cutoff(days: Int, now: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault()): Long? {
        require(days in choices)
        if (days == 0) return null
        return Calendar.getInstance(zone).apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, 1 - days)
        }.timeInMillis
    }

    internal fun dateAtom(cutoff: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("dd-MMM-yyyy", Locale.US).apply { timeZone = zone }.format(Date(cutoff))

    private const val WINDOW = 2048
    private const val MAX_WINDOWS = 1024
    private const val MAX_SCAN_NANOS = 45_000_000_000L
    private val countResponse = Regex("""\*\s+ESEARCH(?:\s+\(TAG\s+"[^"]+"\))?\s+UID\s+COUNT\s+([0-9]+)\s*""", RegexOption.IGNORE_CASE)

    /** ESEARCH avoids materializing UIDs. Older servers use bounded native
     * UID SEARCH windows; no client-side search or message content fetch. */
    fun count(folder: IMAPFolder, cutoff: Long?, zone: TimeZone = TimeZone.getDefault()): Int {
        val date = cutoff?.let { dateAtom(it, zone) }
        val efficient = runCatching {
            folder.doCommand { protocol ->
                if (!protocol.hasCapability("ESEARCH")) null
                else command(protocol, date, null, counted = true)
            } as Int?
        }.getOrNull()
        if (efficient != null) return efficient
        var through = folder.uidNext.takeIf { it in 1..(UidPaging.MAX_UID + 1) }?.minus(1)
            ?: if (folder.messageCount == 0) 0L else folder.getUID(folder.getMessage(folder.messageCount))
        check(through in 0..UidPaging.MAX_UID)
        var count = 0
        val began = System.nanoTime()
        val generation = folder.uidValidity
        val originalNext = folder.uidNext
        var windows = 0
        while (through > 0) {
            // Fail closed rather than publish a silently truncated count on very
            // large or stalled mailboxes. Connection I/O also has its own timeout.
            check(++windows <= MAX_WINDOWS && System.nanoTime() - began < MAX_SCAN_NANOS) {
                "Unread count incomplete"
            }
            val end = UidPaging.lastBefore(folder.messageCount, through + 1) { folder.getUID(folder.getMessage(it)) }
            if (end == 0) break
            val start = maxOf(1, end - WINDOW + 1)
            val first = if (start == 1) 1L else folder.getUID(folder.getMessage(start))
            check(first in 1..through)
            val range = first..through
            val chunk = folder.doCommand { protocol -> command(protocol, date, range, counted = false) } as Int
            check(count <= Int.MAX_VALUE - chunk)
            count += chunk
            through = first - 1
        }
        check(folder.uidValidity == generation && folder.uidNext == originalNext) {
            "Mailbox changed during count"
        }
        return count
    }

    /** Null cutoff intentionally omits SINCE: a whole-INBOX native count. */
    internal fun criteria(cutoffDate: String?): List<String> =
        if (cutoffDate == null) listOf("UNSEEN") else listOf("UNSEEN", "SINCE", cutoffDate)

    private fun command(protocol: IMAPProtocol, date: String?, range: LongRange?, counted: Boolean): Int {
        val args = Argument().apply {
            if (counted) {
                writeAtom("RETURN")
                writeArgument(Argument().apply { writeAtom("COUNT") })
            }
            range?.let { writeAtom("UID"); writeAtom("${it.first}:${it.last}") }
            criteria(date).forEach { writeAtom(it) }
        }
        val responses: Array<Response?> = protocol.command("UID SEARCH", args)
        try { return collect(responses, range, counted) }
        finally { protocol.notifyResponseHandlers(responses) }
    }

    internal fun collect(responses: Array<Response?>, range: LongRange?, counted: Boolean): Int {
        if (responses.lastOrNull()?.let { it.isTagged && it.isOK } != true)
            throw ProtocolException("Unread count not verified")
        if (counted) {
            var count: Int? = null
            for (i in responses.indices) {
                val response = responses[i] as? IMAPResponse ?: continue
                if (!response.keyEquals("ESEARCH")) continue
                if (count != null) throw ProtocolException("Duplicate unread count")
                count = countResponse.matchEntire(response.toString())?.groupValues?.get(1)?.toIntOrNull()
                    ?: throw ProtocolException("Invalid unread count")
                responses[i] = null
            }
            return count ?: throw ProtocolException("Missing unread count")
        }
        require(range != null)
        val ids = HashSet<Long>()
        var found = false
        for (i in responses.indices) {
            val response = responses[i] as? IMAPResponse ?: continue
            if (!response.keyEquals("SEARCH")) continue
            responses[i] = null
            if (found) throw ProtocolException("Duplicate unread result")
            found = true
            while (true) {
                response.skipSpaces()
                if (response.peekByte() == 0.toByte()) break
                val uid = response.readLong()
                if (uid !in range || !ids.add(uid) || ids.size > WINDOW)
                    throw ProtocolException("Invalid unread UID")
            }
        }
        if (!found) throw ProtocolException("Missing unread result")
        return ids.size
    }
}
