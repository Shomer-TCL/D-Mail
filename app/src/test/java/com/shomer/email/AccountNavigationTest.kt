package com.shomer.email

import android.content.Intent
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.MessageListActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowToast
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class AccountNavigationTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    private fun add(id: String) {
        syncFixtureIo {
            AccountStore.save(ctx, MailAccount(id, id, "$id@example.test", "x",
                "imap.example.test", 993, true, "smtp.example.test", 465, true))
        }
    }

    @Test fun removedNotificationTargetFinishesInsteadOfFallingBackToFirstAccount() {
        add("remaining")
        val stale = Intent(ctx, MessageListActivity::class.java)
            .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, "removed")
        val controller = Robolectric.buildActivity(MessageListActivity::class.java, stale).setup()
        try {
            val activity = controller.get()
            awaitSyncUi("Removed explicit notification target did not finish") { activity.isFinishing }
            assertTrue(activity.isFinishing)
            // The new async shell paints a disabled layout first; an actual mailbox
            // must never bind to this obsolete notification's explicit account.
            assertNull(activity.findViewById<RecyclerView>(R.id.messageList)?.adapter)
            assertFalse(activity.findViewById<View>(R.id.composeButton)?.isEnabled == true)
            assertFalse(activity.findViewById<View>(R.id.refreshButton)?.isEnabled == true)
            assertEquals(ctx.getString(R.string.inbox_account_removed), ShadowToast.getTextOfLatestToast())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun reorderPreservesEachAccountRowIdentity() {
        add("first")
        add("second")
        SoftKeys.setMode(ctx, "off")
        AccountSyncUiFixture(ctx).use { fixture ->
            val controller = Robolectric.buildActivity(AccountsActivity::class.java)
            controller.get().syncEngineOverride = fixture.engine
            controller.setup()
            try {
                val activity = controller.get()
                val list = accountList(activity)
                list.itemAnimator = null
                val adapter = requireNotNull(list.adapter)
                awaitSyncUi("Both actual account rows did not bind", { accountUiState(activity) }) {
                    adapter.itemCount == 2 && accountRow(activity, "first@example.test") != null &&
                        accountRow(activity, "second@example.test") != null
                }
                assertTrue(adapter.hasStableIds())
                val first = adapter.getItemId(0)
                val second = adapter.getItemId(1)
                assertNotEquals(first, second)
                controller.pause()
                syncFixtureIo { AccountStore.move(ctx, "second", -1) }
                controller.resume()
                awaitSyncUi("Reordered account list did not bind exact stable IDs", { accountUiState(activity) }) {
                    adapter.itemCount == 2 && adapter.getItemId(0) == second && adapter.getItemId(1) == first
                }
                assertEquals(second, adapter.getItemId(0))
                assertEquals(first, adapter.getItemId(1))
            } finally { controller.pause().stop().destroy() }
        }
    }
}
