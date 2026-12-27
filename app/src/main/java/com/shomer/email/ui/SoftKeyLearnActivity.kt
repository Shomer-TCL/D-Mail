package com.shomer.email.ui

import android.os.Bundle
import android.view.KeyEvent
import android.widget.Button
import android.widget.TextView
import com.shomer.email.R
import com.shomer.email.input.SoftKeys

/**
 * Two-step soft-key capture. Extends ScaledActivity (NOT SoftKeyActivity) so
 * already-configured soft keys aren't intercepted while relearning.
 *
 * Any recognized/standard key (dpad, numbers, letters, volume, back, …) is
 * treated as that normal key and never captured — a hint explains and the
 * key keeps working (dpad still moves focus, back still exits).
 */
class SoftKeyLearnActivity : ScaledActivity() {

    private data class Press(val code: Int, val device: Int, val source: Int, val downTime: Long)
    private var pressed: Press? = null
    private var leftCode: Int = 0
    private var rightCode: Int = 0
    private lateinit var step: TextView
    private lateinit var explanation: TextView
    private lateinit var prompt: TextView
    private lateinit var captured: TextView
    private lateinit var hint: TextView
    private lateinit var saveButton: Button
    private lateinit var softLeft: TextView
    private lateinit var softRight: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_softkey_learn)
        softLeft = findViewById(R.id.softLeftLabel)
        softRight = findViewById(R.id.softRightLabel)
        step = findViewById(R.id.learnStep)
        explanation = findViewById(R.id.learnExplanation)
        prompt = findViewById(R.id.learnPrompt)
        captured = findViewById(R.id.learnCaptured)
        hint = findViewById(R.id.learnHint)
        saveButton = findViewById(R.id.learnSave)
        leftCode = savedInstanceState?.getInt("learnedLeft") ?: 0
        rightCode = savedInstanceState?.getInt("learnedRight") ?: 0
        saveButton.setOnClickListener {
            if (leftCode == 0 || rightCode == 0 || leftCode == rightCode) return@setOnClickListener
            SoftKeys.setCustomCodes(this, leftCode, rightCode)
            SoftKeys.setMode(this, "custom")
            finish()
        }
        findViewById<Button>(R.id.learnCancel).setOnClickListener { finish() }
        renderCapture()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("learnedLeft", leftCode)
        outState.putInt("learnedRight", rightCode)
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) pressed = null
    }

    override fun onPause() {
        pressed = null
        super.onPause()
    }

    private fun renderCapture() {
        captured.text = when {
            rightCode != 0 -> getString(R.string.learn_ux_both_recorded)
            leftCode != 0 -> getString(R.string.learn_ux_left_recorded)
            else -> getString(R.string.learn_ux_waiting)
        }
        prompt.text = getString(when {
            rightCode != 0 -> R.string.learn_done
            leftCode != 0 -> R.string.learn_press_right
            else -> R.string.learn_press_left
        })
        step.setText(when {
            rightCode != 0 -> R.string.learn_ux_ready
            leftCode != 0 -> R.string.learn_ux_step_two
            else -> R.string.learn_ux_step_one
        })
        explanation.setText(when {
            rightCode != 0 -> R.string.learn_ux_save_help
            leftCode != 0 -> R.string.learn_ux_right_help
            else -> R.string.learn_ux_left_help
        })
        saveButton.isEnabled = leftCode != 0 && rightCode != 0
        saveButton.visibility = if (saveButton.isEnabled) android.view.View.VISIBLE else android.view.View.GONE
        updateBar()
    }

    /**
     * The bar shows which soft key to press next; once both are captured the
     * just-learned keys become Retry (left) and Save (right).
     */
    private fun updateBar() {
        when {
            leftCode == 0 -> { softLeft.text = getString(R.string.learn_soft_press); softRight.text = "" }
            rightCode == 0 -> { softLeft.text = ""; softRight.text = getString(R.string.learn_soft_press) }
            else -> { softLeft.text = getString(R.string.learn_soft_retry); softRight.text = getString(R.string.learn_save) }
        }
    }

    private fun restart() {
        leftCode = 0
        rightCode = 0
        hint.text = ""
        renderCapture()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Reserved keys stay 100% normal — show a hint, then let the system
        // handle them (dpad navigates, back exits, volume changes volume…).
        if (SoftKeys.isReserved(keyCode)) {
            if (event?.repeatCount == 0) pressed = null
            if (keyCode != KeyEvent.KEYCODE_BACK &&
                keyCode != KeyEvent.KEYCODE_DPAD_UP &&
                keyCode != KeyEvent.KEYCODE_DPAD_DOWN &&
                keyCode != KeyEvent.KEYCODE_DPAD_LEFT &&
                keyCode != KeyEvent.KEYCODE_DPAD_RIGHT &&
                keyCode != KeyEvent.KEYCODE_DPAD_CENTER &&
                keyCode != KeyEvent.KEYCODE_ENTER
            ) {
                hint.text = getString(R.string.learn_ux_reserved)
            }
            return super.onKeyDown(keyCode, event)
        }

        if (event?.repeatCount == 0 && !event.isCanceled) {
            pressed = Press(keyCode, event.deviceId, event.source, event.downTime)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (SoftKeys.isReserved(keyCode)) return super.onKeyUp(keyCode, event)
        if (event == null) return true
        val up = Press(keyCode, event.deviceId, event.source, event.downTime)
        if (pressed != up) return true
        pressed = null
        if (event.isCanceled) return true
        // The press that captured Right ends here; a distinct second press saves.
        if (leftCode != 0 && rightCode != 0) {
            when (keyCode) {
                leftCode -> restart()
                rightCode -> saveButton.performClick()
            }
            return true
        }

        // Non-reserved: capture.
        if (leftCode == 0) {
            leftCode = keyCode
            hint.text = ""
            renderCapture()
        } else if (rightCode == 0) {
            if (keyCode == leftCode) {
                hint.text = getString(R.string.learn_same_key)
                return true
            }
            rightCode = keyCode
            hint.text = ""
            renderCapture()
            saveButton.requestFocus()
        }
        return true
    }
}
