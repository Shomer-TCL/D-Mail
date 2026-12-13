package com.shomer.email.mail

import com.sun.mail.iap.Response
import com.sun.mail.imap.protocol.FetchResponse
import com.sun.mail.imap.protocol.IMAPResponse
import org.junit.Assert.*
import org.junit.Test

class NoticeUidFlagsTest {
    private fun fetch(value: String) = FetchResponse(IMAPResponse(value))

    @Test fun exactFlagsDistinguishUnreadSeenDeletedAndUnsolicited() {
        val replies = arrayOf<Response?>(
            fetch("* 1 FETCH (UID 12 FLAGS ())"),
            fetch("* 2 FETCH (UID 18 FLAGS (\\Seen))"),
            fetch("* 3 FETCH (UID 19 FLAGS (\\Deleted))"),
            fetch("* 4 FETCH (FLAGS (\\Flagged))")
        )
        assertEquals(mapOf(12L to true, 18L to false, 19L to false),
            NoticeUidFlags.collectFlags(replies, 3))
    }

    @Test fun missingFlagsDuplicateUidAndOverlongMembershipCannotSucceed() {
        val uidOnly = fetch("* 1 FETCH (UID 12)")
        val first = fetch("* 1 FETCH (UID 12 FLAGS ())")
        val second = fetch("* 2 FETCH (UID 18 FLAGS ())")
        assertThrows(IllegalStateException::class.java) {
            NoticeUidFlags.collectFlags(arrayOf(uidOnly), 1)
        }
        assertThrows(IllegalStateException::class.java) {
            NoticeUidFlags.collectFlags(arrayOf(first, first), 2)
        }
        assertThrows(IllegalStateException::class.java) {
            NoticeUidFlags.collectFlags(arrayOf(first, second), 1)
        }
    }

    @Test fun previewIsSingleLineBoundedAndDoesNotSplitASurrogatePair() {
        assertEquals("Hello world!", NoticeUidFlags.previewText("Hello\r\n   world\u202e!", 24))
        assertEquals("ab", NoticeUidFlags.previewText("ab\ud83d\ude4b", 3))
        assertEquals("ab\ud83d\ude4b", NoticeUidFlags.previewText("ab\ud83d\ude4b", 4))
    }
}
