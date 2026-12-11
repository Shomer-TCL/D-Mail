package com.shomer.email

import android.app.Activity
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.Button
import android.widget.LinearLayout
import com.shomer.email.db.MailDb
import com.shomer.email.dpad.OkHold
import com.shomer.email.ui.MessageAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi")
class InboxKeypadTest {
    @Test fun mailIdentitySurvivesReorderButNotMailboxReplacement() {
        val adapter = MessageAdapter(CoroutineScope(SupervisorJob()), {}, {})
        val a = row(1, 4)
        val b = row(2, 4)
        adapter.submit(listOf(a, b))
        val aId = adapter.getItemId(0)
        val bId = adapter.getItemId(1)
        adapter.submit(listOf(b, a.copy(seen = true)))
        assertEquals(bId, adapter.getItemId(0))
        assertEquals(aId, adapter.getItemId(1))
        adapter.submit(listOf(row(1, 5)))
        assertNotEquals(aId, adapter.getItemId(0))
    }

    @Test fun sameViewReboundToDifferentRowCannotReceiveOkRelease() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val button = Button(activity)
        activity.setContentView(LinearLayout(activity).apply { addView(button) })
        var clicks = 0
        button.setOnClickListener { clicks++ }
        val ok = OkHold()
        val down = SystemClock.uptimeMillis()
        ok.handle(key(down, KeyEvent.ACTION_DOWN), button, 2)
        ok.handle(key(down, KeyEvent.ACTION_UP), button, 9)
        assertEquals(0, clicks)
        ok.handle(key(down + 1, KeyEvent.ACTION_DOWN), button, 9)
        ok.handle(key(down + 1, KeyEvent.ACTION_UP), button, 9)
        assertEquals(1, clicks)
    }

    @Test fun holdActuatesOnceAndWindowResetDropsOldUp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val button = Button(activity)
        activity.setContentView(LinearLayout(activity).apply { addView(button) })
        var actions = 0
        var clicks = 0
        button.setOnLongClickListener { actions++; true }
        button.setOnClickListener { clicks++ }
        val ok = OkHold()
        val down = SystemClock.uptimeMillis()
        ok.handle(key(down, KeyEvent.ACTION_DOWN), button, 3)
        ok.handle(key(down, KeyEvent.ACTION_DOWN, 1), button, 3)
        ok.handle(key(down, KeyEvent.ACTION_DOWN, 2), button, 3)
        ok.handle(key(down, KeyEvent.ACTION_UP), button, 3)
        assertEquals(1, actions)
        ok.handle(key(down + 1, KeyEvent.ACTION_DOWN), button, 3)
        ok.reset()
        ok.handle(key(down + 1, KeyEvent.ACTION_UP), button, 3)
        assertEquals(0, clicks)
    }

    private fun key(at: Long, action: Int, repeat: Int = 0) =
        KeyEvent(at, at + repeat, action, KeyEvent.KEYCODE_DPAD_CENTER, repeat)

    private fun row(uid: Long, generation: Long) = MailDb.CachedMessage(
        "account", "INBOX", uid, "Test", "example@example.test", "mail", 10,
        false, false, false, null, null, 0, false, null, uidValidity = generation
    )
}
