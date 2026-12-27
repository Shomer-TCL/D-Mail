package com.shomer.email

import android.os.Looper
import com.shomer.email.ui.ComposeActivity
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

/** Wait for the real worker admission, not an arbitrary UI delay. */
internal fun ActivityController<ComposeActivity>.awaitComposer(): ActivityController<ComposeActivity> {
    awaitComposeCondition("Composer admission did not complete") { get().composerReady || get().isFinishing }
    return this
}

internal fun awaitComposeCondition(message: String, ready: () -> Boolean) {
    repeat(1200) {
        shadowOf(Looper.getMainLooper()).idle()
        if (ready()) return
        Thread.sleep(5L)
    }
    assertTrue(message, ready())
}
