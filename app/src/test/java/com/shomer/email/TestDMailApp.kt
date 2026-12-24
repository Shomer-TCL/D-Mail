package com.shomer.email

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.work.Configuration
import androidx.work.WorkManager
import com.shomer.email.notify.Notifier
import java.util.concurrent.Executor

/** Robolectric uses this instead of DMailApp (same name with "Test" in front): WorkManager set up first. */
class TestDMailApp : Application() {
    override fun onCreate() {
        super.onCreate()
        com.shomer.email.ui.TclMenuBar.install(this)
        FakeAndroidKeyStore.install()
        // static, so it survives from one test to the next
        runCatching { WorkManager.initialize(this, Configuration.Builder().setExecutor(Executor { it.run() }).build()) }
        AppCompatDelegate.setDefaultNightMode(Settings.nightMode(this))
        Notifier.init(this)
    }
}
