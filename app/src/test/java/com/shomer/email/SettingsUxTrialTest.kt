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
        spinner.setSelection(3)
        spinner.onItemSelectedListener!!.onItemSelected(spinner, null, 3, 3L)
        val prompt = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(prompt.isShowing)
        assertEquals("html", Settings.viewMode(ctx))
        prompt.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        assertEquals("html", Settings.viewMode(ctx))
        awaitSyncUi("Canceled mode is restored") { spinner.selectedItemPosition == 2 }
        spinner.setSelection(3)
        spinner.onItemSelectedListener!!.onItemSelected(spinner, null, 3, 3L)
        val next = ShadowDialog.getLatestDialog() as AlertDialog
        next.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        assertEquals("auto", Settings.viewMode(ctx))
        Settings.setViewMode(ctx, "textimg")
        controller.pause().stop().destroy()
    }
}
