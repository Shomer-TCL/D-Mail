package com.shomer.email.mail

import com.sun.mail.iap.ProtocolException
import com.sun.mail.iap.Response
import com.sun.mail.imap.protocol.IMAPResponse
import org.junit.Assert.*
import org.junit.Test

class ServerSearchTest {
    @Test fun unsortedUnsignedUidsAreDeduplicatedAndCappedNewestFirst() {
        val reply = responses("* SEARCH 2 4294967294 8 4294967295 8", "A1 OK search done")
        val got = ServerSearch.collect(reply, 2)
        assertArrayEquals(longArrayOf(4294967295, 4294967294), got.newest)
        assertTrue(got.truncated)
        assertNull(reply[0])
    }

    @Test fun emptySearchIsNotTheSameAsMissingResults() {
        val got = ServerSearch.collect(responses("* SEARCH", "A1 OK search done"), 5)
        assertArrayEquals(longArrayOf(), got.newest)
        assertFalse(got.truncated)
        assertThrows(ProtocolException::class.java) {
            ServerSearch.collect(responses("* 4 EXISTS", "A1 OK search done"), 5)
        }
    }

    @Test fun rejectedOrMalformedResponsesAreNotResultPages() {
        for (r in arrayOf(
            responses("* SEARCH 1 2", "A1 NO not supported"),
            responses("A1 BAD unsupported command"),
            responses("* SEARCH -1", "A1 OK search done"),
            responses("* SEARCH 4294967296", "A1 OK search done")
        )) assertThrows(ProtocolException::class.java) { ServerSearch.collect(r, 5) }
    }

    private fun responses(vararg values: String): Array<Response?> =
        Array(values.size) { IMAPResponse(values[it]) }
}
