package com.shomer.email

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.widget.EditText
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.HoldToRecord
import com.shomer.email.ui.VoiceCapture
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class HoldToRecordTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val audio = Manifest.permission.RECORD_AUDIO

    private fun key(action: Int, down: Long = 100L, offset: Long = 0L, repeat: Int = 0, device: Int = 9,
        flags: Int = 0, code: Int = KeyEvent.KEYCODE_DPAD_CENTER) =
        KeyEvent(down, down + offset, action, code, repeat, 0, device, 0, flags)

    @Test fun shortCenterTapInComposerDoesNotRequestPermission() {
        assumeTrue(FlavorConfig.ATTACHMENTS)
        shadowOf(context).denyPermissions(audio)
        val id = "voice-account"
        AccountStore.save(context, MailAccount(id, "", "voice@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        val controller = Robolectric.buildActivity(ComposeActivity::class.java,
            Intent(context, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id)).setup().awaitComposer()
        val activity = controller.get()
        val body = activity.findViewById<EditText>(R.id.composeBody)
        assertTrue(body.requestFocus())
        activity.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN))
        activity.dispatchKeyEvent(key(KeyEvent.ACTION_UP, offset = 90L))
        assertNull(shadowOf(activity).lastRequestedPermission)

        activity.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, down = 300L))
        activity.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, down = 300L, offset = 500L, repeat = 1))
        assertArrayEquals(arrayOf(audio), shadowOf(activity).lastRequestedPermission.requestedPermissions)
        controller.pause().stop().destroy()
    }

    private class FakeRecorder(private val fail: Boolean = false) : VoiceCapture {
        var file: File? = null
        var limit = 0
        var onLimit: (() -> Unit)? = null
        var stops = 0
        var releases = 0
        override fun start(file: File, limitMs: Int, onLimit: () -> Unit) {
            this.file = file
            limit = limitMs
            this.onLimit = onLimit
            file.writeText("synthetic data")
            if (fail) error("prepare failed")
        }
        override fun stop() { stops++ }
        override fun release() { releases++ }
    }

    private fun runCapture(fake: FakeRecorder = FakeRecorder(),
        scenario: (HoldToRecord, FakeRecorder, MutableList<File>, EditText) -> Unit) {
        shadowOf(context).grantPermissions(audio)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val field = EditText(activity)
        activity.setContentView(field)
        assertTrue(field.requestFocus())
        val attached = mutableListOf<File>()
        val capture = HoldToRecord(activity, { field }, { fake }) { path, mime, _ ->
            assertEquals("audio/mp4", mime)
            attached.add(File(path))
        }
        try {
            scenario(capture, fake, attached, field)
        } finally {
            capture.cancel()
            attached.forEach { it.delete() }
            controller.pause().stop().destroy()
        }
    }

    private fun HoldToRecord.hold() {
        dispatch(key(KeyEvent.ACTION_DOWN))
        dispatch(key(KeyEvent.ACTION_DOWN, offset = 500L, repeat = 1))
    }

    @Test fun authenticReleaseAttachesOneVoiceNote() = runCapture { recorder, fake, attached, _ ->
        // A delayed repeat with no original DOWN doesn't start anything.
        recorder.dispatch(key(KeyEvent.ACTION_DOWN, offset = 500L, repeat = 1))
        assertNull(fake.file)
        recorder.hold()
        recorder.dispatch(key(KeyEvent.ACTION_UP, offset = 600L))
        recorder.dispatch(key(KeyEvent.ACTION_UP, offset = 650L))
        assertEquals(fake.file, attached.single())
        assertEquals(1, fake.stops)
        assertEquals(1, fake.releases)
        assertEquals(30_000, fake.limit)
    }

    @Test fun canceledForeignOrStaleReleaseDiscardsAudio() {
        for (event in listOf(
            key(KeyEvent.ACTION_UP, offset = 600L, flags = KeyEvent.FLAG_CANCELED),
            key(KeyEvent.ACTION_UP, offset = 600L, device = 10),
            key(KeyEvent.ACTION_UP, down = 99L, offset = 600L),
            key(KeyEvent.ACTION_UP, offset = 450L)
        )) runCapture { recorder, fake, attached, _ ->
            recorder.hold()
            recorder.dispatch(event)
            recorder.dispatch(key(KeyEvent.ACTION_UP, offset = 650L))
            assertTrue(attached.isEmpty())
            assertFalse(fake.file!!.exists())
            assertEquals(1, fake.releases)
        }
    }

    @Test fun focusLossAndOtherKeysCancelWithoutAttaching() {
        runCapture { recorder, fake, attached, field ->
            recorder.hold()
            field.clearFocus()
            recorder.cancel() // The ComposeActivity field/window callback does this immediately.
            recorder.dispatch(key(KeyEvent.ACTION_UP, offset = 600L))
            assertTrue(attached.isEmpty())
            assertFalse(fake.file!!.exists())
        }
        runCapture { recorder, fake, attached, _ ->
            recorder.hold()
            assertFalse(recorder.dispatch(key(KeyEvent.ACTION_DOWN, code = KeyEvent.KEYCODE_DPAD_DOWN)))
            recorder.dispatch(key(KeyEvent.ACTION_UP, offset = 600L))
            assertTrue(attached.isEmpty())
            assertFalse(fake.file!!.exists())
        }
    }

    @Test fun missedReleaseExpiresAndStartupFailureReleasesTheRecorder() {
        runCapture { recorder, fake, attached, _ ->
            recorder.hold()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(HoldToRecord.MAX_RECORDING_MS.toLong()))
            recorder.dispatch(key(KeyEvent.ACTION_UP, offset = 31_000L))
            assertTrue(attached.isEmpty())
            assertEquals(1, fake.releases)
            assertFalse(fake.file!!.exists())
        }
        runCapture(FakeRecorder(fail = true)) { recorder, fake, attached, _ ->
            recorder.hold()
            recorder.dispatch(key(KeyEvent.ACTION_UP, offset = 600L))
            assertTrue(attached.isEmpty())
            assertEquals(1, fake.releases)
            assertFalse(fake.file!!.exists())
        }
    }
}
