package com.shomer.email

import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import com.shomer.email.input.SoftKeys
import com.shomer.email.ui.KeyInfoActivity
import com.shomer.email.ui.SettingsActivity
import com.shomer.email.ui.SoftKeyLearnActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

/** Flip 2: the soft-key bar must show on its own, with no setup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi")
class FlipSoftKeysTest {

    @Before fun reset() {
        // SoftKeys caches the profile lookup once per process.
        SoftKeys::class.java.getDeclaredField("profilesLoaded").apply { isAccessible = true }
            .setBoolean(SoftKeys, false)
    }

    @Test fun flip2ModelsResolveToStandardSoftKeys() {
        for (model in listOf("T408DL", "4058G", "4058L")) {
            reset()
            ShadowBuild.setModel(model)
            assertEquals(model, KeyEvent.KEYCODE_SOFT_LEFT to KeyEvent.KEYCODE_SOFT_RIGHT,
                SoftKeys.resolve(RuntimeEnvironment.getApplication()))
        }
    }

    @Test fun settingsShowsBarWithBackOnLeftSoftKey() {
        ShadowBuild.setModel("T408DL")
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val bar = a.findViewById<View>(R.id.softkeyBar)
        assertEquals(View.VISIBLE, bar.visibility)
        assertEquals("Back", a.findViewById<TextView>(R.id.softLeftLabel).text.toString())
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SOFT_LEFT))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SOFT_LEFT))
        assertTrue(a.isFinishing)
    }

    @Test fun keyInfoHasCopyAndShareOnSoftKeys() {
        val app = RuntimeEnvironment.getApplication()
        SoftKeys.setCustomCodes(app, KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_F2)
        SoftKeys.setMode(app, "custom")
        val a = Robolectric.buildActivity(KeyInfoActivity::class.java).setup().get()
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.softkeyBar).visibility)
        assertEquals("Copy", a.findViewById<TextView>(R.id.softLeftLabel).text.toString())
        assertEquals("Share", a.findViewById<TextView>(R.id.softRightLabel).text.toString())
        assertEquals(View.GONE, (a.findViewById<View>(R.id.copyButton).parent as View).visibility)
    }

    @Test fun learnScreenBarFollowsCaptureThenRetrySave() {
        val a = Robolectric.buildActivity(SoftKeyLearnActivity::class.java).setup().get()
        val l = a.findViewById<TextView>(R.id.softLeftLabel)
        val r = a.findViewById<TextView>(R.id.softRightLabel)
        assertEquals("Press this key", l.text.toString())
        fun press(code: Int, time: Long, cancel: Boolean = false) {
            a.onKeyDown(code, KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0))
            a.onKeyDown(code, KeyEvent(time, time + 500, KeyEvent.ACTION_DOWN, code, 1))
            assertTrue(!a.isFinishing)
            val up = KeyEvent(time, time + 510, KeyEvent.ACTION_UP, code, 0)
            a.onKeyUp(code, if (cancel) KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED) else up)
        }
        press(KeyEvent.KEYCODE_F1, 100, cancel = true)
        assertEquals("Press this key", l.text.toString())
        press(KeyEvent.KEYCODE_F1, 700)
        assertEquals("Press this key", r.text.toString())
        press(KeyEvent.KEYCODE_F2, 1300)
        assertEquals("Retry", l.text.toString())
        assertEquals("Save", r.text.toString())
        assertTrue(!a.isFinishing)
        press(KeyEvent.KEYCODE_F1, 1900)
        assertEquals("Press this key", l.text.toString())
        press(KeyEvent.KEYCODE_F1, 2500)
        press(KeyEvent.KEYCODE_F2, 3100)
        press(KeyEvent.KEYCODE_F2, 3700)
        assertTrue(a.isFinishing)
        assertEquals(KeyEvent.KEYCODE_F1 to KeyEvent.KEYCODE_F2, SoftKeys.customCodes(a))
    }
    @Test fun olderSameCodeUpDoesNotDisarmTheFreshCapture() {
        val a = Robolectric.buildActivity(SoftKeyLearnActivity::class.java).setup().get()
        val code = KeyEvent.KEYCODE_F1
        val right = a.findViewById<TextView>(R.id.softRightLabel)
        a.onKeyDown(code, KeyEvent(100L, 100L, KeyEvent.ACTION_DOWN, code, 0))
        a.onKeyDown(code, KeyEvent(200L, 200L, KeyEvent.ACTION_DOWN, code, 0))
        a.onKeyUp(code, KeyEvent(100L, 210L, KeyEvent.ACTION_UP, code, 0))
        assertEquals("", right.text.toString())
        a.onKeyUp(code, KeyEvent(200L, 220L, KeyEvent.ACTION_UP, code, 0))
        assertEquals("Press this key", right.text.toString())
        assertTrue(!a.isFinishing)
    }

    @Test fun matchingCanceledUpConsumesTheCapture() {
        val a = Robolectric.buildActivity(SoftKeyLearnActivity::class.java).setup().get()
        val code = KeyEvent.KEYCODE_F1
        val right = a.findViewById<TextView>(R.id.softRightLabel)
        a.onKeyDown(code, KeyEvent(100L, 100L, KeyEvent.ACTION_DOWN, code, 0))
        val up = KeyEvent(100L, 110L, KeyEvent.ACTION_UP, code, 0)
        a.onKeyUp(code, KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED))
        a.onKeyUp(code, up)
        assertEquals("", right.text.toString())
        assertTrue(!a.isFinishing)
    }
}
