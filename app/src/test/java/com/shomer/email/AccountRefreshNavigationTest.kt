package com.shomer.email

import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercises the real Accounts Activity with an isolated, controllable IMAP response fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class AccountRefreshNavigationTest {
    private fun prepare() {
        val ctx = RuntimeEnvironment.getApplication()
        AccountStore.save(ctx, MailAccount("fixture", "Fixture", "fixture@example.test", "unused",
            "127.0.0.1", 993, true, "127.0.0.1", 465, true))
        SoftKeys.setMode(ctx, "off")
    }

    private fun waitUntil(why: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        do {
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(20)
        } while (System.nanoTime() < deadline)
        fail(why)
    }

    private fun countLabel(a: AccountsActivity): String? {
        val decor = a.window.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
        decor.layout(0, 0, 240, 320)
        val recycler = a.findViewById<RecyclerView>(R.id.accountList)
        return recycler.findViewHolderForAdapterPosition(0)?.itemView
            ?.findViewById<TextView>(R.id.accountUnread)?.text?.toString()
    }

    private fun liveLabel(a: AccountsActivity, count: Int) =
        a.resources.getQuantityString(R.plurals.unread_count, count, count)

    @Test fun aSlowOldVisitDoesNotBlockBackOrReplaceTheFreshCount() {
        prepare()
        val calls = AtomicInteger()
        val slowStarted = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val oldReturned = CountDownLatch(1)
        val wrongThread = AtomicReference<Boolean>(false)
        val c = Robolectric.buildActivity(AccountsActivity::class.java)
        val a = c.get()
        a.fetchInboxOverview = { _, _, _, _, _, _ ->
            if (Looper.myLooper() == Looper.getMainLooper()) wrongThread.set(true)
            if (calls.incrementAndGet() == 1) {
                slowStarted.countDown()
                try {
                    check(unblock.await(12, TimeUnit.SECONDS))
                    ImapService.InboxOverview(617, null)
                } finally { oldReturned.countDown() }
            } else ImapService.InboxOverview(9, null)
        }
        try {
            c.setup()
            waitUntil("Old request never reached the offline transport") { slowStarted.count == 0L }
            c.pause().resume()
            waitUntil("Returning to Accounts did not refresh independently of the old socket") {
                calls.get() >= 2 && countLabel(a) == liveLabel(a, 9)
            }
            assertFalse("Refresh must not run on the Activity thread", wrongThread.get())
            unblock.countDown()
            waitUntil("Old transport did not finish") { oldReturned.count == 0L }
            // Drain the old completion through the same looper before reading the row.
            repeat(6) { Thread.sleep(20); shadowOf(Looper.getMainLooper()).idle() }
            assertEquals("An obsolete visit must not overwrite the new count", liveLabel(a, 9), countLabel(a))
        } finally {
            unblock.countDown()
            c.pause().stop().destroy()
        }
    }

    @Test fun unsuccessfulRefreshIsRetriedOnTheNextVisitAndUpdatesVisibleCount() {
        prepare()
        val calls = AtomicInteger()
        val first = Robolectric.buildActivity(AccountsActivity::class.java)
        val a = first.get()
        a.fetchInboxOverview = { _, _, _, _, _, _ ->
            calls.incrementAndGet()
            ImapService.InboxOverview(-1, null)
        }
        try {
            first.setup()
            val cached = a.getString(R.string.unread_count_cached, liveLabel(a, 0))
            waitUntil("Initial failed request didn't display the cached count") {
                calls.get() >= 1 && countLabel(a) == cached
            }
        } finally { first.pause().stop().destroy() }
        val previousCalls = calls.get()
        val next = Robolectric.buildActivity(AccountsActivity::class.java)
        val b = next.get()
        b.fetchInboxOverview = { _, _, _, _, _, _ ->
            calls.incrementAndGet()
            ImapService.InboxOverview(42, null)
        }
        try {
            next.setup()
            waitUntil("Reopened Accounts did not request fresh count after a failed visit") {
                calls.get() > previousCalls && countLabel(b) == liveLabel(b, 42)
            }
        } finally { next.pause().stop().destroy() }
    }
}
