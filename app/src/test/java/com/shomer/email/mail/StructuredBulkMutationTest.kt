package com.shomer.email.mail

import com.shomer.email.mail.StructuredBulkMutation.Action
import com.shomer.email.mail.StructuredBulkMutation.Batch
import com.shomer.email.mail.StructuredBulkMutation.Stop
import org.junit.Assert.*
import org.junit.Test

class StructuredBulkMutationTest {
    private fun account(id: String) = MailAccount(id, id, "$id@example.test", "fixture",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)

    private val a = account("a")
    private val b = account("b")
    private val accounts = mapOf(a.id to a, b.id to b)

    private fun row(uid: Long, account: String = "a", folder: String = "INBOX", validity: Long = 7) =
        SearchOrigin(account, folder, validity, uid)

    private class Fake : StructuredBulkMutation.Transport {
        val admitted = ArrayList<Batch>()
        val commands = ArrayList<Pair<Batch, Action>>()
        val committed = ArrayList<Batch>()
        var onBusy: (Batch) -> Boolean = { false }
        var onValid: (Batch) -> Boolean = { true }
        var onMutation: (Batch, Action) -> Boolean = { _, _ -> true }
        var onCommit: (Batch) -> Boolean = { true }

        override fun busy(batch: Batch) = onBusy(batch)
        override fun valid(batch: Batch): Boolean {
            admitted.add(batch)
            return onValid(batch)
        }
        override fun mutate(batch: Batch, action: Action): Boolean {
            commands.add(batch to action)
            return onMutation(batch, action)
        }
        override fun commit(batch: Batch, action: Action): Boolean {
            committed.add(batch)
            return onCommit(batch)
        }
    }

    @Test fun exactAccountFolderGenerationAndUidGroupingIsBoundedAndDeduplicated() {
        val first = (1L..130L).map { row(it) }
        val other = listOf(row(1, "b"), row(1, folder = "Archive"), row(1, validity = 8))
        val plan = StructuredBulkMutation.plan(first + other + row(1), accounts, Action.STAR)
        assertEquals(133, plan.selected.size)
        assertEquals(listOf(64, 64, 2, 1, 1, 1), plan.batches.map { it.uids.size })
        assertEquals(listOf("a", "a", "a", "b", "a", "a"), plan.batches.map { it.account.id })
        assertEquals(listOf("INBOX", "INBOX", "INBOX", "INBOX", "Archive", "INBOX"), plan.batches.map { it.folder })
        assertEquals(listOf(7L, 7L, 7L, 7L, 7L, 8L), plan.batches.map { it.validity })
        assertEquals(plan.selected, plan.batches.flatMap { it.origins }.toSet())
        assertTrue(plan.batches.all { it.destination == null })
        val fake = Fake()
        val result = StructuredBulkMutation.run(plan, fake)
        assertTrue(result.complete)
        assertEquals(plan.selected, result.confirmed)
        assertEquals(plan.batches, fake.committed)
        assertTrue(fake.commands.all { it.second == Action.STAR })
    }

    @Test fun destinationsAreExplicitPerAccountAndMissingOrSameFolderAreSkipped() {
        val selected = listOf(row(1), row(2, folder = "Archive"), row(3, "b"), row(4, "b", "Trash"))
        val targets = mutableMapOf("a" to "Archive", "b" to "Trash")
        val snapshots = accounts.toMutableMap()
        val plan = StructuredBulkMutation.plan(selected, snapshots, Action.MOVE, targets)
        targets["a"] = "Other"
        snapshots["a"] = a.copy(imapHost = "replacement.example.test")
        assertEquals(setOf(row(2, folder = "Archive"), row(4, "b", "Trash")), plan.skipped)
        assertEquals(listOf("Archive", "Trash"), plan.batches.map { it.destination })
        assertEquals(listOf(a, b), plan.batches.map { it.account })
        val result = StructuredBulkMutation.run(plan, Fake())
        assertFalse(result.complete)
        assertEquals(setOf(row(1), row(3, "b")), result.confirmed)
        val missing = StructuredBulkMutation.plan(listOf(row(1), row(1, "b")), accounts,
            Action.TRASH, mapOf("a" to "Trash"))
        assertEquals(setOf(row(1, "b")), missing.skipped)
        val same = StructuredBulkMutation.plan(listOf(row(1)), accounts, Action.MOVE, mapOf("a" to "inbox"))
        assertEquals(setOf(row(1)), same.skipped)
        assertTrue(same.batches.isEmpty())
    }

    @Test fun malformedIdentitiesAndExplicitEmptyDestinationsCannotBeQueued() {
        assertThrows(IllegalArgumentException::class.java) {
            StructuredBulkMutation.plan(listOf(row(0)), accounts, Action.MARK_READ)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StructuredBulkMutation.plan(listOf(row(1, validity = 0)), accounts, Action.STAR)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StructuredBulkMutation.plan(listOf(row(1, "missing")), accounts, Action.MARK_READ)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StructuredBulkMutation.plan(listOf(row(1)), accounts, Action.TRASH, mapOf("a" to ""))
        }
    }

