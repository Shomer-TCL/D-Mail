package com.shomer.email.ui

import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.shomer.email.R
import com.shomer.email.mail.SentCopy
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object SentCopyRecovery {
    fun show(activity: AppCompatActivity, accountId: String) {
        val ctx = activity.applicationContext
        activity.lifecycleScope.launch {
            val copies = loadForStartedSentCopyOwner(activity, { activity.isFinishing || activity.isDestroyed }) {
                withContext(Dispatchers.IO) { SentCopy.localCopies(ctx, accountId) }
            } ?: return@launch
            if (copies.isEmpty()) {
                Toast.makeText(activity, R.string.sent_copy_none, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val choices = copies.map {
                val subject = it.subject.ifBlank { activity.getString(R.string.draft_sync_no_subject) }
                val date = DateFormat.getDateTimeInstance().format(Date(it.lastModified))
                val status = activity.getString(if (it.failed) R.string.sent_local_failed else R.string.sent_local_waiting)
                "$subject\n$date · $status"
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.sent_manage_copies)
                .setItems(choices.toTypedArray()) { _, which ->
                    val selected = copies[which]
                    AlertDialog.Builder(activity)
                        .setTitle(R.string.sent_local_discard)
                        .setMessage(activity.getString(R.string.sent_local_confirm, choices[which]))
                        .setPositiveButton(R.string.sent_local_discard_copy) { _, _ ->
                            activity.lifecycleScope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    SentCopy.discardLocalCopy(ctx, accountId, selected)
                                }
                                val message = when (result) {
                                    SentCopy.Discard.REMOVED -> R.string.sent_local_removed
                                    SentCopy.Discard.CHANGED -> R.string.sent_local_changed
                                    SentCopy.Discard.BUSY -> R.string.sent_local_busy
                                    SentCopy.Discard.FAILED -> R.string.action_failed
                                }
                                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                                show(activity, accountId)
                            }
                        }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> show(activity, accountId) }
                        .showWithSoftKeys()
                }
                .setNeutralButton(R.string.sent_copy_retry) { _, _ ->
                    activity.lifecycleScope.launch {
                        val scheduled = withContext(Dispatchers.IO) {
                            runCatching { SentCopy.retryFailed(ctx, accountId) }.isSuccess
                        }
                        Toast.makeText(activity,
                            if (scheduled) R.string.sent_copy_retry_queued else R.string.action_failed,
                            Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .showWithSoftKeys()
        }
    }
}

/** The same uninterrupted foreground visit owns either the empty or populated result. */
internal suspend fun <T : Any> loadForStartedSentCopyOwner(
    owner: LifecycleOwner,
    isEnding: () -> Boolean,
    load: suspend () -> T
): T? {
    val lifecycle = owner.lifecycle
    if (isEnding() || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return null
    var stopped = false
    val observer = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) { stopped = true }
        override fun onDestroy(owner: LifecycleOwner) { stopped = true }
    }
    lifecycle.addObserver(observer)
    return try {
        val result = load()
        result.takeIf { !stopped && !isEnding() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
    } finally {
        lifecycle.removeObserver(observer)
    }
}
