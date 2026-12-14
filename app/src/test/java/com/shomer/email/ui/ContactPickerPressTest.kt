package com.shomer.email.ui

import android.app.Activity
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.shomer.email.R
import com.shomer.email.contacts.ContactEmails
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi-notouch-keysexposed-12key-dpad")
class ContactPickerPressTest {
    private val alice = ContactEmails.Entry("Alice", "alice@example.invalid")
    private val bob = ContactEmails.Entry("Bob", "bob@example.invalid")

    @Test fun filterDuringPressCannotPickTheReplacementRowAndFreshPressWorks() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.Theme_DMail)
            val picked = mutableListOf<ContactEmails.Entry>()
            val dialog = ContactPickerDialog.create(activity, "Contacts", listOf(alice, bob), picked::add)
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val decor = dialog.window!!.decorView
            decor.dispatchWindowFocusChanged(true)
            val list = findList(decor)!!
            fun layout() {
                shadowOf(Looper.getMainLooper()).idle()
                decor.measure(View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
                decor.layout(0, 0, 240, 320)
            }
            fun assertVisibleSelection(entry: ContactEmails.Entry) {
                assertFalse(list.isInTouchMode)
                assertTrue(list.hasFocus())
                assertEquals(entry, list.selectedItem)
                val row = list.selectedView as? TextView
                assertNotNull("The selected contact must have a laid-out row", row)
                assertTrue(row!!.isShown && row.height > 0)
                assertEquals(entry.label, row.text.toString())
            }
            layout()
            // Enter keypad mode and establish the initial selection, independent of the
            // window's default focus. The filter must select Bob on its own below.
            assertTrue(list.requestFocusFromTouch())
            list.setSelection(0)
            layout()
            assertVisibleSelection(alice)
            assertTrue(dialog.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN)))
            assertTrue(dialog.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, code = KeyEvent.KEYCODE_2, time = 20)))
            assertTrue(dialog.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, code = KeyEvent.KEYCODE_6, time = 21)))
            layout()
            assertVisibleSelection(bob)
            assertTrue(dialog.dispatchKeyEvent(key(KeyEvent.ACTION_UP)))
            assertTrue(dialog.isShowing)
            assertTrue(picked.isEmpty())
            assertTrue(dialog.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, time = 30)))
            assertTrue(dialog.dispatchKeyEvent(key(KeyEvent.ACTION_UP, time = 30)))
            assertEquals(listOf(bob), picked)
            assertFalse(dialog.isShowing)
        }
    }

    @Test fun sameContactAfterInvalidationAndCancelledOrForeignUpCannotPick() {
        val press = ContactPickerPress()
        press.handle(key(KeyEvent.ACTION_DOWN), alice)
        press.invalidate()
        assertTrue(press.ownsKey)
        assertNull(press.handle(key(KeyEvent.ACTION_UP), alice))
        assertFalse(press.ownsKey)
        press.handle(key(KeyEvent.ACTION_DOWN), alice)
        assertNull(press.handle(key(KeyEvent.ACTION_UP, flags = KeyEvent.FLAG_CANCELED), alice))
        press.handle(key(KeyEvent.ACTION_DOWN), alice)
        assertNull(press.handle(key(KeyEvent.ACTION_UP, device = 3), alice))
        assertNull(press.handle(key(KeyEvent.ACTION_UP), alice))
    }

    @Test fun heldOkActivatesOnlyOnItsMatchingReleaseOnce() {
        val press = ContactPickerPress()
        assertNull(press.handle(key(KeyEvent.ACTION_UP), alice))
        assertNull(press.handle(key(KeyEvent.ACTION_DOWN), alice))
        assertNull(press.handle(key(KeyEvent.ACTION_DOWN, repeat = 1), alice))
        assertEquals(alice, press.handle(key(KeyEvent.ACTION_UP), alice))
        assertNull(press.handle(key(KeyEvent.ACTION_UP), alice))
    }

    private fun key(action: Int, code: Int = KeyEvent.KEYCODE_DPAD_CENTER, time: Long = 10,
        device: Int = 1, repeat: Int = 0, flags: Int = 0) =
        KeyEvent(time, time + repeat + if (action == KeyEvent.ACTION_UP) 1 else 0,
            action, code, repeat, 0, device, 0, flags)

    private fun findList(view: View): ListView? = when (view) {
        is ListView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findList(view.getChildAt(it)) }
        else -> null
    }
}
