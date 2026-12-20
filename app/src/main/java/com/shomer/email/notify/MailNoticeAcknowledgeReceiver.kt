package com.shomer.email.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Notification shade dismissal; receives only this app's explicit immutable PendingIntent. */
class MailNoticeAcknowledgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        Notifier.acknowledgeAsync(context, intent, "dismiss", result::finish)
    }
}
