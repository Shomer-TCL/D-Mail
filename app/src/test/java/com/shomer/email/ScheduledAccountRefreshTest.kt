package com.shomer.email

import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real engine/SQLite transport admission; fixture clock advances without sleeping
 * or resetting the screen timer. No credentials or IMAP operations leave the process. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class ScheduledAccountRefreshTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun account(id: String) = MailAccount(id, id, "$id@example.test", "unused",
        "127.0.0.1", 993, true, "127.0.0.1", 465, true)

    @Test fun allAccountsRefreshAtTheirOwnDeadlineWhileOneIsSlowAndRepeatedTicksDeduplicate() = runBlocking(Dispatchers.IO) {
        val accounts = listOf("scheduled-a", "scheduled-b", "scheduled-c").map(::account)
        accounts.forEach { AccountStore.save(ctx, it) }
        Settings.setUnreadCountDays(ctx, 0)
        val block = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fast = CountDownLatch(2)
        val counts = ConcurrentHashMap<String, Int>()
        AccountSyncUiFixture(ctx, unreadHandler = { a, _, _ ->
            val call = counts.merge(a.id, 1) { old, increment -> old + increment }!!
            if (block.get() && a.id == accounts.first().id) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
            } else if (block.get()) fast.countDown()
            ImapService.InboxUnreadTotal(call, 7L)
        }).use { fixture ->
            try {
                val engine = fixture.engine
                assertTrue(engine.scheduledAccounts(60_000L, wait = true))
                assertEquals(accounts.map { it.id }.toSet(), counts.keys)
                assertEquals(setOf(1), counts.values.toSet())
                assertEquals(setOf(1), engine.cachedAccounts()!!.rows.map { it.count }.toSet())
                fixture.wall.addAndGet(59_999)
                fixture.elapsed.addAndGet(59_999)
                engine.scheduledAccounts(60_000L, wait = true)
                assertEquals(setOf(1), counts.values.toSet())
                fixture.wall.incrementAndGet()
                fixture.elapsed.incrementAndGet()
                block.set(true)
                val sweep = async { engine.scheduledAccounts(60_000L, wait = true) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue("other accounts must finish while first is blocked", fast.await(5, TimeUnit.SECONDS))
                repeat(3) { engine.scheduledAccounts(60_000L) }
                assertEquals(setOf(2), counts.values.toSet())
                release.countDown()
                assertTrue(withTimeout(5_000L) { sweep.await() })
                assertEquals(setOf(2), engine.cachedAccounts()!!.rows.map { it.count }.toSet())
                engine.scheduledAccounts(60_000L, wait = true)
                assertEquals(setOf(2), counts.values.toSet())
            } finally { release.countDown() }
        }
    }

    @Test fun pendingExactSeenAllowsFreshMetadataWithoutCountClaimOrPollStormThenRepairsImmediately() = runBlocking(Dispatchers.IO) {
        val account = account("scheduled-pending")
        AccountStore.save(ctx, account)
        Settings.setUnreadCountDays(ctx, 0)
        val calls = AtomicInteger()
        val remoteSeen = AtomicBoolean(false)
        AccountSyncUiFixture(ctx, overviewHandler = { a, _, _, _ ->
            assertEquals(account.id, a.id)
            calls.incrementAndGet()
            val stamp = ImapService.observationBarrier()
            val envelope = ImapService.Envelope(1L, "Fixture", "fixture@example.test",
                "Pending flag", 1L, remoteSeen.get(), false, false, uidValidity = 7L,
                mailboxObservation = stamp)
            ImapService.InboxOverview(ImapService.InboxUnreadTotal(if (remoteSeen.get()) 0 else 1, 7L),
                ImapService.Page(listOf(envelope), 1, null, 7L, stamp, verifiedRange = 1L..1L))
        }).use { fixture ->
            val engine = fixture.engine
            val db = MailDb.get(ctx)
            assertTrue(engine.scheduledAccounts(60_000L, wait = true))
            assertEquals(1, calls.get())
            val route = checkNotNull(engine.prepareEntry(account.id)).mailboxRevision
            assertTrue(db.queueSeen(account.id, "INBOX", 7L, 1L, route, true, explicit = false))
            withTimeout(5_000L) {
                engine.accounts.filterNotNull().first { snapshot ->
                    snapshot.rows.single().summary.pendingSeenGeneration == 7L
                }
            }
            val pending = db.seenIntents().single { it.accountId == account.id }
            assertEquals(7L, pending.generation)
            remoteSeen.set(true)
            fixture.wall.addAndGet(60_000L); fixture.elapsed.addAndGet(60_000L)
            assertTrue(engine.scheduledAccounts(60_000L, wait = true))
            val observed = engine.cachedAccounts()!!.rows.single()
            val metadataTime = fixture.wall.get()
            assertEquals(metadataTime, observed.head!!.verifiedAtWallMillis)
            assertEquals(7L, observed.summary.pendingSeenGeneration ?: -1L)
            assertEquals(1, observed.summary.serverCount)
            assertEquals(0, observed.count)
            assertFalse(observed.fresh(metadataTime))
            assertTrue(observed.recentlyVerified(metadataTime))
            repeat(5) {
                fixture.wall.addAndGet(10_000L); fixture.elapsed.addAndGet(10_000L)
                assertTrue(engine.scheduledAccounts(60_000L, wait = true))
                // The account-list admission must not issue its own loop either.
                assertTrue(engine.requestCounts(engine.cachedAccounts()!!).isEmpty())
            }
            assertEquals("no redundant sockets while count is deferred", 2, calls.get())
            db.finishSeenIntent(pending, true)
            withTimeout(5_000L) {
                engine.accounts.filterNotNull().first { snapshot ->
                    snapshot.rows.single().summary.pendingSeenGeneration == null
                }
            }
            assertTrue("repair due before next interval when last exact intent clears",
                engine.scheduledAccounts(60_000L, wait = true))
            assertEquals(3, calls.get())
            val verified = engine.cachedAccounts()!!.rows.single()
            assertEquals(0, verified.summary.serverCount)
            assertNull(verified.summary.pendingSeenGeneration)
            assertTrue(verified.fresh(fixture.wall.get()))
        }
    }

}
