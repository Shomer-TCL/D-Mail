package com.shomer.email.ui

import org.junit.Assert.*
import org.junit.Test

class FolderChoiceCacheTest {
    private fun snapshot(vararg names: String, limited: Boolean = false) =
        FolderChoiceCache.bound(names.toList(), limited)

    @Test fun partialRefreshKeepsCompleteOfflineCacheAndOffersEarlierChoices() {
        val saved = snapshot("Archive", "INBOX")
        val result = FolderChoiceCache.refresh(saved, snapshot("Work", limited = true))
        assertEquals(snapshot("Work", "Archive", "INBOX", limited = true), result.choices)
        assertFalse(result.savedOnly)
        assertNull(result.replacement)
    }

    @Test fun onlyCompleteNonemptyRefreshCanReplaceACompleteSnapshot() {
        val saved = snapshot("Archive", "INBOX")
        val fresh = snapshot("INBOX", "Work")
        val result = FolderChoiceCache.refresh(saved, fresh)
        assertEquals(fresh, result.choices)
        assertEquals(fresh, result.replacement)
        assertFalse(result.savedOnly)
        assertNull(FolderChoiceCache.refresh(saved, snapshot()).replacement)
    }

    @Test fun initialPartialListRemainsLabeledPartialWhenSaved() {
        val fresh = snapshot("INBOX", limited = true)
        val result = FolderChoiceCache.refresh(null, fresh)
        assertEquals(fresh, result.replacement)
        assertEquals(fresh, result.choices)
        assertTrue(checkNotNull(FolderChoiceCache.refresh(result.replacement, null).choices).limited)
    }

    @Test fun subsequentPartialListsDoNotErasePreviouslySeenChoices() {
        val saved = snapshot("Archive", "INBOX", limited = true)
        val result = FolderChoiceCache.refresh(saved, snapshot("INBOX", "Work", limited = true))
        assertEquals(snapshot("Archive", "INBOX", "Work", limited = true), result.replacement)
        assertEquals(snapshot("INBOX", "Work", "Archive", limited = true), result.choices)
    }

    @Test fun failedOrEmptyRefreshReturnsSavedChoicesWithoutRewritingThem() {
        val saved = snapshot("Archive", limited = true)
        listOf(null, snapshot(), snapshot(limited = true)).forEach { response ->
            val result = FolderChoiceCache.refresh(saved, response)
            assertSame(saved, result.choices)
            assertTrue(result.savedOnly)
            assertNull(result.replacement)
        }
        assertNull(FolderChoiceCache.refresh(null, null).choices)
    }

    @Test fun completeServerListAndLongRealLabelRemainReachableOffline() {
        val longName = "Project/" + "a".repeat(300)
        val rows = (1..399).map { "folder-$it" } + longName
        val fresh = FolderChoiceCache.bound(rows, false)
        assertFalse(fresh.limited)
        assertEquals(400, fresh.names.size)
        assertTrue(longName in fresh.names)
        assertTrue("folder-129" in checkNotNull(FolderChoiceCache.refresh(fresh, null).choices).names)
        assertTrue("folder-399" in fresh.names)
    }

    @Test fun exactNamesAreNeverTruncatedOrCaseFoldedAndCapsAreVisible() {
        val invalid = "x".repeat(FolderChoiceCache.MAX_NAME_LENGTH + 1)
        val exact = snapshot("Archive", "archive", " Folder ", "Archive", invalid, " ")
        assertEquals(listOf("Archive", "archive", " Folder "), exact.names)
        assertTrue(exact.limited)
        val many = FolderChoiceCache.bound((0..FolderChoiceCache.MAX_NAMES).map { "folder-$it" }, false)
        assertEquals(FolderChoiceCache.MAX_NAMES, many.names.size)
        assertTrue(many.limited)
        assertFalse(snapshot("Archive", "Archive").limited)
    }
}
