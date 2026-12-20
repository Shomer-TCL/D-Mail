package com.shomer.email.mail

import android.app.Application
import com.shomer.email.db.MailDb
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class OutboxDatabaseTest {
    private lateinit var db: MailDb

    @Before fun openFreshDatabase() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("dmail.db")
        db = MailDb(context)
    }

    @After fun closeDatabase() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase("dmail.db")
    }
    private fun sample() = MailDb.Pending(accountId = "account", to = "person@example.invalid",
        cc = "", subject = "fixture", body = "mail")

    @Test fun atomicHandoffAndUniqueComposerToken() {
        val original = sample()
        val draft = db.savePending("drafts", original)
        val expected = checkNotNull(db.pending("drafts", draft))
        db.updateDraftCopy(draft, "Drafts", ImapService.DraftCopy(3, 17))
        val result = db.enqueueOutbox(original.copy(id = draft), "composer-one", expected)
        assertEquals(draft, result.replaced?.id)
        assertNull(db.pending("drafts", draft))
        assertTrue(db.hasQueuedComposer("composer-one"))
        assertThrows(Exception::class.java) { db.enqueueOutbox(original, "composer-one") }
        assertEquals(1, db.pendingCount("outbox"))
    }

    @Test fun staleUiCannotModifyClaimedOrUncertainMail() {
        val id = db.enqueueOutbox(sample(), null).id
        assertTrue(db.compareOutbox(id, 0, OutboxState.claim(0)))
        assertFalse(db.removeOutbox(id, 0))
        assertNull(db.editOutbox(id))
        assertTrue(db.compareOutbox(id, OutboxState.claim(0), OutboxState.handoff(0)))
        assertTrue(db.compareOutbox(id, OutboxState.handoff(0), OutboxState.UNCERTAIN))
        assertFalse(db.compareOutbox(id, 0, 0))
        assertNull(db.editOutbox(id))
        assertEquals("mail", db.pending("outbox", id)?.body)
    }

    @Test fun anotherEditorCannotQueueOrDeleteEvenAnIdenticalDraftThatWasResaved() {
        val id = db.savePending("drafts", sample())
        val before = checkNotNull(db.pending("drafts", id))
        db.validateDraftForSend(before, before)
        db.savePending("drafts", before.copy(body = "another editor"))
        db.savePending("drafts", before)
        val latest = checkNotNull(db.pending("drafts", id))
        assertTrue(latest.updatedMillis > before.updatedMillis)
        assertThrows(MailDb.StaleDraft::class.java) {
            db.enqueueOutbox(before.copy(body = "old editor"), "stale-token", before)
        }
        assertEquals(latest, db.pending("drafts", id))
        assertEquals(0, db.pendingCount("outbox"))
        assertFalse(db.hasFinishedComposer("stale-token"))
    }

    @Test fun vanishedDraftRollsBackTheQueueAndComposerMarker() {
        assertThrows(Exception::class.java) { db.enqueueOutbox(sample().copy(id = 123), "failed") }
        assertEquals(0, db.pendingCount("outbox"))
        assertFalse(db.hasQueuedComposer("failed"))
    }
}
