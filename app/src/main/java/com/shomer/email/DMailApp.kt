package com.shomer.email

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.shomer.email.notify.Notifier

class DMailApp : Application() {
    override fun onCreate() {
        super.onCreate()
        com.shomer.email.ui.TclMenuBar.install(this)
        AppCompatDelegate.setDefaultNightMode(Settings.nightMode(this))
        Notifier.init(this)
        runCatching { com.shomer.email.mail.PendingMail.startRepair(this) }
        // The in-app updater is gone (the phone's own updater handles updates);
        // clear any update APK an older version left behind.
        runCatching { java.io.File(getExternalFilesDir(null), "update.apk").delete() }
    }
}
