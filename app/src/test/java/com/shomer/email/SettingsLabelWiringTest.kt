package com.shomer.email

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class, qualifiers = "w240dp-h320dp-mdpi")
class SettingsLabelWiringTest {
    @Test fun dropdownsKeepTheirVisibleLabelsAndViewModeStaysHidden() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_DMail)
        val scroll = LayoutInflater.from(context).inflate(R.layout.activity_settings, null) as ScrollView
        val column = scroll.getChildAt(0) as LinearLayout
        var count = 0
        for (index in 0 until column.childCount) {
            val control = column.getChildAt(index) as? Spinner ?: continue
            assertTrue(index > 0)
            val label = column.getChildAt(index - 1) as TextView
            assertEquals(control.id, label.labelFor)
            assertTrue(label.text.isNotBlank())
            if (control.id == R.id.viewModeSpinner) {
                assertEquals(View.GONE, label.visibility)
                assertEquals(View.GONE, control.visibility)
            }
            count++
        }
        assertEquals(14, count)
    }
}
