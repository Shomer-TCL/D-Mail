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
        val root = LayoutInflater.from(context).inflate(R.layout.activity_settings, null)
        val scroll = root.findViewById<ScrollView>(R.id.settingsScroll)
        val column = scroll.getChildAt(0) as LinearLayout
        val expected = setOf(
            R.id.themeSpinner, R.id.textSizeSpinner, R.id.readBgSpinner, R.id.readFontSpinner,
            R.id.sortSpinner, R.id.viewModeSpinner, R.id.unreadCountPeriodSpinner, R.id.pageSizeSpinner, R.id.autoRefreshSpinner,
            R.id.linksSpinner, R.id.tapContactsSpinner, R.id.notifySpinner,
            R.id.notifyDeliverySpinner, R.id.notifyPollSpinner, R.id.notifyContentSpinner,
            R.id.softkeySpinner, R.id.prefetchSpinner, R.id.threadedSpinner
        )
        val observed = mutableSetOf<Int>()
        fun visit(group: android.view.ViewGroup) {
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                if (child is android.view.ViewGroup && child !is Spinner) visit(child)
                val control = child as? Spinner ?: continue
                assertTrue(index > 0)
                val label = group.getChildAt(index - 1) as TextView
                assertEquals(control.id, label.labelFor)
                assertTrue(label.text.isNotBlank())
                assertTrue("Spinner IDs must be unique", observed.add(control.id))
                if (control.id == R.id.viewModeSpinner) {
                    assertEquals(View.GONE, label.visibility)
                    assertEquals(View.GONE, control.visibility)
                    assertEquals(View.GONE, group.visibility)
                }
                when (control.id) {
                    R.id.notifyDeliverySpinner -> assertEquals(context.getString(R.string.settings_notify_delivery), label.text.toString())
                    R.id.notifyPollSpinner -> assertEquals(context.getString(R.string.settings_notify_poll_interval), label.text.toString())
                }
            }
        }
        visit(column)
        assertEquals(18, observed.size)
        assertEquals(expected, observed)
    }
}
