package com.shomer.email

import android.app.Activity
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import com.shomer.email.dpad.pageStep
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ReaderPageFocusTest {
    @Test fun noScrollPageDoesNotConsumeARejectedFocusMove() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val page = ScrollView(activity).apply { descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS }
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val first = View(activity).apply { isFocusableInTouchMode = true }
        var accepts = false
        val second = object : View(activity) {
            override fun requestFocus(direction: Int, previouslyFocusedRect: Rect?): Boolean =
                accepts && super.requestFocus(direction, previouslyFocusedRect)
        }.apply { isFocusableInTouchMode = true }
        rows.addView(first, LinearLayout.LayoutParams(200, 40))
        rows.addView(second, LinearLayout.LayoutParams(200, 40))
        page.addView(rows)
        activity.setContentView(page)
        page.measure(
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY)
        )
        page.layout(0, 0, 200, 160)
        assertTrue(first.requestFocus())
        assertFalse(page.canScrollVertically(1))
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
        assertFalse(page.pageStep(down))
        assertSame(first, page.findFocus())
        accepts = true
        assertTrue(page.pageStep(down))
        assertSame(second, page.findFocus())
    }
}
