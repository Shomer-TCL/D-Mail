package com.shomer.email.dpad

import android.graphics.Rect
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/*
 * Key handling shared by the screens for keypad phones such as the TCL Flip 2 (keys only, no touch).
 * Number keys are not used here on purpose: the message list already uses them for T9.
 */

/** Centre, Enter and keypad Enter are all the phone's OK key. */
fun isOk(keyCode: Int) = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
    keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

/**
 * OK on the focused view of a screen: a short press clicks when the key is released; a held press runs the view's
 * long-click once, on the first key repeat, and its release then does nothing. Text fields and views that can't be
 * clicked keep the platform's handling. A release whose press was never seen here (e.g. the press closed a dialog)
 * never clicks.
 */
class OkHold {
    private var pressed = false
    private var held = false

    fun handle(event: KeyEvent, focused: View?): Boolean {
        if (!isOk(event.keyCode)) {
            return false
        }

        val handles = focused != null && focused !is EditText && focused.isEnabled && (focused.isClickable || focused.isLongClickable)
        if (!handles) {
            if (event.action == KeyEvent.ACTION_UP) {
                pressed = false
                held = false
            }
            return false
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    pressed = true
                    held = false
                } else if (pressed && !held) {
                    held = true
                    focused!!.performLongClick()
                }
                return true
            }

            KeyEvent.ACTION_UP -> {
                val click = pressed && !held && !event.isCanceled
                pressed = false
                held = false
                if (click) {
                    focused!!.performClick()
                }
                return true
            }
        }
        return false
    }
}

/**
 * Up/Down (key down events) in a one-column vertical list: the focus moves exactly one row. The row is first scrolled
 * fully inside the padding by the exact amount, without animation, so a held arrow can't race ahead of the scrolling
 * and nothing creeps. A row not laid out yet is scrolled in at the edge it comes from, then focused. Returns false
 * for other keys, at either end and when no row has the focus, so the platform moves on to the buttons around the list.
 */
fun RecyclerView.stepRow(event: KeyEvent): Boolean {
    val delta = when (event.keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> -1
        KeyEvent.KEYCODE_DPAD_DOWN -> 1
        else -> return false
    }
    val manager = layoutManager as? LinearLayoutManager ?: return false
    if (event.action != KeyEvent.ACTION_DOWN || manager.orientation != RecyclerView.VERTICAL) {
        return false
    }

    val focusedRow = findFocus()?.let { findContainingItemView(it) } ?: return false
    val current = getChildAdapterPosition(focusedRow)
    val target = current + delta
    if (current == RecyclerView.NO_POSITION || target !in 0 until (adapter?.itemCount ?: 0)) {
        return false
    }

    val top = paddingTop
    val bottom = height - paddingBottom
    val row = findViewHolderForAdapterPosition(target)?.itemView
    if (row != null) {
        when {
            row.bottom > bottom -> scrollBy(0, row.bottom - bottom)
            row.top < top -> scrollBy(0, row.top - top)
        }
        row.requestFocus()
        return true
    }

    // offsets are measured from the top padding
    val offset = if (delta < 0) 0 else (bottom - top - focusedRow.height).coerceAtLeast(0)
    manager.scrollToPositionWithOffset(target, offset)
    // runs after the layout the scroll asked for
    post { findViewHolderForAdapterPosition(target)?.itemView?.requestFocus() }
    return true
}

private const val PAGE_STEP_DP = 60

/**
 * Up/Down on a reading page (a ScrollView). The next focusable view that way takes the focus if it is on screen or
 * within one step of it; otherwise the page scrolls one fixed step (the scroll view clamps at top and bottom). When
 * the focused view has scrolled out of sight, the focus goes to a view on screen, or to the page itself, so OK never
 * acts on something that can't be seen. Returns false for other keys, when the focus is elsewhere and when nothing
 * moved.
 */
fun ViewGroup.pageStep(event: KeyEvent): Boolean {
    val up = event.keyCode == KeyEvent.KEYCODE_DPAD_UP
    if (event.action != KeyEvent.ACTION_DOWN || (!up && event.keyCode != KeyEvent.KEYCODE_DPAD_DOWN) || !hasFocus()) {
        return false
    }

    val step = (PAGE_STEP_DP * resources.displayMetrics.density).roundToInt()
    val direction = if (up) View.FOCUS_UP else View.FOCUS_DOWN
    val focused = findFocus()?.takeIf { it !== this }
    val next = FocusFinder.getInstance().findNextFocus(this, focused, direction)?.takeIf { it !== this }
    if (next != null && gapTo(next, up) <= step) {
        next.requestFocus(direction)
        return true
    }

    val before = scrollY
    scrollBy(0, if (up) -step else step)
    if (scrollY == before) {
        return false
    }

    if (focused != null && (gapTo(focused, true) >= 0 || gapTo(focused, false) >= 0)) {
        // a ScrollView only hands the focus to a child that is on screen, else keeps it itself
        requestFocus(direction)
    }
    return true
}

/** How far [view] lies beyond the visible part of this page, above it ([above]) or below it; <= 0 when it reaches in. */
private fun ViewGroup.gapTo(view: View, above: Boolean): Int {
    val rect = Rect()
    view.getDrawingRect(rect)
    offsetDescendantRectToMyCoords(view, rect)
    val visibleTop = scrollY + paddingTop
    val visibleBottom = scrollY + height - paddingBottom
    return if (above) visibleTop - rect.bottom else rect.top - visibleBottom
}
