package com.shomer.email

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.SettingsActivity
import com.shomer.email.ui.SetupActivity
import com.shomer.email.ui.SoftKeyLearnActivity
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.File

/**
 * Opens the main screens as a TCL Flip 2 (T408DL) at 240x320, checks the soft-key bar
 * shows, and writes a picture of each to the folder in system property shots.dir (if set).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi")
class FlipShotsTest {

    @Before fun flip2() {
        SoftKeys::class.java.getDeclaredField("profilesLoaded").apply { isAccessible = true }
            .setBoolean(SoftKeys, false)
        ShadowBuild.setModel("T408DL")
    }

    private fun shot(a: Activity, name: String) {
        val view = a.window.decorView
        val bar = a.findViewById<View>(R.id.softkeyBar)
        assertEquals("$name: soft-key bar", View.VISIBLE, bar?.visibility)
        val dir = System.getProperty("shots.dir") ?: return
        view.measure(
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, 240, 320)
        val bmp = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun setup() {
        val screen = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        awaitSyncUi("Setup is ready for visual evidence") { screen.setupReady }
        shot(screen, "setup")
    }
    @Test fun accounts() {
        val ctx = RuntimeEnvironment.getApplication()
        syncFixtureIo { AccountStore.save(ctx, MailAccount("shots-account", "Test", "test@example.test", "unused",
            "127.0.0.1", 993, true, "127.0.0.1", 465, true)) }
        AccountSyncUiFixture(ctx).use { fixture ->
            val controller = Robolectric.buildActivity(AccountsActivity::class.java)
            controller.get().syncEngineOverride = fixture.engine
            controller.setup()
            try {
                val a = controller.get()
                awaitSyncUi("Accounts picture must show the completed fixture account row", { accountUiState(a) }) {
                    accountLabel(a, "test@example.test") == a.resources.getQuantityString(R.plurals.unread_count, 0, 0)
                }
                shot(a, "accounts")
            } finally { controller.pause().stop().destroy() }
        }
    }
    @Test fun settings() = shot(Robolectric.buildActivity(SettingsActivity::class.java).setup().get(), "settings")
    @Test fun learnSoftKeys() = shot(Robolectric.buildActivity(SoftKeyLearnActivity::class.java).setup().get(), "learn-soft-keys")
    @Test fun compose() {
        // Compose closes itself when no account is set up
        AccountStore.save(
            RuntimeEnvironment.getApplication(),
            MailAccount("test", "Test", "test@example.com", "x", "imap.example.com", 993, true, "smtp.example.com", 465, true)
        )
        shot(Robolectric.buildActivity(ComposeActivity::class.java).setup().awaitComposer().get(), "compose")
    }
}
