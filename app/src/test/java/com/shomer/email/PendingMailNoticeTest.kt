package com.shomer.email

import android.app.Notification
import android.app.NotificationManager
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.notify.MailCheckStatus
import com.shomer.email.notify.Notifier
import com.shomer.email.notify.PendingMailNotice
import com.shomer.email.security.AccountStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class PendingMailNoticeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val manager get() = ctx.getSystemService(NotificationManager::class.java)
    private val account = MailAccount("notice-" + java.util.UUID.randomUUID(), "Test", "test@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)
    private fun active() = manager.activeNotifications.firstOrNull { it.tag == account.id }?.notification

    private fun start() {
        AccountStore.save(ctx, account)
        Notifier.updatePolicy(ctx) { Settings.setNotifyMode(ctx, "all") }
    }

    private fun batch(validity: Long, through: Long, uids: List<Long>, more: Boolean = false) =
        ImapService.NotificationBatch(validity, through + 1, through, more, uids,
            uids.takeLast(5).associateWith { ImapService.NoticeHeader("Sender", "Message $it") })

    private fun accept(batch: ImapService.NotificationBatch, ticket: Notifier.Ticket = Notifier.begin(ctx, account.id)): Boolean {
        MailDb.get(ctx).observeMailbox(account.id, "INBOX", batch.uidValidity, batch.mailboxObservation)
        return Notifier.acceptBatch(ctx, account, ticket, batch) { true }
    }

    private fun notice() = checkNotNull(PendingMailNotice.decode(
        MailCheckStatus.state(ctx).getString("pendingNotice_${account.id}", null)))

    @Test fun twoBatchesShareOneExactSummaryAndAnOldDismissOnlyAcknowledgesItsPrefix() {
        start()
        assertTrue(accept(batch(10, 0, emptyList())))
        val initialTicket = Notifier.begin(ctx, account.id)
        assertTrue(accept(batch(10, 512, (1L..512L).toList(), true), initialTicket))
        val first = notice()
        val firstDismiss = shadowOf(checkNotNull(active()?.deleteIntent)).savedIntent.data
        assertEquals("512 new arrivals", active()?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(512, active()?.number)
        assertEquals(512, active()?.publicVersion?.number)
        assertTrue(accept(batch(10, 513, listOf(513))))
        assertFalse(accept(batch(10, 512, listOf(512)), initialTicket))
        assertEquals(513L, notice().count)
        assertEquals(513, active()?.number)
        assertEquals((509L..513L).toList(), notice().previews)
        val secondDismiss = shadowOf(checkNotNull(active()?.deleteIntent)).savedIntent.data
        assertNotEquals(firstDismiss, secondDismiss)
        Notifier.acknowledge(ctx, account.id, first.epoch, first.deliveredThrough)
        assertEquals(1L, notice().count)
        assertEquals("1 new arrival", active()?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(1, active()?.number)
        val latest = notice()
        Notifier.acknowledge(ctx, account.id, latest.epoch, latest.deliveredThrough)
        assertNull(active())
        assertTrue(accept(batch(10, 513, emptyList())))
        assertNull(active())
    }

    private fun cache(uid: Long, validity: Long) = MailDb.get(ctx).upsertEnvelope(account.id, "INBOX",
        ImapService.Envelope(uid = uid, fromName = "Sender", fromEmail = "sender@example.test", subject = "Mail $uid",
            dateMillis = uid, seen = false, flagged = false, hasAttachment = false, uidValidity = validity,
            mailboxObservation = uid + 1, replyToAddresses = "", originalToAddresses = "", originalCcAddresses = ""))

    @Test fun seeingTheInboxClearsTheNoticeKeepsMailUnreadAndLaterMailAlertsAgain() {
        start()
        assertTrue(accept(batch(15, 20, emptyList())))
        assertTrue(accept(batch(15, 22, listOf(21, 22))))
        assertNotNull(active())
        cache(22, 15)
        assertTrue(Notifier.inboxShown(ctx, account.id, 15L, 22L))
        assertNull(active())
        assertEquals(0L, notice().count)
        assertEquals(false, MailDb.get(ctx).message(account.id, "INBOX", 22, 15)?.seen)
        assertFalse(Notifier.inboxShown(ctx, account.id, 15L, 22L))
        assertTrue(accept(batch(15, 22, emptyList())))
        assertNull(active())
        assertTrue(accept(batch(15, 23, listOf(23))))
        assertEquals("1 new arrival", active()?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(0, checkNotNull(active()).flags and Notification.FLAG_ONLY_ALERT_ONCE)
    }

    @Test fun mailAlreadyShownInTheInboxIsNotAnnouncedByALaterCheck() {
        start()
        assertTrue(accept(batch(16, 30, emptyList())))
        cache(32, 16)
        assertFalse(Notifier.inboxShown(ctx, account.id, 16L, 32L))
        assertTrue(accept(batch(16, 33, listOf(31, 32, 33))))
        assertEquals(1L, notice().count)
        assertEquals(listOf(33L), notice().previews)
        // A rebuilt mailbox numbers its mail afresh; the old mark must not hide anything.
        assertTrue(accept(batch(17, 1, emptyList()).copy(mailboxObservation = 50)))
        assertTrue(accept(batch(17, 2, listOf(2)).copy(mailboxObservation = 51)))
        assertEquals(1L, notice().count)
    }

    @Test fun staleRenderedReceiptCannotClearNewArrivalAfterLeavingOrGenerationChange() {
        start()
        assertTrue(accept(batch(15, 20, emptyList())))
        assertTrue(accept(batch(15, 21, listOf(21))))
        cache(21, 15)
        // The screen submitted UID 21. A new check and cache commit occur before
        // its asynchronous receipt reaches the notification worker.
        assertTrue(accept(batch(15, 22, listOf(22))))
        cache(22, 15)
        assertTrue(Notifier.inboxShown(ctx, account.id, 15L, 21L))
        assertEquals(1L, notice().count)
        assertEquals(listOf(22L), notice().previews)
        assertNotNull(active())
        assertFalse(Notifier.inboxShown(ctx, account.id, 15L, 21L))
        assertEquals(1L, notice().count)
        assertTrue(accept(batch(16, 1, emptyList()).copy(mailboxObservation = 50)))
        assertTrue(accept(batch(16, 2, listOf(2)).copy(mailboxObservation = 51)))
        assertFalse(Notifier.inboxShown(ctx, account.id, 15L, 22L))
        assertEquals(listOf(2L), notice().previews)
        assertNotNull(active())
    }

    @Test fun mailboxResetAndOptOutInvalidateOldNoticeKeysWithoutReplayingMail() {
        start()
        assertTrue(accept(batch(20, 0, emptyList())))
        assertTrue(accept(batch(20, 1, listOf(1))))
        val old = notice()
        assertTrue(accept(batch(21, 10, emptyList())))
        assertNull(active())
        assertTrue(accept(batch(21, 11, listOf(11))))
        Notifier.acknowledge(ctx, account.id, old.epoch, old.deliveredThrough)
        assertEquals(1L, notice().count)
        assertNotNull(active())

        val inFlight = Notifier.begin(ctx, account.id)
        Notifier.updatePolicy(ctx) { Settings.setNotifyMode(ctx, "off") }
        assertNull(active())
        assertNull(Notifier.begin(ctx, account.id).cursor)
        Notifier.updatePolicy(ctx) { Settings.setNotifyMode(ctx, "all") }
        assertFalse(accept(batch(21, 12, listOf(12)), inFlight))
        assertTrue(accept(batch(21, 12, emptyList())))
        assertNull(active())
    }

    @Test fun turningOffHeaderPreviewsImmediatelyReplacesTheActiveNotification() {
        start()
        Notifier.updatePolicy(ctx) { Settings.setNotifyShowHeader(ctx, true) }
        assertTrue(accept(batch(30, 0, emptyList())))
        assertTrue(accept(batch(30, 7, (1L..7L).toList())))
        assertNotNull(active())
        assertTrue(active()?.extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.any {
            it.contains("Message 7")
        } == true)
        assertEquals(7, active()?.number)
        Notifier.updatePolicy(ctx) { Settings.setNotifyShowHeader(ctx, false) }
        assertNotNull(active())
        assertEquals(7, active()?.number)
        assertNull(active()?.extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES))
        assertEquals(7L, notice().count)
    }

    @Test fun failedDiskCommitDoesNotAdvanceInMemoryCursorOrDropArrivals() {
        start()
        assertTrue(accept(batch(75, 9, emptyList())))
        val before = Notifier.begin(ctx, account.id)
        val priorSuccess = MailCheckStatus.read(ctx, account.id).lastSuccess
        assertFalse(Notifier.acceptBatch(ctx, account, before, batch(75, 10, listOf(10)),
            persist = { editor -> editor.commit(); false }) { true })
        assertEquals(before.cursor, Notifier.begin(ctx, account.id).cursor)
        assertEquals(0L, notice().count)
        assertNull(active())
        assertEquals(priorSuccess, MailCheckStatus.read(ctx, account.id).lastSuccess)
        assertEquals(MailCheckStatus.Outcome.LOCAL, MailCheckStatus.read(ctx, account.id).outcome)
        assertTrue(accept(batch(75, 10, listOf(10))))
        assertEquals(1L, notice().count)
    }

    @Test fun countOnlyIsDefaultAndNeitherAccountNorHeadersLeak() {
        start()
        assertFalse(Settings.notifyShowHeader(ctx))
        assertTrue(accept(batch(30, 0, emptyList())))
        assertTrue(accept(batch(30, 7, (1L..7L).toList())))
        val extras = checkNotNull(active()).extras
        assertEquals("New mail", extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES))
        assertEquals("7 new arrivals", extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(7, active()?.number)
        assertEquals(7, active()?.publicVersion?.number)
    }

    @Test fun genuinelyNewArrivalsMayAlertButReconciledOrRepeatedBatchesStaySilent() {
        start()
        Notifier.updatePolicy(ctx) { Settings.setNotifyShowHeader(ctx, true) }
        assertTrue(accept(batch(31, 0, emptyList())))
        assertTrue(accept(batch(31, 1, listOf(1))))
        assertEquals(0, checkNotNull(active()).flags and Notification.FLAG_ONLY_ALERT_ONCE)
        val observedBeforeRead = Notifier.begin(ctx, account.id)
        Notifier.reconcileKnownMailboxChanges(ctx, account.id, 31, listOf(1))
        val redacted = checkNotNull(active())
        assertNull(redacted.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES))
        assertNotEquals(0, redacted.flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertTrue(accept(batch(31, 1, emptyList()).copy(headers =
            mapOf(1L to ImapService.NoticeHeader("Stale", "Stale"))), observedBeforeRead))
        assertNull(checkNotNull(active()).extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES))
        assertEquals(1L, notice().count)
        assertTrue(accept(batch(31, 2, listOf(2))))
        assertEquals(0, checkNotNull(active()).flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertEquals(2L, notice().count)
    }

    @Test fun liveServerReconciliationDropsMissingOrReadPreviewWithoutChangingArrivalCount() {
        start()
        Notifier.updatePolicy(ctx) { Settings.setNotifyShowHeader(ctx, true) }
        assertTrue(accept(batch(32, 0, emptyList())))
        assertTrue(accept(batch(32, 2, listOf(1, 2))))
        val checked = Notifier.begin(ctx, account.id)
        assertEquals(listOf(1L, 2L), checked.previewUids)
        assertTrue(accept(batch(32, 2, emptyList()).copy(headers =
            mapOf(2L to ImapService.NoticeHeader("Sender", "Still unread"))), checked))
        val lines = checkNotNull(active()).extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        assertEquals(listOf("Sender — Still unread"), lines?.map { it.toString() })
        assertEquals(2L, notice().count)
    }

    @Test fun persistedStateIsBoundedAndDeduplicatesABatchAndStaleAcknowledgements() {
        val initial = PendingMailNotice.empty(123)
        val added = initial.add((1L..300L).toList() + 300L)
        assertEquals(300L, added.count)
        assertEquals((296L..300L).toList(), added.previews)
        assertTrue(added.encode().length < 256)
        val restored = PendingMailNotice.decode(added.encode())
        assertEquals(added, restored)
        assertEquals(added, added.acknowledge("wrong epoch", 300))
        assertEquals(added, added.acknowledge(initial.epoch, 301))
        assertEquals(2L, added.acknowledge(initial.epoch, 298).count)
        assertEquals(listOf(299L, 300L), added.acknowledge(initial.epoch, 298).previews)
    }
}
