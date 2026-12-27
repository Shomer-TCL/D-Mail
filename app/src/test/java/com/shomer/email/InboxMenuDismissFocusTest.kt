package com.shomer.email

import android.Manifest
import android.content.Intent
import android.os.Looper
import android.widget.Button
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class InboxMenuDismissFocusTest {
    @Test fun accountsChoiceSurvivesDelayedDialogFocusAndBackgroundListRevision() {
        val ctx = RuntimeEnvironment.getApplication()
        val first = "menu-focus-a"
        val second = "menu-focus-b"
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_CONTACTS)
        shadowOf(ctx.getSystemService(android.net.ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        Settings.setAutoRefreshMinutes(ctx, -1)
        SoftKeys.setMode(ctx, "off")
        syncFixtureIo {
            for (id in listOf(first, second)) AccountStore.save(ctx, MailAccount(
                id, id, "$id@example.test", "x", "127.0.0.1", 993, true, "127.0.0.1", 465, true))
        }
        for (id in listOf(first, second)) Settings.setLastRefresh(ctx, id, "INBOX")
        val fixture = AccountSyncUiFixture(ctx)
        val controller = Robolectric.buildActivity(MessageListActivity::class.java,
            Intent(ctx, MessageListActivity::class.java).putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, first))
        try {
            val screen = controller.get()
            screen.syncEngineOverride = fixture.engine
            controller.setup()
            awaitInboxBound(screen, "Inbox did not bind")
            while (shadowOf(screen).nextStartedActivity != null) Unit
            assertTrue(screen.findViewById<Button>(R.id.moreButton).performClick())
            controller.windowFocusChanged(false)
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val list = checkNotNull(dialog.listView)
            val pos = (0 until list.adapter.count).first {
                list.adapter.getItem(it).toString() == ctx.getString(R.string.menu_accounts)
            }
            assertTrue(list.performItemClick(list.adapter.getView(pos, null, list), pos, list.adapter.getItemId(pos)))
            shadowOf(Looper.getMainLooper()).idleFor(550, TimeUnit.MILLISECONDS)
            assertNull("Must not launch while inbox still lacks focus", shadowOf(screen).nextStartedActivity)
            // Background row-focus restoration uses this revision. It is not
            // an explicit user navigation and must not drop a chosen menu action.
            val nav = MessageListActivity::class.java.getDeclaredField("navigationRevision").apply { isAccessible = true }
            nav.setLong(screen, nav.getLong(screen) + 1)
            controller.windowFocusChanged(true)
            var launched: Intent? = null
            awaitSyncUi("Account chooser launched after focus returned") {
                launched = launched ?: shadowOf(screen).nextStartedActivity
                launched != null
            }
            assertEquals(AccountsActivity::class.java.name, launched?.component?.className)
            assertNull("Only one action", shadowOf(screen).nextStartedActivity)
        } finally {
            controller.pause().stop().destroy()
            fixture.close()
        }
    }
}
