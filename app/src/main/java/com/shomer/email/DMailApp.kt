package com.shomer.email

import android.app.Application
import android.app.Activity
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate
import com.shomer.email.notify.Notifier
import com.shomer.email.notify.MailIdleService
import com.shomer.email.mail.AutoRefreshScheduler

class DMailApp : Application() {
    override fun onCreate() {
        super.onCreate()
        com.shomer.email.ui.TclMenuBar.install(this)
        AppCompatDelegate.setDefaultNightMode(Settings.nightMode(this))
        Notifier.init(this)
        AutoRefreshScheduler.configure(this)
        // A visible app reopening can restore opt-in push after a process death and
        // enqueue a stale check. Application creation by a worker does not start push.
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            private var entered = false
            override fun onActivityStarted(activity: Activity) {
                if (started++ == 0) {
                    entered = true
                    AutoRefreshScheduler.foreground(this@DMailApp)
                }
            }
            override fun onActivityResumed(activity: Activity) {
                // LauncherActivity can finish before the asynchronous account check. A
                // subsequent visible destination gets its own chance to start opt-in push.
                if (entered || (Settings.notifyDeliveryMode(activity) == "push" &&
                        Settings.notifyMode(activity) != "off" && !MailIdleService.isRunning())) {
                    entered = false
                    Notifier.applyDeliverySettings(activity, fromVisibleUi = true)
                }
            }
            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0) AutoRefreshScheduler.background(this@DMailApp)
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        runCatching { com.shomer.email.mail.PendingMail.startRepair(this) }
        runCatching { com.shomer.email.mail.SeenSync.repair(this) }
        // The in-app updater is gone (the phone's own updater handles updates);
        // clear any update APK an older version left behind.
        runCatching { java.io.File(getExternalFilesDir(null), "update.apk").delete() }
    }
}
