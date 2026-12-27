package com.shomer.email.db

import android.app.Application
import com.shomer.email.mail.AccountListRefreshGate
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class AccountInboxUnreadSnapshotTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    @Before fun blank() { ctx.deleteDatabase("dmail.db") }
    @After fun cleanup() {
        AccountListRefreshGate.process.configure(emptyList(), 0)
        ctx.deleteDatabase("dmail.db")
    }

    @Test fun anotherFolderReadCannotClaimTheOldExactInboxCountOnSharedFlagProviders() {
        val account = MailAccount("shared-flag-fixture", "Fixture", "fixture@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        val scope = AccountListRefreshGate.Scope(account, 0, null, "UTC", 50)
        val gate = AccountListRefreshGate.process
        MailDb(ctx).use { db ->
            val envelope = ImapService.Envelope(1, "Fixture", "sender@example.test", "Subject",
                1000, false, false, false, uidValidity = 7, mailboxObservation = ImapService.observationBarrier())
            db.upsertEnvelope(account.id, "INBOX", envelope)
            db.upsertEnvelope(account.id, "All Mail", envelope.copy(mailboxObservation = ImapService.observationBarrier()))
            val before = db.accountInboxUnreadSnapshot(account.id, null)
            gate.configure(listOf(scope), 100)
            val ticket = checkNotNull(gate.begin(scope, 100))
            gate.finish(ticket, AccountListRefreshGate.Result(617, before, true), 200)
            db.setSeen(account.id, "All Mail", 1, true, 7)
            // We cannot infer a cross-label relationship from equal UIDs.
            val after = db.accountInboxUnreadSnapshot(account.id, null)
            assertEquals(before, after)
            assertEquals(AccountListRefreshGate.Display(1, false), gate.display(scope, after, 201))
            assertNull(gate.begin(scope, 201))
        }
    }

    @Test fun confirmedReadInvalidatesRemoteDisplayButNotNetworkAdmission() {
        val account = MailAccount("throttle-fixture", "Fixture", "fixture@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        val scope = AccountListRefreshGate.Scope(account, 0, null, "UTC", 50)
        val gate = AccountListRefreshGate.process
        MailDb(ctx).use { db ->
            db.upsertEnvelope(account.id, "INBOX", ImapService.Envelope(1, "Fixture", "sender@example.test",
                "Subject", 1000, false, false, false, uidValidity = 7, mailboxObservation = ImapService.observationBarrier()))
            val before = db.accountInboxUnreadSnapshot(account.id, null)
            assertEquals(1, before.unread)
            gate.configure(listOf(scope), 100)
            val ticket = checkNotNull(gate.begin(scope, 100))
            gate.finish(ticket, AccountListRefreshGate.Result(617, before, true), 200)
            assertEquals(617, gate.display(scope, before, 201).unread)
            db.setSeen(account.id, "INBOX", 1, true, 7)
            val after = db.accountInboxUnreadSnapshot(account.id, null)
            assertEquals(0, after.unread)
            assertNotEquals(before.observation, after.observation)
            assertEquals(AccountListRefreshGate.Display(0, false), gate.display(scope, after, 202))
            assertNull(gate.begin(scope, 202))
        }
    }
}
