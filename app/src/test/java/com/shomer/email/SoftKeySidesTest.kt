package com.shomer.email

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.PendingMail
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.KeyInfoActivity
import com.shomer.email.ui.MessageListActivity
import com.shomer.email.ui.SettingsActivity
import com.shomer.email.ui.SetupActivity
import com.shomer.email.ui.SoftKeyLearnActivity
import com.shomer.email.ui.TclMenuBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** The main action of a screen is on the right soft key, the secondary one on the left; TCL's empty bar is hidden. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class SoftKeySidesTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val id = "sides"
    private val accountFixtures = mutableListOf<AccountSyncUiFixture>()

    @After fun closeFixtures() {
        accountFixtures.forEach { it.close() }
    }

    class FakeTclMenuBar(c: Context) : FrameLayout(c) {
        init { id = TclMenuBar.MENUBAR_ID }
    }

    @Before fun seed() {
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_CONTACTS)
        shadowOf(ctx.getSystemService(android.net.ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        Settings.setAutoRefreshMinutes(ctx, -1)
        SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        SoftKeys.setMode(ctx, "custom")
        syncFixtureIo { AccountStore.save(ctx, MailAccount(id, "Test", "me@example.test", "x",
            "127.0.0.1", 993, true, "127.0.0.1", 465, true)) }
        Settings.setLastRefresh(ctx, id, "INBOX")
    }

    private fun <T : Activity> open(type: Class<T>): T {
        val controller = Robolectric.buildActivity(type,
            Intent(ctx, type).putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, id))
        val initial = controller.get()
        if (initial is AccountsActivity) {
            val fixture = AccountSyncUiFixture(ctx)
            accountFixtures.add(fixture)
            initial.syncEngineOverride = fixture.engine
        } else if (initial is MessageListActivity) {
            val fixture = AccountSyncUiFixture(ctx)
            accountFixtures.add(fixture)
            initial.syncEngineOverride = fixture.engine
        }
        val activity = controller.setup().get()
        if (activity is AccountsActivity) {
            awaitSyncUi("Accounts roster did not bind", { accountUiState(activity) }) {
                accountList(activity).adapter?.itemCount == 1 && accountRow(activity, "me@example.test") != null
            }
        } else if (activity is MessageListActivity) {
            awaitInboxBound(activity, "Inbox action controls did not bind after async entry")
        } else if (activity is ComposeActivity) {
            awaitSyncUi("Composer admission completes") { activity.composerReady }
        } else if (activity is SetupActivity) {
            awaitSyncUi("Setup account lookup completes") { activity.setupReady }
        }
        return activity
    }

    private fun press(a: Activity, key: Int) {
        a.dispatchKeyEvent(KeyEvent(50L, 50L, KeyEvent.ACTION_DOWN, key, 0))
        a.dispatchKeyEvent(KeyEvent(50L, 60L, KeyEvent.ACTION_UP, key, 0))
    }

    private fun labels(a: Activity) = a.findViewById<TextView>(R.id.softLeftLabel).text.toString() to
        a.findViewById<TextView>(R.id.softRightLabel).text.toString()

    private fun started(a: Activity) = shadowOf(a).nextStartedActivity?.component?.className

    @Test fun listOpensComposeFromTheRight() {
        val a = open(MessageListActivity::class.java)
        assertEquals("Menu" to "Compose", labels(a))
        while (shadowOf(a).nextStartedActivity != null) Unit
        press(a, KeyEvent.KEYCODE_SOFT_RIGHT)
        assertEquals(ComposeActivity::class.java.name, started(a))
    }

    @Test fun accountsAddFromTheRightAndSettingsFromTheLeftMenu() {
        val a = open(AccountsActivity::class.java)
        assertEquals("Menu" to "Add account", labels(a))
        while (shadowOf(a).nextStartedActivity != null) Unit
        press(a, KeyEvent.KEYCODE_SOFT_RIGHT)
        assertEquals(SetupActivity::class.java.name, started(a))
        press(a, KeyEvent.KEYCODE_SOFT_LEFT)
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val items = checkNotNull(dialog.listView)
        val index = (0 until items.adapter.count).single { items.adapter.getItem(it).toString() == a.getString(R.string.settings) }
        items.performItemClick(items.adapter.getView(index, null, items), index, items.adapter.getItemId(index))
        assertEquals(SettingsActivity::class.java.name, started(a))
    }

    @Test fun setupSavesFromTheRightOnly() {
        val a = open(SetupActivity::class.java)
        assertEquals("" to "Next", labels(a))
        press(a, KeyEvent.KEYCODE_SOFT_LEFT)
        assertFalse(a.isFinishing)
        press(a, KeyEvent.KEYCODE_SOFT_RIGHT)
        // This fixture opens existing custom-provider account details, not a
        // new preset. The wizard must preserve that provider and route.
        assertEquals("Back" to "Next", labels(a))
        press(a, KeyEvent.KEYCODE_SOFT_RIGHT)
        assertEquals("Back" to "Next", labels(a))
        press(a, KeyEvent.KEYCODE_SOFT_RIGHT)
        assertEquals("Back" to "Test", labels(a))
    }

    @Test fun composeLeftIsNeverSend() {
        val a = open(ComposeActivity::class.java)
        assertEquals("Options" to "Send", labels(a))
        val before = ShadowDialog.getLatestDialog()
        // The release of the press that opened this screen: it never saw that press start.
        a.dispatchKeyEvent(KeyEvent(40L, 45L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SOFT_RIGHT, 0))
        assertSame(before, ShadowDialog.getLatestDialog())
        press(a, KeyEvent.KEYCODE_SOFT_LEFT)
        assertNotSame(before, ShadowDialog.getLatestDialog())
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
        assertTrue(MailDb.get(ctx).pendingList(PendingMail.OUTBOX, id).isEmpty())
    }

    @Test fun everyScreenHidesTheEmptyTclBar() {
        for (type in listOf(AccountsActivity::class.java, SetupActivity::class.java, MessageListActivity::class.java,
            ComposeActivity::class.java, SettingsActivity::class.java, SoftKeyLearnActivity::class.java,
            KeyInfoActivity::class.java)) {
            val a = open(type)
            assertTrue(type.simpleName, a.window.hasFeature(TclMenuBar.FEATURE_NO_MENUBAR))
            val decor = a.window.decorView as ViewGroup
            val bar = FakeTclMenuBar(a)
            decor.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 30))
            decor.viewTreeObserver.dispatchOnGlobalLayout()
            assertEquals(type.simpleName, View.GONE, bar.visibility)
            bar.visibility = View.VISIBLE
            decor.viewTreeObserver.dispatchOnGlobalLayout()
            assertEquals(type.simpleName, View.GONE, bar.visibility)
        }
    }
}
