package com.shomer.email.mail

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MailboxMarkReadProcessTest {
    @Test fun approvedActionSurvivesLeavingOriginAndRejectsDuplicateAdmission() = runBlocking {
        val key = MailboxMarkRead.Key("synthetic-process", "Archive")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val activity = CoroutineScope(Job() + Dispatchers.Default)
        activity.launch {
            check(MailboxMarkRead.launchAccepted(key, 72, work = { owned, receipt ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (!owned()) false else { receipt(35); true }
            }, finished = { finished.countDown() }))
        }.join()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // The originating UI job is destroyed and another view can open.
            activity.cancel()
            assertTrue(MailboxMarkRead.running(key.accountId, key.folder))
            assertFalse(MailboxMarkRead.launchAccepted(key, 72, work = { _, _ -> fail("duplicate"); false }))
        } finally {
            release.countDown()
            activity.cancel()
        }
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        val result = checkNotNull(MailboxMarkRead.status(key.accountId, key.folder))
        assertFalse(result.running)
        assertTrue(result.complete)
        assertEquals(35L, result.verified)
    }

    @Test fun stopRetainsConfirmedPartialProgressAndDoesNotRetry() {
        val key = MailboxMarkRead.Key("synthetic-stop", "INBOX")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        assertTrue(MailboxMarkRead.launchAccepted(key, 8, work = { owned, receipt ->
            receipt(3)
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            owned()
        }, finished = { finished.countDown() }))
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            MailboxMarkRead.stop(key.accountId, key.folder)
            assertTrue(MailboxMarkRead.status(key.accountId, key.folder)!!.stopRequested)
        } finally { release.countDown() }
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        val result = checkNotNull(MailboxMarkRead.status(key.accountId, key.folder))
        assertFalse(result.running)
        assertFalse(result.complete)
        assertEquals(3L, result.verified)
    }
}
