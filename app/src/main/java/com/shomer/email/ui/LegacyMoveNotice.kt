package com.shomer.email.ui

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.shomer.email.R
import com.shomer.email.mail.LegacyMove

internal object LegacyMoveNotice {
    fun show(activity: AppCompatActivity, state: LegacyMove.State) {
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity).setTitle(R.string.mailbox_move_interrupted)
            .setMessage(when (state) {
                LegacyMove.State.CHECK_DESTINATION -> R.string.mailbox_move_uncertain
                LegacyMove.State.COPY_CONFIRMED -> R.string.mailbox_move_copied
                LegacyMove.State.JOURNAL_UNAVAILABLE -> R.string.mailbox_move_journal_unavailable
                LegacyMove.State.BUSY -> R.string.mailbox_change_busy
            })
            .setPositiveButton(android.R.string.ok, null)
            .showWithSoftKeys()
    }
}
