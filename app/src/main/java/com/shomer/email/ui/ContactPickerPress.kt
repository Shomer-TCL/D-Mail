package com.shomer.email.ui

import android.view.KeyEvent
import com.shomer.email.contacts.ContactEmails

/** Owns the paired OK press even after navigation invalidates the selected contact. */
internal class ContactPickerPress {
    private data class Down(
        val code: Int,
        val device: Int,
        val time: Long,
        var entry: ContactEmails.Entry?
    )

    private var down: Down? = null
    val ownsKey: Boolean get() = down != null

    fun reset() { down = null }

    fun invalidate() { down?.entry = null }

    fun handle(event: KeyEvent, entry: ContactEmails.Entry?): ContactEmails.Entry? {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    down = Down(event.keyCode, event.deviceId, event.downTime, entry.takeUnless { event.isCanceled })
                } else if (event.isCanceled || down?.entry != entry) {
                    invalidate()
                }
            }
            KeyEvent.ACTION_UP -> {
                val original = down ?: return null
                if (original.code != event.keyCode || original.device != event.deviceId ||
                    original.time != event.downTime
                ) {
                    invalidate()
                    return null
                }
                down = null
                return original.entry?.takeIf { !event.isCanceled && it == entry }
            }
        }
        return null
    }
}
