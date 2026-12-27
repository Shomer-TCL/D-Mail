package com.shomer.email.ui

import android.content.DialogInterface
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.input.SoftKeys

private sealed interface DialogSoftTarget {
    data class Cancel(val button: Button) : DialogSoftTarget
    data class Choice(val list: ListView, val row: View, val position: Int, val id: Long) : DialogSoftTarget
}

private data class DialogSoftPress(
    val key: Int,
    val device: Int,
    val source: Int,
    val downTime: Long,
    val target: DialogSoftTarget
)

/** Cancel or choose a focused list row; never turn a right soft key into blanket confirmation. */
internal fun AlertDialog.Builder.showWithSoftKeys(): AlertDialog = show().also { it.wireSoftKeys() }

/** The same soft keys for a dialog built with create(); call after show(). */
internal fun AlertDialog.wireSoftKeys(): AlertDialog {
    val dialog = this
    val keys = SoftKeys.resolve(dialog.context) ?: return dialog
    val decor = dialog.window?.decorView ?: return dialog
    var armed: DialogSoftPress? = null

    fun target(key: Int): DialogSoftTarget? {
        if (!dialog.isShowing || !decor.hasWindowFocus()) return null
        if (key == keys.first) {
            val button = dialog.getButton(DialogInterface.BUTTON_NEGATIVE) ?: return null
            return if (button.isShown && button.isEnabled) DialogSoftTarget.Cancel(button) else null
        }
        val list = dialog.listView ?: return null
        if (!list.hasFocus() || !list.isShown) return null
        val position = list.selectedItemPosition
        val adapter = list.adapter ?: return null
        if (position !in 0 until adapter.count || !adapter.isEnabled(position)) return null
        val row = list.selectedView ?: return null
        if (!row.isShown || !row.isEnabled) return null
        return DialogSoftTarget.Choice(list, row, position, adapter.getItemId(position))
    }

    decor.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
        if (!focused) armed = null
    }
    dialog.setOnKeyListener { _, key, event ->
        if (key != keys.first && key != keys.second) {
            if (event.action == KeyEvent.ACTION_DOWN) armed = null
            return@setOnKeyListener false
        }
        val current = target(key)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                armed = if (event.repeatCount == 0 && !event.isCanceled && current != null)
                    DialogSoftPress(key, event.deviceId, event.source, event.downTime, current)
                else null
                current != null
            }
            KeyEvent.ACTION_UP -> {
                val press = armed
                armed = null
                if (!event.isCanceled && current != null &&
                    press == DialogSoftPress(key, event.deviceId, event.source, event.downTime, current)) {
                    when (current) {
                        is DialogSoftTarget.Cancel -> current.button.performClick()
                        is DialogSoftTarget.Choice -> current.list.performItemClick(current.row, current.position, current.id)
                    }
                }
                current != null || press != null
            }
            else -> false
        }
    }
    return dialog
}

/** This one confirmation intentionally reverses the usual soft-key actions. */
internal fun AlertDialog.wireSendConfirmationKeys() {
    val keys = SoftKeys.resolve(context)
    val decor = window?.decorView ?: return
    val send = getButton(DialogInterface.BUTTON_NEGATIVE)
    val back = getButton(DialogInterface.BUTTON_POSITIVE)
    data class Press(val key: Int, val device: Int, val source: Int, val downTime: Long, val button: Button)
    var armed: Press? = null
    decor.viewTreeObserver.addOnWindowFocusChangeListener { if (!it) armed = null }
    setOnKeyListener { _, key, event ->
        val button = when {
            key == keys?.first -> send
            key == keys?.second -> back
            com.shomer.email.dpad.isOk(key) -> if (back.hasFocus()) back else send
            else -> null
        }
        if (button == null) {
            if (event.action == KeyEvent.ACTION_DOWN) armed = null
            return@setOnKeyListener false
        }
        val current = Press(key, event.deviceId, event.source, event.downTime, button)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> armed = current.takeIf {
                event.repeatCount == 0 && !event.isCanceled && isShowing && button.isEnabled
            }
            KeyEvent.ACTION_UP -> {
                val accepted = armed == current
                armed = null
                if (accepted && !event.isCanceled && isShowing && button.isEnabled) button.performClick()
            }
        }
        true // Never pass unmatched/repeated soft-key or OK events into another click path.
    }
}

/** Only genuine compose omissions: Left Cancel, Right Continue, Continue default.
 * No blanket mapping for other confirmations. */
internal fun AlertDialog.wireExplicitConfirmationKeys(focusPositive: Boolean) {
    val keys = SoftKeys.resolve(context)
    val decor = window?.decorView ?: return
    val cancel = getButton(DialogInterface.BUTTON_NEGATIVE)
    val proceed = getButton(DialogInterface.BUTTON_POSITIVE)
    // Physical button order remains Left Cancel / Right Continue even for
    // an RTL message; text directions remain independent.
    (cancel.parent as? View)?.layoutDirection = View.LAYOUT_DIRECTION_LTR
    val default = if (focusPositive) proceed else cancel
    default.isFocusableInTouchMode = true
    default.requestFocus()
    data class Press(val key: Int, val device: Int, val source: Int, val time: Long, val button: Button)
    var armed: Press? = null
    decor.viewTreeObserver.addOnWindowFocusChangeListener { if (!it) armed = null }
    setOnKeyListener { _, key, event ->
        val button = when {
            key == keys?.first -> cancel
            key == keys?.second -> proceed
            com.shomer.email.dpad.isOk(key) -> if (cancel.hasFocus()) cancel else proceed
            else -> null
        }
        if (button == null) {
            if (event.action == KeyEvent.ACTION_DOWN) armed = null
            return@setOnKeyListener false
        }
        val current = Press(key, event.deviceId, event.source, event.downTime, button)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> armed = current.takeIf { event.repeatCount == 0 &&
                !event.isCanceled && isShowing && decor.hasWindowFocus() && button.isShown && button.isEnabled }
            KeyEvent.ACTION_UP -> {
                val accepted = armed == current
                armed = null
                if (accepted && !event.isCanceled && isShowing && decor.hasWindowFocus() &&
                    button.isShown && button.isEnabled) button.performClick()
            }
        }
        true
    }
}
