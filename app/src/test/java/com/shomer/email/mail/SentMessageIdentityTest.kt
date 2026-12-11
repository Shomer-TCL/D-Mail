package com.shomer.email.mail

import com.shomer.email.mail.SentMessageIdentity.Candidate
import com.shomer.email.mail.SentMessageIdentity.Result
import org.junit.Assert.*
import org.junit.Test

class SentMessageIdentityTest {
    private val target = "<exact@fixture.test>"

    @Test fun onlyLiveExactHeaderCountsAsFiled() {
        assertEquals(Result.PRESENT, SentMessageIdentity.check(target, longArrayOf(5, 4), true,
            listOf(Candidate(5, listOf("  $target  "), false),
                Candidate(4, listOf("annotation $target"), false))))
        assertEquals(Result.ABSENT, SentMessageIdentity.check(target, longArrayOf(5), false,
            listOf(Candidate(5, listOf("annotation $target"), false))))
        assertEquals(Result.ABSENT, SentMessageIdentity.check(target, longArrayOf(5), false,
            listOf(Candidate(5, listOf("<Exact@fixture.test>"), false))))
    }

    @Test fun emptyVerifiedResultAllowsAppendButIncompleteResultDoesNot() {
        assertEquals(Result.ABSENT, SentMessageIdentity.check(target, longArrayOf(), false, emptyList()))
        assertEquals(Result.UNVERIFIED, SentMessageIdentity.check(target, longArrayOf(6), false, emptyList()))
        assertEquals(Result.UNVERIFIED, SentMessageIdentity.check(target, longArrayOf(6), true,
            listOf(Candidate(6, listOf("annotation $target"), false))))
    }

    @Test fun removedOrMalformedMatchesCannotRetireTheStagedCopy() {
        assertEquals(Result.UNVERIFIED, SentMessageIdentity.check(target, longArrayOf(5), false,
            listOf(Candidate(5, listOf(target), true))))
        assertEquals(Result.UNVERIFIED, SentMessageIdentity.check(target, longArrayOf(5), false,
            listOf(Candidate(5, listOf(target, "<second@fixture.test>"), false))))
        assertEquals(Result.UNVERIFIED, SentMessageIdentity.check(target, longArrayOf(5), false,
            listOf(Candidate(5, emptyList(), false))))
    }

    @Test fun rejectsMissingDuplicateOrMalformedLocalIdentity() {
        assertEquals(target, SentMessageIdentity.expected(arrayOf(" $target ")))
        assertNull(SentMessageIdentity.expected(null))
        assertNull(SentMessageIdentity.expected(arrayOf(target, target)))
        assertNull(SentMessageIdentity.expected(arrayOf("no-message-id")))
    }
}
