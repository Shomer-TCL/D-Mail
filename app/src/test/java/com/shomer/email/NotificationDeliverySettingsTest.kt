package com.shomer.email

import android.content.Context
import android.os.Looper
import android.widget.Spinner
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.shomer.email.mail.MailAccount
import com.shomer.email.notify.MailCheckStatus
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.SettingsActivity
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class NotificationDeliverySettingsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    @Before fun resetDelivery() {
        prefs.edit().remove("notifyDeliveryMode").remove("notifyPollMinutes")
            .putString("notifyMode", "off").apply()
    }

    @Test fun defaultsAndUnknownOrWrongTypePreferencesStayBatteryFriendly() {
        assertEquals("polling", Settings.notifyDeliveryMode(ctx))
        assertEquals(15, Settings.notifyPollMinutes(ctx))
        prefs.edit().putString("notifyDeliveryMode", "unknown").putInt("notifyPollMinutes", 5).apply()
        assertEquals("polling", Settings.notifyDeliveryMode(ctx))
        assertEquals(15, Settings.notifyPollMinutes(ctx))
        prefs.edit().putInt("notifyDeliveryMode", 1).putString("notifyPollMinutes", "60").apply()
        assertEquals("polling", Settings.notifyDeliveryMode(ctx))
        assertEquals(15, Settings.notifyPollMinutes(ctx))
    }

    @Test fun choicesPersistWithoutChangingExistingNotificationOrForegroundRefreshPolicy() {
        Settings.setNotifyMode(ctx, "selected")
        Settings.setNotifyAccountIds(ctx, setOf("fixture"))
        Settings.setNotifyShowHeader(ctx, true)
        Settings.setAutoRefreshMinutes(ctx, 5)
        for (n in listOf(15, 30, 60)) {
            Settings.setNotifyPollMinutes(ctx, n)
            assertEquals(n, Settings.notifyPollMinutes(ctx))
        }
        Settings.setNotifyDeliveryMode(ctx, "push")
        assertEquals("push", Settings.notifyDeliveryMode(ctx))
        assertThrows(IllegalArgumentException::class.java) { Settings.setNotifyDeliveryMode(ctx, "unsupported") }
        assertThrows(IllegalArgumentException::class.java) { Settings.setNotifyPollMinutes(ctx, 1) }
        assertEquals("push", Settings.notifyDeliveryMode(ctx))
        assertEquals(60, Settings.notifyPollMinutes(ctx))
        assertEquals("selected", Settings.notifyMode(ctx))
        assertEquals(setOf("fixture"), Settings.notifyAccountIds(ctx))
        assertTrue(Settings.notifyShowHeader(ctx))
        assertEquals(5, Settings.autoRefreshMinutes(ctx))
    }

    @Test fun bothSettingsControlsAreFocusableAndRestoreSelectionsAndStatusIsFactual() {
        val fixture = MailAccount("settings-delivery-fixture", "", "fixture@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, fixture)
        with(MailCheckStatus) {
            state(ctx).edit().success(fixture.id, 1_700_000_000_000L, MailCheckStatus.Outcome.NO_NEW).apply()
        }
        // Alerts remain off throughout this test; no foreground service or network is started.
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.settingsCatNotifications).performClick())
            val mode = activity.findViewById<Spinner>(R.id.notifyDeliverySpinner)
            val interval = activity.findViewById<Spinner>(R.id.notifyPollSpinner)
            assertTrue(mode.isFocusable && interval.isFocusable)
            assertEquals("Polling (battery friendly)", mode.adapter.getItem(0))
            assertEquals("Push (IMAP IDLE)", mode.adapter.getItem(1))
            assertEquals(listOf("Every 15 min", "Every 30 min", "Every 60 min"),
                (0 until interval.adapter.count).map { interval.adapter.getItem(it) })
            assertEquals(0, mode.selectedItemPosition)
            assertEquals(0, interval.selectedItemPosition)
            shadowOf(Looper.getMainLooper()).idle()
            mode.setSelection(1)
            checkNotNull(mode.onItemSelectedListener).onItemSelected(mode, null, 1, 1L)
            interval.setSelection(2)
            checkNotNull(interval.onItemSelectedListener).onItemSelected(interval, null, 2, 2L)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("push", Settings.notifyDeliveryMode(ctx))
            assertEquals(60, Settings.notifyPollMinutes(ctx))
            assertEquals("off", Settings.notifyMode(ctx))

            controller.recreate()
            val restored = controller.get()
            assertEquals(1, restored.findViewById<Spinner>(R.id.notifyDeliverySpinner).selectedItemPosition)
            assertEquals(2, restored.findViewById<Spinner>(R.id.notifyPollSpinner).selectedItemPosition)
            assertTrue(restored.findViewById<View>(R.id.settingsNotifications).isShown)
            val before = ShadowDialog.getLatestDialog()
            restored.findViewById<View>(R.id.notifyStatusButton).performClick()
            awaitSyncUi("Notification status loads account summaries") {
                ShadowDialog.getLatestDialog() !== before && ShadowDialog.getLatestDialog()?.isShowing == true
            }
            val status = ShadowDialog.getLatestDialog() as AlertDialog
            val list = checkNotNull(status.listView)
            val summary = list.adapter.getItem(0).toString()
            val rows = (1 until list.adapter.count).map { list.adapter.getItem(it).toString() }
            assertTrue(summary.contains("Notifications are off."))
            assertTrue(summary.contains("Selected delivery: Push (IMAP IDLE)"))
            assertTrue(summary.contains("Fallback polling interval: 60 min"))
            assertFalse(summary.contains("connected", ignoreCase = true))
            assertTrue(rows.any { it.contains(fixture.email) && it.contains("Last successful check:") })
            status.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
