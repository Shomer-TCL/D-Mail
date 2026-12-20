package com.shomer.email.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.EditText
import android.widget.Toast
import com.shomer.email.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Recording remains bound to one center-key hold on the original body field. */
class HoldToRecord internal constructor(
    private val activity: Activity,
    private val fieldProvider: () -> EditText?,
    private val recorderFactory: () -> VoiceCapture,
    private val onDone: (path: String, mime: String, name: String) -> Unit
) {
    constructor(activity: Activity, fieldProvider: () -> EditText?,
        onDone: (path: String, mime: String, name: String) -> Unit
    ) : this(activity, fieldProvider, ::AndroidVoiceCapture, onDone)

    private data class Press(val field: EditText, val deviceId: Int, val downTime: Long) {
        fun matches(event: KeyEvent) = deviceId == event.deviceId && downTime == event.downTime
    }
    private data class Recording(
        val capture: VoiceCapture, val file: File, val label: String,
        val confirmedAt: Long, val startedAt: Long
    )

    private val handler = Handler(Looper.getMainLooper())
    private var press: Press? = null
    private var recording: Recording? = null
    private var timeout: Runnable? = null

    /** Short taps never prompt for the microphone. A real key repeat confirms that the key is still held. */
    fun dispatch(event: KeyEvent): Boolean {
        val previous = press
        val field = fieldProvider()?.takeIf { it.hasFocus() }
        if (previous != null && field !== previous.field) cancel()

        if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER) {
            if (event.action == KeyEvent.ACTION_DOWN && (press != null || recording != null)) cancel()
            return false
        }
        val active = press
        if (field == null) return previous != null
        if (event.isCanceled) {
            cancel()
            return true
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    if (active?.matches(event) == true) return true // duplicate DOWN
                    cancel()
                    press = Press(field, event.deviceId, event.downTime)
                } else if (active != null && !active.matches(event)) {
                    cancel()
                } else if (active != null && recording == null &&
                    event.eventTime - active.downTime >= HOLD_DELAY_MS) {
                    start(active, event.eventTime)
                }
            }
            KeyEvent.ACTION_UP -> {
                val capture = recording
                val valid = active != null && active.matches(event) && capture != null &&
                    event.eventTime >= capture.confirmedAt &&
                    SystemClock.uptimeMillis() - capture.startedAt < MAX_RECORDING_MS
                press = null
                recording = null
                clearDeadline()
                if (capture != null) {
                    if (valid) stopAndAttach(capture) else discard(capture)
                }
            }
            else -> return false
        }
        return true
    }

    /** Discard if the window, editor, lifecycle or physical key gesture no longer owns this recording. */
    fun cancel() {
        val capture = recording
        press = null
        recording = null
        clearDeadline()
        capture?.let(::discard)
    }

    private fun clearDeadline() {
        timeout?.let(handler::removeCallbacks)
        timeout = null
    }

    private fun expire(armed: Press) {
        if (press !== armed || recording == null) return
        cancel()
        Toast.makeText(activity, R.string.hold_rec_limit, Toast.LENGTH_LONG).show()
    }

    private fun start(armed: Press, confirmedAt: Long) {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            // Granting permission cannot resume the original press. Hold again afterward.
            cancel()
            activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
            Toast.makeText(activity, R.string.mic_permission_hint, Toast.LENGTH_SHORT).show()
            return
        }
        var capture: VoiceCapture? = null
        var file: File? = null
        try {
            val dir = File(activity.cacheDir, "compose").apply { mkdirs() }
            val target = File.createTempFile("voice-", ".m4a", dir)
            file = target
            val opened = recorderFactory()
            capture = opened
            val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
            val startingAt = SystemClock.uptimeMillis()
            opened.start(target, MAX_RECORDING_MS) { handler.post { expire(armed) } }
            recording = Recording(opened, target, "Voice_note_$stamp.m4a", confirmedAt, startingAt)
            timeout = Runnable { expire(armed) }.also { handler.postDelayed(it, MAX_RECORDING_MS.toLong()) }
            Toast.makeText(activity, R.string.hold_rec_hint, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            press = null
            recording = null
            clearDeadline()
            runCatching { capture?.release() }
            file?.delete()
            Toast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopAndAttach(recording: Recording) {
        val valid = try {
            recording.capture.stop()
            recording.file.isFile && recording.file.length() > 0L
        } catch (_: Exception) {
            false
        } finally {
            runCatching { recording.capture.release() }
        }
        if (valid) onDone(recording.file.absolutePath, "audio/mp4", recording.label)
        else {
            recording.file.delete()
            Toast.makeText(activity, R.string.hold_rec_too_short, Toast.LENGTH_SHORT).show()
        }
    }

    private fun discard(recording: Recording) {
        try { recording.capture.stop() } catch (_: Exception) {}
        runCatching { recording.capture.release() }
        recording.file.delete()
    }

    companion object {
        private const val REQUEST_AUDIO = 72
        private const val HOLD_DELAY_MS = 350L
        internal const val MAX_RECORDING_MS = 30_000
    }
}

internal interface VoiceCapture {
    fun start(file: File, limitMs: Int, onLimit: () -> Unit)
    fun stop()
    fun release()
}

internal class AndroidVoiceCapture : VoiceCapture {
    @Suppress("DEPRECATION")
    private val recorder = MediaRecorder()

    override fun start(file: File, limitMs: Int, onLimit: () -> Unit) {
        recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        recorder.setAudioSamplingRate(44_100)
        recorder.setAudioEncodingBitRate(64_000)
        recorder.setOutputFile(file.absolutePath)
        recorder.setMaxDuration(limitMs)
        recorder.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onLimit()
        }
        recorder.prepare()
        recorder.start()
    }

    override fun stop() = recorder.stop()
    override fun release() = recorder.release()
}
