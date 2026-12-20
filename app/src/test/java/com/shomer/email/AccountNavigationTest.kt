package com.shomer.email

import android.content.Intent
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
        AccountStore.save(ctx, MailAccount(id, id, "$id@example.test", "x",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
    }

    @Test fun removedNotificationTargetFinishesInsteadOfFallingBackToFirstAccount() {
        add("remaining")
        val stale = Intent(ctx, MessageListActivity::class.java)
            .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, "removed")
        val activity = Robolectric.buildActivity(MessageListActivity::class.java, stale).setup().get()
        assertTrue(activity.isFinishing)
        assertNull(activity.findViewById<RecyclerView>(R.id.messageList))
        assertEquals(ctx.getString(R.string.inbox_account_removed), ShadowToast.getTextOfLatestToast())
    }

    @Test fun reorderPreservesEachAccountRowIdentity() {
        add("first")
        add("second")
        SoftKeys.setMode(ctx, "off")
        val controller = Robolectric.buildActivity(AccountsActivity::class.java).setup()
        val list = controller.get().findViewById<RecyclerView>(R.id.accountList)
        val adapter = requireNotNull(list.adapter)
        assertTrue(adapter.hasStableIds())
        val first = adapter.getItemId(0)
        val second = adapter.getItemId(1)
        assertNotEquals(first, second)
        controller.pause()
        AccountStore.move(ctx, "second", -1)
        controller.resume()
        assertEquals(second, adapter.getItemId(0))
        assertEquals(first, adapter.getItemId(1))
        controller.pause().stop().destroy()
    }
}
