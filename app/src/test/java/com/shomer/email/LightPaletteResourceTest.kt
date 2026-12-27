package com.shomer.email

import android.app.Application
import android.content.Context
import android.util.TypedValue
import android.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the actual day/night resources used by the app, without network or screenshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class LightPaletteResourceTest {
    private fun themed(): Context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_DMail)
    private fun windowColor(ctx: Context): Int {
        val v = TypedValue()
        assertTrue(ctx.theme.resolveAttribute(android.R.attr.windowBackground, v, true))
        return if (v.resourceId != 0) ctx.getColor(v.resourceId) else v.data
    }

    @Test @Config(qualifiers = "notnight")
    fun lightTextAndFocusedRowsHaveVisibleContrast() {
        val c = themed()
        val base = c.getColor(R.color.mailLightBase)
        val card = c.getColor(R.color.cardBg)
        val focus = c.getColor(R.color.cardFocus)
        val ink = c.getColor(R.color.mailLightInk)
        val muted = c.getColor(R.color.mailLightMuted)
        val ring = c.getColor(R.color.focusStroke)
        assertEquals(0xFFF4EFE3.toInt(), windowColor(c))
        assertEquals(0xFFD2E3F5.toInt(), focus)
        for (bg in listOf(base, card, focus)) {
            assertTrue(ColorUtils.calculateContrast(ink, bg) >= 4.5)
            assertTrue(ColorUtils.calculateContrast(muted, bg) >= 4.5)
            assertTrue(ColorUtils.calculateContrast(ring, bg) >= 3.0)
        }
        val filled = c.getColorStateList(R.color.light_filled_focus_stroke)!!
        assertEquals(base, filled.getColorForState(intArrayOf(android.R.attr.state_focused), 0))
        assertEquals(0, filled.getColorForState(intArrayOf(), -1))
        assertTrue(ColorUtils.calculateContrast(base, c.getColor(R.color.colorPrimary)) >= 3.0)
    }

    @Test @Config(qualifiers = "night")
    fun originalDarkPaletteRemainsUnchanged() {
        val c = themed()
        assertEquals(0xFF0B0E13.toInt(), windowColor(c))
        assertEquals(0xFF161B22.toInt(), c.getColor(R.color.cardBg))
        assertEquals(0xFF1E2A3C.toInt(), c.getColor(R.color.cardFocus))
        assertEquals(0xFF3D8BFF.toInt(), c.getColor(R.color.focusStroke))
        assertEquals(0xFFF5B301.toInt(), c.getColor(R.color.messageStar))
    }
}
