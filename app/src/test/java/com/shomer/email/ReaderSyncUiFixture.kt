package com.shomer.email

import android.app.Dialog
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.ui.ReadActivity
import org.robolectric.shadows.ShadowDialog

/** Wait for actual cache delivery instead of assuming that setup or a key
 * event synchronously publishes the selected message. */
internal fun awaitReaderSubject(activity: ReadActivity, subject: String) {
    val text = activity.findViewById<TextView>(R.id.readSubject)
    awaitSyncUi("Reader did not bind $subject", {
        "subject=${text.text}, meta=${activity.findViewById<TextView>(R.id.readMeta).text}, finish=${activity.isFinishing}"
    }) { text.text.toString() == subject }
}

/** Actions now refresh exact cached metadata on IO. A previous dialog, even a
 * menu with the same title, must never satisfy this wait. */
internal fun awaitNewReaderMenu(prior: Dialog?): AlertDialog {
    awaitSyncUi("Reader Actions did not open a new visible menu") {
        val latest = ShadowDialog.getLatestDialog()
        latest !== prior && latest is AlertDialog && latest.isShowing && latest.listView?.adapter != null
    }
    return ShadowDialog.getLatestDialog() as AlertDialog
}