    @Test fun falseVerificationPreservesEarlierConfirmationAndDoesNotApplyOrRetryUncertainBatch() {
        val selected = (1L..140L).map { row(it) }
        val plan = StructuredBulkMutation.plan(selected, accounts, Action.MARK_READ)
        val fake = Fake().apply { onMutation = { batch, _ -> batch.uids.first() == 1L } }
        val progress = ArrayList<StructuredBulkMutation.Result>()
        val result = StructuredBulkMutation.run(plan, fake, onProgress = { progress.add(it) })
        assertEquals(Stop.UNCERTAIN, result.stop)
        assertEquals(selected.take(64).toSet(), result.confirmed)
        assertEquals(selected.drop(64).take(64).toSet(), result.uncertain)
        assertEquals(selected.drop(128).toSet(), result.remaining)
        assertEquals(2, fake.commands.size)
        assertEquals(1, fake.committed.size)
        assertEquals(1, progress.size)
        assertFalse(result.complete)
    }

    @Test fun ownerChangedOrBusyStopsBeforeAnyCommandAndRemoteGenerationRejectIsNotReplayed() {
        val plan = StructuredBulkMutation.plan(listOf(row(1)), accounts, Action.MARK_UNREAD)
        val changed = Fake().apply { onValid = { false } }
        val stale = StructuredBulkMutation.run(plan, changed)
        assertEquals(Stop.OWNER_CHANGED, stale.stop)
        assertEquals(plan.selected, stale.remaining)
        assertTrue(changed.commands.isEmpty())
        val busy = Fake().apply { onBusy = { true } }
        assertEquals(Stop.BUSY, StructuredBulkMutation.run(plan, busy).stop)
        assertTrue(busy.admitted.isEmpty())
        val remote = Fake().apply { onMutation = { _, _ -> throw ImapService.MailboxChanged() } }
        val rejected = StructuredBulkMutation.run(plan, remote)
        assertEquals(Stop.OWNER_CHANGED, rejected.stop)
        assertEquals(plan.selected, rejected.remaining)
        assertTrue(rejected.uncertain.isEmpty())
        assertTrue(remote.committed.isEmpty())
    }

    @Test fun interruptedMoveIsUncertainAndNoSafeRouteIsRejectedWithoutLocalDeletion() {
        val plan = StructuredBulkMutation.plan(listOf(row(1)), accounts, Action.TRASH, mapOf("a" to "Trash"))
        val interrupted = Fake().apply { onMutation = { _, _ ->
            throw LegacyMove.Interrupted(LegacyMove.State.CHECK_DESTINATION)
        } }
        val maybe = StructuredBulkMutation.run(plan, interrupted)
        assertEquals(Stop.UNCERTAIN, maybe.stop)
        assertEquals(plan.selected, maybe.uncertain)
        assertTrue(interrupted.committed.isEmpty())
        val blocked = Fake().apply { onMutation = { _, _ -> throw ImapService.SafeDeleteUnavailable() } }
        val noRoute = StructuredBulkMutation.run(plan, blocked)
        assertEquals(Stop.REJECTED, noRoute.stop)
        assertEquals(plan.selected, noRoute.remaining)
        assertTrue(blocked.committed.isEmpty())
    }

    @Test fun remoteConfirmationSurvivesLocalOwnerChangeButStopsAndReportsNeedsRefresh() {
        val plan = StructuredBulkMutation.plan((1L..70L).map { row(it) }, accounts, Action.UNSTAR)
        val fake = Fake().apply { onCommit = { false } }
        val result = StructuredBulkMutation.run(plan, fake)
        assertEquals(Stop.NEEDS_REFRESH, result.stop)
        assertEquals(64, result.confirmed.size)
        assertEquals(6, result.remaining.size)
        assertTrue(result.uncertain.isEmpty())
        assertFalse(result.complete)
        assertEquals(1, fake.commands.size)
    }

    @Test fun cancellationBetweenChunksStillReconcilesAlreadyConfirmedMutation() {
        val plan = StructuredBulkMutation.plan((1L..70L).map { row(it) }, accounts, Action.MARK_READ)
        var active = true
        val fake = Fake().apply { onMutation = { _, _ -> active = false; true } }
        val result = StructuredBulkMutation.run(plan, fake, shouldContinue = { active })
        assertEquals(Stop.CANCELLED, result.stop)
        assertEquals(64, result.confirmed.size)
        assertEquals(6, result.remaining.size)
        assertEquals(1, fake.committed.size)
        assertEquals(1, fake.commands.size)
    }
}
