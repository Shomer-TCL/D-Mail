package com.shomer.email

import android.app.Application
import com.shomer.email.db.MailDb
import com.shomer.email.mail.DraftMirrorJournal
import com.shomer.email.mail.ImapService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class DraftMirrorJournalTest {
    @Test fun preparedAppendStaysUncertainAcrossWorkerReplacement() {
        val ctx = RuntimeEnvironment.getApplication()
        val entry = DraftMirrorJournal.Entry("first", "revision", "Drafts", DraftMirrorJournal.token(), 40)
        DraftMirrorJournal(ctx).put(1, entry)
        val previous = DraftMirrorJournal(ctx).get(1)!!
        assertEquals(entry, previous)
        assertThrows(ImapService.DraftCopyUnconfirmed::class.java) {
            DraftMirrorJournal.reconcile(previous, null)
        }
        assertEquals(ImapService.DraftCopy(19, 40),
            DraftMirrorJournal.reconcile(previous, ImapService.DraftCopy(19, 40)))
        assertThrows(ImapService.DraftCopyUnconfirmed::class.java) {
            DraftMirrorJournal.reconcile(previous, ImapService.DraftCopy(19, 41))
        }
        assertThrows(ImapService.DraftCopyUnconfirmed::class.java) {
            DraftMirrorJournal.reconcile(previous.copy(uid = 19), ImapService.DraftCopy(20, 40))
        }
        DraftMirrorJournal(ctx).clear(1)
        assertNull(DraftMirrorJournal(ctx).get(1))
    }

    @Test fun versionTracksMessageContentNotTheSaveClock() {
        val draft = MailDb.Pending(accountId = "one", to = "test@example.invalid", cc = "",
            subject = "note", body = "only stable draft content", files = emptyList())
        assertEquals(DraftMirrorJournal.version(draft), DraftMirrorJournal.version(draft.copy(updatedMillis = 100)))
        assertNotEquals(DraftMirrorJournal.version(draft), DraftMirrorJournal.version(draft.copy(body = "another edit")))
        assertNotEquals(DraftMirrorJournal.version(draft), DraftMirrorJournal.version(draft.copy(accountId = "two")))
        assertNotEquals(DraftMirrorJournal.token(), DraftMirrorJournal.token())
    }
}
