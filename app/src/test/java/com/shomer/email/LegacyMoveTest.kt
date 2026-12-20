package com.shomer.email

import android.content.Context
import com.shomer.email.mail.LegacyMove
import com.shomer.email.mail.LegacyMoveJournal
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LegacyMoveTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val expected = listOf(12L, 13L, 19L)

    @Before fun reset() {
        context.getSharedPreferences("imap_move_guards", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun journal(ids: Collection<Long> = expected, account: String = "first",
                        folder: String = "INBOX", validity: Long = 27L) =
        LegacyMoveJournal(context, account, folder, validity, ids)

    @Test fun copyUidMustAcknowledgeExactSourceAndDistinctDestination() {
        assertTrue(LegacyMove.copyUidMatches("A7 OK [COPYUID 42 12:13,19 109:111] copied", expected))
        assertTrue(LegacyMove.copyUidMatches("A7 OK [COPYUID 42 13:12,19 111:109] copied", expected))
        assertFalse(LegacyMove.copyUidMatches("A7 OK Copy completed", expected))
        assertFalse(LegacyMove.copyUidMatches("A7 OK [COPYUID 42 12:14 109:111] copied", expected))
        assertFalse(LegacyMove.copyUidMatches("A7 OK [COPYUID 42 12:13,19 109,109,110] copied", expected))
        assertFalse(LegacyMove.copyUidMatches("A7 OK [COPYUID 42 12:4294967295 109:111] copied", expected))
        assertFalse(LegacyMove.copyUidMatches("A7 OK [COPYUID 0 12:13,19 109:111] copied", expected))
        assertFalse(LegacyMove.copyUidMatches("A7 OK [COPYUID 42] copied", expected))
        assertFalse(LegacyMove.copyUidMatches("A7 NO [COPYUID 42 12:13,19 109:111] copied", expected))
    }

    @Test fun lossBeforeCopyAcknowledgmentBlocksRetryAndNeverDeletes() {
        var copies = 0
        val interruption = assertThrows(LegacyMove.Interrupted::class.java) {
            LegacyMove.run(journal(), copy = { copies++; throw java.io.IOException() },
                deleteExact = { fail("Unconfirmed copy must not delete") })
        }
        assertEquals(LegacyMove.State.CHECK_DESTINATION, interruption.state)
        val recreated = journal(listOf(13L), folder = "inbox")
        assertEquals(LegacyMove.State.CHECK_DESTINATION, recreated.existing())
        assertThrows(LegacyMove.Interrupted::class.java) {
            LegacyMove.run(recreated, copy = { copies++; LegacyMove.CopyAck.COMPLETE }, deleteExact = {})
        }
        assertEquals(1, copies)
        assertNull(journal(account = "second").existing())
        assertNull(journal(validity = 28L).existing())
        assertNull(journal(folder = "Archive").existing())
    }

    @Test fun incompleteCopyMappingNeverAttemptsDeletion() {
        assertThrows(LegacyMove.Interrupted::class.java) {
            LegacyMove.run(journal(), copy = { LegacyMove.CopyAck.UNCERTAIN },
                deleteExact = { fail("Incomplete acknowledgement must not delete") })
        }
        assertEquals(LegacyMove.State.CHECK_DESTINATION, journal().existing())
    }

    @Test fun confirmedCopyThenDeleteFailureStaysBlockedForSubset() {
        val interrupted = assertThrows(LegacyMove.Interrupted::class.java) {
            LegacyMove.run(journal(), copy = { LegacyMove.CopyAck.COMPLETE },
                deleteExact = { throw java.io.IOException() })
        }
        assertEquals(LegacyMove.State.COPY_CONFIRMED, interrupted.state)
        val subset = journal(listOf(13L))
        assertEquals(LegacyMove.State.COPY_CONFIRMED, subset.existing())
        assertThrows(LegacyMove.Interrupted::class.java) {
            LegacyMove.run(subset, copy = { fail("No re-copy"); LegacyMove.CopyAck.COMPLETE }, deleteExact = {})
        }
        subset.finish() // after an explicit exact removal
        assertNull(subset.existing())
        assertEquals(LegacyMove.State.COPY_CONFIRMED, journal().existing())
    }

    @Test fun definitiveRejectionDoesNotDeleteOrLeaveRecoveryGuard() {
        assertThrows(LegacyMove.Rejected::class.java) {
            LegacyMove.run(journal(), copy = { LegacyMove.CopyAck.REJECTED }, deleteExact = { fail("No delete") })
        }
        assertNull(journal().existing())
    }

    @Test fun completedOperationClearsMarkerAndOnlyDeletesAfterCopyIsRecorded() {
        var deleted = false
        LegacyMove.run(journal(), copy = {
            assertEquals(LegacyMove.State.CHECK_DESTINATION, journal().existing())
            LegacyMove.CopyAck.COMPLETE
        }, deleteExact = {
            assertEquals(LegacyMove.State.COPY_CONFIRMED, journal().existing())
            deleted = true
        })
        assertTrue(deleted)
        assertNull(journal().existing())
    }

    @Test fun removingAccountClearsOnlyItsGuardsAndCannotRace() {
        journal().reserve()
        journal(account = "second").reserve()
        var removed = false
        journal().exclusive {
            assertThrows(IllegalStateException::class.java) {
                LegacyMoveJournal.removeAccount(context, "first") { removed = true }
            }
            assertFalse(removed)
        }
        LegacyMoveJournal.removeAccount(context, "first") { removed = true }
        assertTrue(removed)
        assertNull(journal().existing())
        assertEquals(LegacyMove.State.CHECK_DESTINATION, journal(account = "second").existing())
    }

    @Test fun overlappingOperationsCannotRaceWithinApp() {
        journal().exclusive {
            val interrupted = assertThrows(LegacyMove.Interrupted::class.java) { journal(listOf(12L)).exclusive {} }
            assertEquals(LegacyMove.State.BUSY, interrupted.state)
            assertTrue(journal(account = "second").exclusive { true })
            assertTrue(journal(listOf(310L)).exclusive { true })
        }
        assertTrue(journal().exclusive { true })
    }
}
