package com.shomer.email.ui

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.shomer.email.R
import com.shomer.email.dpad.OkHold
import com.shomer.email.input.SoftKeys

/**
 * Adds an optional soft-key hint bar (small labels bottom-left / bottom-right)
 * and dispatches the resolved soft-key codes to per-screen actions. Only the
 * two resolved codes are intercepted — every other key behaves normally.
 *
 * Every screen keeps the same order: its main action (Compose, Reply, Send, Save)
 * on the RIGHT soft key, the secondary one (Folders, Actions, Attach, Back) on the LEFT.
 */
open class SoftKeyActivity : ScaledActivity() {

    private var leftAction: (() -> Unit)? = null
    private var rightAction: (() -> Unit)? = null
    private var bar: View? = null
    /** Compose Send is intentionally the only action that needs a fresh, complete press. */
    protected open val rightSoftKeyOnRelease = false
    private data class SoftPress(val code: Int, val downTime: Long, val deviceId: Int)
    private var rightPress: SoftPress? = null

    /**
     * True for a screen where OK clicks on release and a held OK runs the focused row's long-click once (its actions).
     * Reading (the message view keeps OK for links) and Compose (hold OK to record) keep it false.
     */
    protected open val okClicksOnRelease = false
    private val okHold = OkHold()
    protected open fun focusedRowIdentity(view: View?): Long? = null
    protected data class OkActivation(val token: Long?, val allowed: Boolean = true)
    protected open fun focusedOkActivation(view: View?) = OkActivation(focusedRowIdentity(view))

    protected fun cancelOkActivation() = okHold.reset()

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            okHold.reset()
            rightPress = null
        }
    }

    override fun setContentView(layoutResID: Int) {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val content = layoutInflater.inflate(layoutResID, root, false)
        root.addView(
            content,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        val b = layoutInflater.inflate(R.layout.softkey_bar, root, false)
        b.visibility = View.GONE
        root.addView(b)
        bar = b
        super.setContentView(root)
    }

    /** Call after setContentView. Null label+action hides that side. */
    protected fun setSoftKeys(
        leftLabel: String?, left: (() -> Unit)?,
        rightLabel: String? = null, right: (() -> Unit)? = null
    ) {
        rightPress = null
        leftAction = left
        rightAction = right
        bar?.findViewById<TextView>(R.id.softLeftLabel)?.text = leftLabel ?: ""
        bar?.findViewById<TextView>(R.id.softRightLabel)?.text = rightLabel ?: ""
        updateBar()
    }

    /** Informational center caption for the actual focused keypad action. */
    protected fun setCenterHint(label: String?) {
        bar?.findViewById<TextView>(R.id.softCenterLabel)?.apply {
            text = label?.let { "OK: $it" }.orEmpty()
            visibility = if (label.isNullOrBlank()) View.GONE else View.VISIBLE
        }
    }

    protected fun refreshSoftKeyBar() = updateBar()

    private fun updateBar() {
        val b = bar ?: return
        val enabled = SoftKeys.resolve(this) != null
        b.visibility =
            if (enabled && (leftAction != null || rightAction != null)) View.VISIBLE
            else View.GONE
    }

    override fun onPause() {
        okHold.reset()
        rightPress = null
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        updateBar() // picks up settings changes without recreating
    }

    /**
     * Intercept BEFORE the focused view sees the event. Activity.onKeyDown
     * only fires when no child consumed the key — a focused, scrolling
     * WebView consumes keys, which made soft keys dead while reading a
     * message. dispatchKeyEvent runs first, so soft keys now work no matter
     * which view has focus. Only the two resolved codes are touched; every
     * other key passes straight through.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keys = SoftKeys.resolve(this)
        if (rightSoftKeyOnRelease) {
            if (keys != null && event.keyCode == keys.second && rightAction != null) {
                val press = SoftPress(event.keyCode, event.downTime, event.deviceId)
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                        rightPress = press.takeUnless { event.isCanceled }
                    } else rightPress = null // A hold is not a send gesture.
                    KeyEvent.ACTION_UP -> {
                        val armed = rightPress == press
                        rightPress = null
                        if (armed && !event.isCanceled) rightAction?.invoke()
                    }
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) rightPress = null
        }
        if (keys != null) {
            val action: (() -> Unit)? = when (event.keyCode) {
                keys.first -> leftAction
                keys.second -> rightAction
                else -> null
            }
            if (action != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) action()
                return true // consume DOWN and UP so nothing else reacts
            }
        }
        if (okClicksOnRelease && com.shomer.email.dpad.isOk(event.keyCode)) {
            val focused = currentFocus
            val activation = focusedOkActivation(focused)
            if (okHold.handle(event, focused, activation.token, activation.allowed)) return true
        }
        return super.dispatchKeyEvent(event)
    }
}
