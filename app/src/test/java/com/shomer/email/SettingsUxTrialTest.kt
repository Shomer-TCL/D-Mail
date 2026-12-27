package com.shomer.email

import android.view.View
import android.widget.Spinner
import androidx.appcompat.app.AlertDialog
import com.shomer.email.ui.SettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class SettingsUxTrialTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun categoriesExposeOnlyTheirOwnControlsAndBackRestoresCategory() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val a = controller.get()
        val appearance = a.findViewById<View>(R.id.settingsCatAppearance)
        assertTrue(appearance.isShown)
        assertFalse(a.findViewById<View>(R.id.themeSpinner).isShown)
        assertTrue(appearance.performClick())
        assertTrue(a.findViewById<View>(R.id.themeSpinner).isShown)
        assertFalse(a.findViewById<View>(R.id.notifySpinner).isShown)
        assertFalse(a.findViewById<View>(R.id.settingsCategoryMenu).isShown)
        a.onBackPressed()
        assertTrue(appearance.isShown)
        assertTrue(appearance.hasFocus())
        a.findViewById<View>(R.id.settingsCatSync).performClick()
        assertTrue(a.findViewById<View>(R.id.threadedSpinner).isShown)
        assertFalse(a.findViewById<View>(R.id.themeSpinner).isShown)
        controller.pause().stop().destroy()
    }

    @Test fun fourthModeRequiresExplicitOptInAndLegacyValueIsUnchangedOnCancel() {
        if (!FlavorConfig.IMAGES) return
        Settings.setViewMode(ctx, "html")
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val a = controller.get()
        a.findViewById<View>(R.id.settingsCatAppearance).performClick()
        val spinner = a.findViewById<Spinner>(R.id.viewModeSpinner)
        assertEquals(4, spinner.adapter.count)
        assertEquals(2, spinner.selectedItemPosition)
        assertEquals("html", Settings.viewMode(ctx))
        // Exercise the actual fourth-option picker, then wait for the exact
        // subsequent consent dialog and its asynchronous dismiss callback.
        fun selectFourth(): AlertDialog {
            val prior = ShadowDialog.getLatestDialog()
            spinner.setSelection(3)
            spinner.onItemSelectedListener!!.onItemSelected(spinner, null, 3, 3L)
            awaitSyncUi("Explicit auto-image consent shown") {
                val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
                dialog != null && dialog !== prior && dialog.isShowing &&
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.text?.toString() ==
                    a.getString(R.string.ux_auto_images_enable)
            }
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        val prompt = selectFourth()
        assertEquals("html", Settings.viewMode(ctx))
        prompt.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        awaitSyncUi("Canceled mode is restored and prompt dismissed") {
            !prompt.isShowing && spinner.selectedItemPosition == 2
        }
        assertEquals("html", Settings.viewMode(ctx))
        // Drain the exact onDismiss and mode-reselection callback before
        // issuing the next independent choice, as actual keypad use does.
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val next = selectFourth()
        next.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        awaitSyncUi("User confirmed automatic images") { Settings.viewMode(ctx) == "auto" && !next.isShowing }
        Settings.setViewMode(ctx, "textimg")
        controller.pause().stop().destroy()
    }
}
