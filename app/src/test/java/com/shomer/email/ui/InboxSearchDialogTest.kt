package com.shomer.email.ui

import android.app.Activity
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.shomer.email.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class InboxSearchDialogTest {
    @Test fun blankSearchStaysOpenUntilAValidQueryIsSubmitted() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        a.setTheme(R.style.Theme_DMail)
        val submitted = mutableListOf<String>()
        val dialog = showInboxSearchDialog(a, "", 32) { submitted.add(it) }
        val editor = requireNotNull(field(dialog.window!!.decorView))

        for (blank in listOf("", "   ")) {
            editor.setText(blank)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue(dialog.isShowing)
            assertTrue(editor.hasFocus())
            assertEquals(a.getString(R.string.search_empty), editor.error.toString())
            assertTrue(submitted.isEmpty())
        }

        editor.setText("  fixture query  ")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertFalse(dialog.isShowing)
        assertEquals(listOf("fixture query"), submitted)
    }

    @Test fun cancelWithAPrefilledQueryDoesNotSearch() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        a.setTheme(R.style.Theme_DMail)
        val submitted = mutableListOf<String>()
        val dialog = showInboxSearchDialog(a, "fixture", 32) { submitted.add(it) }
        assertEquals("fixture", requireNotNull(field(dialog.window!!.decorView)).text.toString())

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertTrue(submitted.isEmpty())
    }

    private fun field(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) field(view.getChildAt(i))?.let { return it }
        }
        return null
    }
}
