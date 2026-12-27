package com.shomer.email

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailSyncCoordinator
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.MessageListActivity
import com.shomer.email.ui.MessageAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.fail
import org.robolectric.Shadows.shadowOf
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Drive the actual small-screen UI while IO coroutines run. No fixed success sleep or
 * simulated success; stop on the observable condition and report the last UI state. */
internal fun awaitSyncUi(reason: String, diagnostics: () -> String = { "" }, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    do {
        shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        if (condition()) return
        Thread.sleep(10) // allow real IO worker progress, not simulated network success
    } while (System.nanoTime() < deadline)
    fail("$reason; ${diagnostics()}")
}

internal fun layoutFlip(activity: Activity) {
    activity.window.decorView.apply {
        measure(View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
        layout(0, 0, 240, 320)
    }
}

internal fun accountList(activity: AccountsActivity): RecyclerView =
    activity.findViewById(R.id.accountList)

internal fun accountRow(activity: AccountsActivity, email: String): View? {
    layoutFlip(activity)
    val recycler = accountList(activity)
    for (i in 0 until recycler.childCount) {
        val row = recycler.getChildAt(i)
        if (row.findViewById<TextView>(R.id.accountEmail)?.text?.toString() == email) return row
    }
    return null
}

internal fun accountLabel(activity: AccountsActivity, email: String): String? =
    accountRow(activity, email)?.findViewById<TextView>(R.id.accountUnread)?.text?.toString()

internal fun accountUiState(activity: AccountsActivity): String {
    layoutFlip(activity)
    val list = accountList(activity)
    return "rows=${list.adapter?.itemCount}, finish=${activity.isFinishing}, visible=" +
        (0 until list.childCount).map { i ->
            val row = list.getChildAt(i)
            "${row.findViewById<TextView>(R.id.accountEmail)?.text}=${row.findViewById<TextView>(R.id.accountUnread)?.text}"
        } + ", worker=" + activity.syncEngineOverride?.cachedAccounts()?.rows?.map { row ->
            "${row.account.id}:${row.summary.serverCount}/${row.summary.localCachedCount},checking=${row.checking},failed=${row.failed},dirty=${row.summary.dirty}"
        }
}

/** Fail at the actual entry phase rather than spending the entire UI wait on a
 * finished/stale screen; no exception messages or credentials are exposed. */
internal fun awaitInboxBound(activity: MessageListActivity, reason: String) {
    fun detail(): String =
        "phaseFailure=${activity.entryLoadFailure}, finishing=${activity.isFinishing}, " +
            "title=${activity.findViewById<TextView>(R.id.listTitle)?.text}, " +
            "status=${activity.findViewById<TextView>(R.id.listStatus)?.text}, " +
            "rows=${activity.findViewById<RecyclerView>(R.id.messageList)?.adapter?.itemCount}, " +
            "compose=${activity.findViewById<View>(R.id.composeButton)?.isEnabled}"
    awaitSyncUi(reason, ::detail) {
        if (activity.isFinishing || activity.entryLoadFailure != null)
            fail("$reason: ${detail()}")
        activity.findViewById<RecyclerView>(R.id.messageList)?.adapter is MessageAdapter &&
            listOf(R.id.composeButton, R.id.foldersButton, R.id.moreButton).all { id ->
                activity.findViewById<View>(id)?.isEnabled == true
            }
    }
}

internal fun <T> syncFixtureIo(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

/** Fresh engine and lane per UI fixture; no IMAP/SMTP socket or real mailbox. */
internal class AccountSyncUiFixture(context: Context,
    val wall: AtomicLong = AtomicLong(System.currentTimeMillis()),
    val elapsed: AtomicLong = AtomicLong(10_000L),
    unreadHandler: (MailAccount, Long?, TimeZone) -> ImapService.InboxUnreadTotal =
        { _, _, _ -> ImapService.InboxUnreadTotal(0, null) }
) : AutoCloseable {
    val coordinator = MailSyncCoordinator(Dispatchers.IO)
    val engine = MailSyncEngine(context.applicationContext, coordinator, object : MailSyncEngine.Transport {
        override fun unread(account: MailAccount, cutoff: Long?, zone: TimeZone): ImapService.InboxUnreadTotal {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Count transport ran on main" }
            return unreadHandler(account, cutoff, zone)
        }

        override fun page(account: MailAccount, folder: String, before: Long?, size: Int,
                          validity: Long?): ImapService.Page = error("Accounts must not fetch message pages")

        override fun body(account: MailAccount, folder: String, validity: Long,
                          uid: Long): ImapService.FullMessage? = error("Accounts must not fetch bodies")
    }, wall::get, elapsed::get)

    override fun close() {
        engine.closeForTests()
        coordinator.shutdown()
    }
}
