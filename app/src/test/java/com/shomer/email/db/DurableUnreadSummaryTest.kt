package com.shomer.email.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.shomer.email.mail.ImapService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class DurableUnreadSummaryTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val id = "fixture"
    private val scope = UnreadSummaryScope(id, 0, null, "UTC", "config-1", "route-1")
    private fun headScope(size: Int = 2) = MetadataHeadScope(id, "config-1", "route-1", "INBOX", size)

    @Before fun blank() { ctx.deleteDatabase("dmail.db") }
    @After fun cleanup() { ctx.deleteDatabase("dmail.db") }

    /** Exercise real SQLite worker-only entry points, not a mocked cache. */
    private fun worker(block: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try { executor.submit(Callable { block() }).get() } finally { executor.shutdownNow() }
    }

    private fun env(uid: Long, validity: Long = 7, stamp: Long = ImapService.observationBarrier(),
                    seen: Boolean = false, date: Long = 1_000L) =
        ImapService.Envelope(uid, "Fixture", "sender@example.test", "Subject $uid", date, seen, false, false,
            uidValidity = validity, mailboxObservation = stamp)
    private fun seed(db: MailDb, amount: Int, folder: String = "INBOX", validity: Long = 7) {
        val stamp = ImapService.observationBarrier()
        assertTrue(db.cachePage(id, folder, ImapService.Page(
            (1..amount).map { env(it.toLong(), validity, stamp) }, amount, null, validity, stamp)))
    }
    private fun count(db: MailDb, desired: Int, s: UnreadSummaryScope = scope, at: Long = 10_000L, validity: Long? = 7L) {
        assertTrue(db.commitUnreadSummary(checkNotNull(db.beginUnreadSummary(s)), desired, at, validity))
    }

    @Test fun notificationSeenBatchHonorsExactGenerationAndExplicitUnread() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 3)
            assertTrue(db.queueSeen(id, "INBOX", 7, 1, "route-1", true, false))
            assertTrue(db.queueSeen(id, "INBOX", 7, 2, "route-1", true, false))
            assertTrue(db.queueSeen(id, "INBOX", 7, 2, "route-1", false, true))
            assertEquals(setOf(1L), db.notificationLocallySeenUids(id, 7, (1L..805L).toList()))
            assertEquals(emptySet<Long>(), db.notificationLocallySeenUids(id, 8, listOf(1L)))
            assertEquals(emptySet<Long>(), db.notificationLocallySeenUids("other", 7, listOf(1L)))
            assertEquals(emptySet<Long>(), db.notificationLocallySeenUids(id, 7, emptyList()))
        }
    }

    @Test fun optimisticReadImmediatelyAdjustsVerifiedTotalAndSurvivesRestartAndStalePage() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 3)
            count(db, 617)
            val oldTicket = checkNotNull(db.beginUnreadSummary(scope))
            val staleStamp = ImapService.observationBarrier()
            assertTrue(db.queueSeen(id, "INBOX", 7, 1, "route-1", seen = true, explicit = false))
            assertTrue(db.message(id, "INBOX", 1, 7)!!.seen)
            assertEquals(616, db.readUnreadSummary(scope).displayCount)
            assertEquals(617, db.readUnreadSummary(scope).serverCount)
            assertEquals(2, db.unreadCount(id))
            assertFalse(db.commitUnreadSummary(oldTicket, 617, 10_001, 7))
            assertFalse(db.cachePage(id, "INBOX", ImapService.Page(listOf(env(1, stamp = staleStamp)), 3, null, 7, staleStamp)))
            // A snapshot started AFTER the local write still cannot undo an unsynced flag.
            seed(db, 3)
            assertTrue(db.message(id, "INBOX", 1, 7)!!.seen)
            assertFalse(db.commitUnreadSummary(checkNotNull(db.beginUnreadSummary(scope)), 617, 10_002, 7))
            assertEquals(616, db.readUnreadSummary(scope).displayCount)
        }
        MailDb(ctx).use { db ->
            val work = db.seenIntents().single()
            assertTrue(db.ownsSeenIntent(work))
            assertTrue(work.seen)
            assertEquals(616, db.readUnreadSummary(scope).displayCount)
            val inFlight = checkNotNull(db.beginUnreadSummary(scope))
            db.finishSeenIntent(work, true)
            assertTrue(db.seenIntents().isEmpty())
            assertEquals(616, db.readUnreadSummary(scope).displayCount)
            assertFalse(db.commitUnreadSummary(inFlight, 617, 10_003, 7))
            count(db, 616)
            assertEquals(616, db.readUnreadSummary(scope).displayCount)
            assertEquals(0L, db.readUnreadSummary(scope).localDelta)
        }
    }

    @Test fun intentionalUnreadSupersedesInFlightReadWithoutSubtractingTwice() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 1)
            count(db, 1)
            assertTrue(db.queueSeen(id, "INBOX", 7, 1, "route-1", true, false))
            val read = db.seenIntents().single()
            assertEquals(0, db.readUnreadSummary(scope).displayCount)
            assertTrue(db.queueSeen(id, "INBOX", 7, 1, "route-1", true, false))
            assertEquals(read, db.seenIntents().single())
            assertTrue(db.queueSeen(id, "INBOX", 7, 1, "route-1", false, true))
            val unread = db.seenIntents().single()
            assertFalse(unread.seen)
            assertNotEquals(read.token, unread.token)
            db.finishSeenIntent(read, true)
            assertEquals(unread, db.seenIntents().single())
            assertEquals(1, db.readUnreadSummary(scope).displayCount)
            assertTrue(db.queueSeen(id, "INBOX", 7, 1, "route-1", true, false))
            assertEquals(unread, db.seenIntents().single())
            assertFalse(db.message(id, "INBOX", 1, 7)!!.seen)
            assertTrue(db.observeMailbox(id, "INBOX", 8, ImapService.observationBarrier()))
            assertTrue(db.seenIntents().isEmpty())
            assertFalse(db.queueSeen(id, "INBOX", 7, 1, "route-1", true, true))
            assertFalse(db.ownsSeenIntent(unread))
        }
    }

    @Test fun typedReadCommitReportsActualFlagWhenExplicitUnreadOwnsIt() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 1)
            count(db, 10)
            assertEquals(MailDb.SeenAdmission(true, true),
                db.queueSeenResult(id, "INBOX", 7, 1, "route-1", true, false))
            assertEquals(9, db.readUnreadSummary(scope).displayCount)
            assertEquals(MailDb.SeenAdmission(false, true),
                db.queueSeenResult(id, "INBOX", 7, 1, "route-1", false, true))
            val pending = db.seenIntents().single()
            assertEquals(MailDb.SeenAdmission(false, false),
                db.queueSeenResult(id, "INBOX", 7, 1, "route-1", true, false))
            assertEquals(pending, db.seenIntents().single())
            assertEquals(10, db.readUnreadSummary(scope).displayCount)
            assertNull(db.queueSeenResult(id, "INBOX", 8, 1, "route-1", true, true))
            assertNull(db.queueSeenResult(id, "INBOX", 7, 1, "stale-route", true, true))
        }
    }

    @Test fun aRecentlyReadOldBodySurvivesPrefetchEvictionAndHelperRestart() = worker {
        val cap = MailDb.MAX_CACHE_BODIES
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, cap + 1)
            for (uid in 1L..cap.toLong())
                assertTrue(db.saveBody(id, "INBOX", uid, "Synthetic body $uid", null, 0, "[]", 7))
            assertFalse(db.touchReaderBody(id, "INBOX", 8, 1, "route-1"))
            assertFalse(db.touchReaderBody(id, "INBOX", 7, 1, "stale-route"))
            assertTrue(db.touchReaderBody(id, "INBOX", 7, 1, "route-1"))
            assertTrue(db.touchReaderBody(id, "INBOX", 7, 1, "route-1"))
        }
        MailDb(ctx).use { db ->
            assertTrue(db.saveBody(id, "INBOX", cap + 1L, "New prefetched body", null, 0, "[]", 7))
            assertEquals("Synthetic body 1", db.message(id, "INBOX", 1, 7)?.bodyPlain)
            assertFalse(db.message(id, "INBOX", 2, 7)!!.bodyFetched)
            assertEquals(cap, (1L..cap + 1L).count { db.message(id, "INBOX", it, 7)?.bodyFetched == true })
            assertEquals(cap + 1, db.listRows(id, "INBOX").size)
            // Merely looking at a reader body did not mark it seen.
            assertFalse(db.message(id, "INBOX", 1, 7)!!.seen)
        }
    }

    @Test fun periodFolderAndRouteIsolationForQueuedRead() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 1)
            seed(db, 1, "Archive")
            count(db, 80)
            val recent = scope.copy(days = 7, cutoffMillis = 2_000)
            count(db, 20, recent)
            assertTrue(db.queueSeen(id, "Archive", 7, 1, "route-1", true, false))
            assertEquals(0, db.unreadCount(id, "Archive"))
            assertEquals(80, db.readUnreadSummary(scope).displayCount)
            assertTrue(db.queueSeen(id, "INBOX", 7, 1, "route-1", true, false))
            assertEquals(79, db.readUnreadSummary(scope).displayCount)
            assertEquals(20, db.readUnreadSummary(recent).displayCount)
            assertTrue(db.ensureMailboxCacheScope(id, "route-2"))
            assertTrue(db.seenIntents().isEmpty())
            assertNull(db.readUnreadSummary(scope.copy(mailboxRevision = "route-2")).displayCount)
        }
    }

    @Test fun wholeInboxCountSurvivesPartialCacheDirtyAndRestart() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 12)
            count(db, 617)
            val before = db.readUnreadSummary(scope)
            assertEquals(617, before.serverCount)
            assertEquals(12, before.localCachedCount)
            assertFalse(before.dirty)
            assertTrue(before.fresh(10_001, 60_000))
            db.setSeen(id, "INBOX", 1, true, 7)
            val dirty = db.readUnreadSummary(scope)
            assertEquals("Never substitute partial cached unread", 617, dirty.serverCount)
            assertEquals(11, dirty.localCachedCount)
            assertTrue(dirty.dirty)
            assertFalse(dirty.fresh(10_002, 60_000))
        }
        MailDb(ctx).use { db ->
            val persisted = db.readUnreadSummary(scope)
            assertEquals(617, persisted.serverCount)
            assertEquals(11, persisted.localCachedCount)
            assertEquals(10_000L, persisted.verifiedAtWallMillis)
            assertTrue(persisted.dirty)
            assertFalse(persisted.fresh(9_999, 60_000))
        }
    }

    @Test fun exactPeriodCutoffZoneAndConfigNeverBorrowWrongTotal() = worker {
        MailDb(ctx).use { db ->
            assertNull(db.readUnreadSummary(scope).localCachedCount)
            assertNull(db.beginUnreadSummary(scope))
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 3)
            count(db, 617)
            val recent = scope.copy(days = 7, cutoffMillis = 2_000)
            assertNull(db.readUnreadSummary(recent).serverCount)
            assertEquals(0, db.readUnreadSummary(recent).localCachedCount)
            count(db, 44, recent)
            assertEquals(44, db.readUnreadSummary(recent).serverCount)
            assertEquals(617, db.readUnreadSummary(scope).serverCount)
            assertNull(db.readUnreadSummary(recent.copy(cutoffMillis = 3_000)).serverCount)
            assertNull(db.readUnreadSummary(recent.copy(zoneId = "America/New_York")).serverCount)
            val edited = scope.copy(configurationRevision = "config-2")
            assertNull(db.readUnreadSummary(edited).serverCount)
            assertEquals("Same mailbox/password edit keeps local cache", 3, db.readUnreadSummary(edited).localCachedCount)
            count(db, 55, edited)
            assertNull(db.readUnreadSummary(scope).serverCount)
            assertEquals(55, db.readUnreadSummary(edited).serverCount)
        }
    }

    @Test fun oldCountTicketCannotOverwriteDirtyGenerationOrLaterRequest() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 4)
            count(db, 617)
            val late = checkNotNull(db.beginUnreadSummary(scope))
            db.markUnreadSummaryDirty(id)
            assertFalse(db.commitUnreadSummary(late, 2, 11_000, 7))
            assertEquals(617, db.readUnreadSummary(scope).serverCount)
            val older = checkNotNull(db.beginUnreadSummary(scope))
            val newer = checkNotNull(db.beginUnreadSummary(scope))
            assertFalse(db.commitUnreadSummary(older, 1, 11_001, 7))
            assertTrue(db.commitUnreadSummary(newer, 610, 11_002, 7))
            assertFalse(db.commitUnreadSummary(newer, 1, 11_003, 7))
            val generationTicket = checkNotNull(db.beginUnreadSummary(scope))
            assertTrue(db.observeMailbox(id, "INBOX", 8, ImapService.observationBarrier()))
            assertFalse(db.commitUnreadSummary(generationTicket, 1, 11_004, 7))
            assertEquals(610, db.readUnreadSummary(scope).serverCount)
            assertTrue(db.readUnreadSummary(scope).dirty)
            count(db, 500, validity = 8)
            db.setSeen(id, "All Mail", 999, true, 9) // uncached cross-label confirmed mutation
            assertEquals(500, db.readUnreadSummary(scope).serverCount)
            assertTrue(db.readUnreadSummary(scope).dirty)
        }
    }

    @Test fun countOnlyGenerationChangeRetiresPreviousCachedBodiesAndFencesOldMetadata() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            seed(db, 2)
            db.saveBody(id, "INBOX", 1, "old generation", null, 0, "[]", 7)
            count(db, 617)
            db.setFlagged(id, "INBOX", 1, true, 7)
            assertFalse("Star changes do not change unread count", db.readUnreadSummary(scope).dirty)
            val lateStamp = ImapService.observationBarrier()
            val late = ImapService.Page(listOf(env(1, 7, lateStamp)), 1, null, 7, lateStamp)
            count(db, 23, validity = 8)
            assertEquals(8L, db.mailboxUidValidity(id, "INBOX"))
            assertNull(db.message(id, "INBOX", 1, 7))
            assertFalse(db.cachePage(id, "INBOX", late))
            assertEquals(23, db.readUnreadSummary(scope).serverCount)
            assertEquals(0, db.readUnreadSummary(scope).localCachedCount)
            assertFalse(db.readUnreadSummary(scope).dirty)
        }
    }

    @Test fun routeSwitchSameUidValidityCannotExposeOrResurrectOldCache() = worker {
        MailDb(ctx).use { db ->
            seed(db, 2) // initial binding after upgrade preserves this legacy cache
            db.saveBody(id, "INBOX", 1, "old mailbox body", null, 0, "[]", 7)
            val draft = db.savePending("drafts", MailDb.Pending(accountId = id, to = "", cc = "", subject = "", body = "keep draft"))
            val outbox = db.savePending("outbox", MailDb.Pending(accountId = id, to = "x@example.test", cc = "", subject = "", body = "keep queue"))
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            assertEquals(2, db.readUnreadSummary(scope).localCachedCount)
            count(db, 617)
            val stale = checkNotNull(db.beginUnreadSummary(scope))
            val stamp = ImapService.observationBarrier()
            val delayed = ImapService.Page(listOf(env(1, 7, stamp)), 1, null, 7, stamp)
            val changed = scope.copy(configurationRevision = "config-2", mailboxRevision = "route-2")
            assertNull(db.readUnreadSummary(changed).localCachedCount)
            assertTrue(db.ensureMailboxCacheScope(id, "route-2"))
            assertNull(db.readUnreadSummary(scope).serverCount)
            assertNull(db.readUnreadSummary(changed).serverCount)
            assertNull(db.readUnreadSummary(changed).localCachedCount)
            assertNull(db.message(id, "INBOX", 1, 7))
            assertFalse(db.commitUnreadSummary(stale, 1, 12_000, 7))
            assertFalse("Old route must not refill coincident UIDVALIDITY", db.cachePage(id, "INBOX", delayed))
            seed(db, 1)
            assertNull(db.message(id, "INBOX", 1, 7)?.bodyPlain)
            assertEquals("keep draft", db.pending("drafts", draft)?.body)
            assertEquals("keep queue", db.pending("outbox", outbox)?.body)
        }
    }

    private fun page(vararg ids: Long, total: Int = ids.size, first: Long = 1, last: Long = ids.maxOrNull() ?: 1L,
                     next: Long? = null, partial: Boolean = false): ImapService.Page {
        val stamp = ImapService.observationBarrier()
        return ImapService.Page(ids.map { env(it, 7, stamp) }, total, next, 7, stamp,
            verifiedRange = first..last, searchIncomplete = partial)
    }

    @Test fun verifiedHeadAtomicallyCommitsAndPureObservationNeverDirtiesCount() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            val h = headScope()
            val ticket = checkNotNull(db.beginMetadataHead(h))
            val head = page(3, 2, total = 3, first = 2, last = 3, next = 2)
            assertTrue(db.commitMetadataHead(ticket, head, 10_000))
            assertFalse(db.commitMetadataHead(ticket, head, 10_001))
            val proof = checkNotNull(db.readMetadataHead(h))
            assertEquals(7L, proof.uidValidity)
            assertEquals(3L, proof.newestUid)
            assertEquals(2L..3L, proof.verifiedRange)
            assertEquals(2L, proof.nextBeforeUid)
            assertTrue(proof.cacheCoverageValid)
            count(db, 617)
            assertTrue(db.cachePage(id, "INBOX", page(3, 2, total = 3, first = 2, last = 3, next = 2)))
            assertFalse(db.readUnreadSummary(scope).dirty)
            val stamp = ImapService.observationBarrier()
            assertTrue(db.cachePage(id, "INBOX", ImapService.Page(listOf(env(1, 7, stamp)), 3, null, 7, stamp)))
            assertFalse("Older cache fill isn't new provider arrival", db.readUnreadSummary(scope).dirty)
            assertTrue(db.readMetadataHead(h)!!.cacheCoverageValid)
            val pending = checkNotNull(db.beginMetadataHead(h))
            db.setSeen(id, "INBOX", 2, true, 7)
            assertFalse(db.commitMetadataHead(pending, page(3, 2, total = 3, first = 2, last = 3, next = 2), 11_000))
            assertTrue(db.cachePage(id, "INBOX", page(4, 3, total = 4, first = 3, last = 4, next = 3)))
            assertEquals(617, db.readUnreadSummary(scope).serverCount)
            assertTrue(db.readUnreadSummary(scope).dirty)
            assertFalse(db.readMetadataHead(h)!!.cacheCoverageValid)
        }
    }

    @Test fun incompleteHeadDoesNotCheckpointAndResetFencesBothKinds() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            val h = headScope()
            assertFalse(db.commitMetadataHead(checkNotNull(db.beginMetadataHead(h)), page(2, 1, partial = true), 10_000))
            assertNull(db.readMetadataHead(h))
            val emptyTicket = checkNotNull(db.beginMetadataHead(h))
            val empty = ImapService.Page(emptyList(), 0, null, 7, ImapService.observationBarrier())
            assertTrue(db.commitMetadataHead(emptyTicket, empty, 10_000))
            assertTrue(db.readMetadataHead(h)!!.cacheCoverageValid)
            count(db, 0)
            val countTicket = checkNotNull(db.beginUnreadSummary(scope))
            val headTicket = checkNotNull(db.beginMetadataHead(h))
            db.clearMailboxCache(id)
            assertNull(db.readUnreadSummary(scope).serverCount)
            assertNull(db.readMetadataHead(h))
            assertFalse(db.commitUnreadSummary(countTicket, 1, 11_000, 7))
            assertFalse(db.commitMetadataHead(headTicket, page(2, 1), 11_000))
            db.clearMailboxCache(id, accountRemoved = true)
            assertFalse(db.ensureMailboxCacheScope(id, "route-1"))
            assertNull(db.beginUnreadSummary(scope))
            assertNull(db.readUnreadSummary(scope).localCachedCount)
        }
    }

    @Test fun additiveV9MigrationPreservesPendingAndCache() = worker {
        var draft = 0L
        var outbox = 0L
        MailDb(ctx).use { db ->
            seed(db, 2)
            assertTrue(db.saveBody(id, "INBOX", 1, "Legacy cached body", null, 0, null, 7))
            draft = db.savePending("drafts", MailDb.Pending(accountId = id, to = "", cc = "", subject = "", body = "draft", replyQuoteOffset = 1))
            outbox = db.savePending("outbox", MailDb.Pending(accountId = id, to = "x@example.test", cc = "", subject = "", body = "outbox"))
        }
        SQLiteDatabase.openDatabase(ctx.getDatabasePath("dmail.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            for (table in listOf("metadata_heads", "unread_summaries", "unread_account_state", "mailbox_cache_scopes"))
                old.execSQL("DROP TABLE $table")
            // The fixture is made from today's schema: simulate an unseeded recency
            // column to exercise the idempotent migration too.
            old.execSQL("UPDATE messages SET bodyAccessOrder=0")
            old.version = 9
        }
        MailDb(ctx).use { db ->
            assertEquals(13, db.readableDatabase.version)
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            assertEquals("Legacy cached body", db.message(id, "INBOX", 1, 7)?.bodyPlain)
            db.readableDatabase.rawQuery("SELECT uid,rowid,bodyAccessOrder FROM messages WHERE accountId=? AND folder='INBOX' ORDER BY uid", arrayOf(id)).use {
                assertTrue(it.moveToNext())
                assertEquals(1L, it.getLong(0))
                assertTrue(it.getLong(1) > 0)
                assertEquals(it.getLong(1), it.getLong(2))
                assertTrue(it.moveToNext())
                assertEquals(2L, it.getLong(0))
                assertEquals(0L, it.getLong(2))
                assertFalse(it.moveToNext())
            }
            assertEquals(2, db.readUnreadSummary(scope).localCachedCount)
            assertNull(db.readUnreadSummary(scope).serverCount)
            assertEquals("draft", db.pending("drafts", draft)?.body)
            assertEquals(1, db.pending("drafts", draft)?.replyQuoteOffset)
            assertEquals("outbox", db.pending("outbox", outbox)?.body)
        }
    }

    @Test fun unifiedRefreshPublishesWholeCountAndNewHeadAtSameFence() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            val h = headScope()
            val first = checkNotNull(db.beginInboxRefresh(scope, h))
            val initial = page(800, 799, total = 800, first = 799, last = 800, next = 799)
            assertTrue(db.commitInboxRefresh(first, 617, initial, 10_000, 7))
            assertEquals(617, db.readUnreadSummary(scope).serverCount)
            assertEquals(2, db.readUnreadSummary(scope).localCachedCount)
            assertFalse(db.readUnreadSummary(scope).dirty)
            assertFalse(db.readMetadataHead(h)!!.dirtySinceVerification)
            val later = checkNotNull(db.beginInboxRefresh(scope, h))
            val newPage = page(801, 800, total = 801, first = 800, last = 801, next = 800)
            assertTrue(db.commitInboxRefresh(later, 618, newPage, 11_000, 7))
            assertFalse("New arrivals advance the fence but both proofs use the new fence", db.readUnreadSummary(scope).dirty)
            assertFalse(db.readMetadataHead(h)!!.dirtySinceVerification)
            assertEquals(618, db.readUnreadSummary(scope).serverCount)
            assertEquals(801L, db.readMetadataHead(h)!!.newestUid)
            assertEquals(11_000L, db.readUnreadSummary(scope).verifiedAtWallMillis)
            assertEquals(11_000L, db.readMetadataHead(h)!!.verifiedAtWallMillis)
            assertTrue(db.readMetadataHead(h)!!.cacheCoverageValid)
            assertFalse(db.commitInboxRefresh(later, 1, newPage, 12_000, 7))
        }
        MailDb(ctx).use { db ->
            assertEquals(618, db.readUnreadSummary(scope).serverCount)
            assertEquals(801L, db.readMetadataHead(headScope())!!.newestUid)
            assertFalse(db.readUnreadSummary(scope).dirty)
        }
    }

    @Test fun unifiedRefreshRejectsIncompleteMismatchedAndSupersededWithoutPublishingEither() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            val h = headScope()
            val first = checkNotNull(db.beginInboxRefresh(scope, h))
            assertTrue(db.commitInboxRefresh(first, 2, page(2, 1), 10_000, 7))
            val old = checkNotNull(db.beginInboxRefresh(scope, h))
            val partial = page(3, 2, total = 3, first = 2, last = 3, next = 2, partial = true)
            val full = page(3, 2, total = 3, first = 2, last = 3, next = 2)
            assertFalse(db.commitInboxRefresh(old, 3, partial, 11_000, 7))
            assertFalse(db.commitInboxRefresh(old, 3, full, 11_000, 8))
            assertFalse(db.commitInboxRefresh(old, 4, full, 11_000, 7))
            assertNull(db.message(id, "INBOX", 3, 7))
            assertEquals(2, db.readUnreadSummary(scope).serverCount)
            assertEquals(2L, db.readMetadataHead(h)!!.newestUid)
            val next = checkNotNull(db.beginInboxRefresh(scope, h))
            assertFalse(db.commitInboxRefresh(old, 3, full, 11_000, 7))
            db.setSeen(id, "INBOX", 1, true, 7)
            assertFalse(db.commitInboxRefresh(next, 3, full, 11_001, 7))
            assertEquals(2, db.readUnreadSummary(scope).serverCount)
            assertTrue(db.readUnreadSummary(scope).dirty)
            assertEquals(2L, db.readMetadataHead(h)!!.newestUid)
            assertNull(db.message(id, "INBOX", 3, 7))
        }
    }

    @Test fun unifiedRefreshGenerationReplacementAndRouteFenceAreAtomic() = worker {
        MailDb(ctx).use { db ->
            assertTrue(db.ensureMailboxCacheScope(id, "route-1"))
            val h = headScope()
            assertTrue(db.commitInboxRefresh(checkNotNull(db.beginInboxRefresh(scope, h)), 2, page(2, 1), 10_000, 7))
            db.saveBody(id, "INBOX", 1, "old generation", null, 0, "[]", 7)
            val replacement = checkNotNull(db.beginInboxRefresh(scope, h))
            val observation = ImapService.observationBarrier()
            val fresh = ImapService.Page(listOf(env(1, 8, observation)), 1, null, 8, observation,
                verifiedRange = 1L..1L)
            assertTrue(db.commitInboxRefresh(replacement, 1, fresh, 11_000, 8))
            assertEquals(8L, db.mailboxUidValidity(id, "INBOX"))
            assertNull(db.message(id, "INBOX", 1, 7))
            assertNull(db.message(id, "INBOX", 1, 8)?.bodyPlain)
            assertEquals(8L, db.readUnreadSummary(scope).serverUidValidity)
            assertFalse(db.readUnreadSummary(scope).dirty)
            assertEquals(8L, db.readMetadataHead(h)!!.uidValidity)
            val late = checkNotNull(db.beginInboxRefresh(scope, h))
            assertTrue(db.ensureMailboxCacheScope(id, "route-2"))
            assertFalse(db.commitInboxRefresh(late, 1, fresh, 12_000, 8))
            assertNull(db.readUnreadSummary(scope).serverCount)
            assertNull(db.readMetadataHead(h))
            assertNull(db.message(id, "INBOX", 1, 8))
        }
    }
}
