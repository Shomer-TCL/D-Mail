package com.shomer.email.util

import com.shomer.email.db.MailDb
import org.junit.Assert.assertEquals
import org.junit.Test

class ThreadsTest {
    @Test fun repeatedSubjectsAndDistinctMessageIdsStaySeparate() {
        val newer = mail(3, subject = "Weekly Report")
        val alsoNew = mail(2, subject = "Re: Weekly Report")
        val original = mail(1, subject = "weekly report")
        assertGroups(listOf(newer, alsoNew, original), listOf(3L), listOf(2L), listOf(1L))
    }

    @Test fun explicitReplyLinksOverrideChangedSubjectsAndPreserveOrder() {
        val third = mail(3, subject = "Different", refs = "<1@test> <2@test>")
        val other = mail(4, subject = "Different")
        val second = mail(2, subject = "Changed", inReplyTo = "<1@test>")
        assertGroups(listOf(third, other, second, mail(1)), listOf(3L, 2L, 1L), listOf(4L))
    }

    @Test fun repliesToSameUncachedParentGroupButDifferentParentsDoNot() {
        val shared = "<parent-not-loaded@test>"
        assertGroups(
            listOf(mail(4, inReplyTo = shared), mail(3, refs = "<somebody-else@test>"),
                mail(2, refs = shared)), listOf(4L, 2L), listOf(3L)
        )
    }

    @Test fun boundedHeaderlessReplyFallbackNeedsUniqueParentAndMatchingAddresses() {
        val original = mail(1)
        val reply = mail(2, subject = "Re: Report", messageId = "")
        assertGroups(listOf(reply, original), listOf(2L, 1L))
        assertGroups(listOf(reply, original.copy(uid = 3L, messageId = "<3@test>"), original),
            listOf(2L), listOf(3L), listOf(1L))
        assertGroups(listOf(reply.copy(originalToAddresses = "different@test"), original),
            listOf(2L), listOf(1L))
        assertGroups(listOf(reply.copy(subject = "Fwd: Report"), original), listOf(2L), listOf(1L))
        assertGroups(listOf(reply.copy(dateMillis = 20L * 24 * 60 * 60 * 1000), original),
            listOf(2L), listOf(1L))
        assertGroups(listOf(reply.copy(inReplyTo = "missing-but-explicit"), original),
            listOf(2L), listOf(1L))
    }

    @Test fun sameHeadersDoNotCrossAccountFolderOrGeneration() {
        val original = mail(1)
        val reply = mail(2, inReplyTo = original.messageId)
        for (mismatch in listOf(reply.copy(accountId = "other"), reply.copy(folder = "Archive"),
            reply.copy(uidValidity = 9L))) {
            assertGroups(listOf(mismatch, original), listOf(2L), listOf(1L))
        }
    }

    private fun assertGroups(rows: List<MailDb.CachedMessage>, vararg uids: List<Long>) {
        assertEquals(uids.toList(), Threads.group(rows).map { group -> group.map { it.uid } })
    }

    private fun mail(uid: Long, subject: String = "Report", messageId: String = "<$uid@test>",
        inReplyTo: String = "", refs: String = "") = MailDb.CachedMessage(
        "account", "INBOX", uid, "Sender", "sender@test", subject, uid, false,
        false, false, null, null, 0, false, null, messageId, inReplyTo, refs,
        uidValidity = 7L, originalToAddresses = "user@test", originalCcAddresses = ""
    )
}
