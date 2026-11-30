package io.github.theonionsarewatching.shtigletz.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.EditText
import android.widget.Toast
import io.github.theonionsarewatching.shtigletz.R
import java.io.File

/**
 * Hold-to-record voice note: while the text field is focused, HOLDING the
 * OK/center D-pad key records and RELEASING stops the recording and attaches
 * it. A short tap does nothing — recording only kicks in after the key is
 * held a moment, so there are no accidental recordings. While a recording is
 * live every other key press ends it and throws the file away.
 * Ported from flip-messages; here it always records AAC in an .m4a file.
 * Only used in flavors that can send attachments (Plus / Pro / Max).
 */
class HoldToRecord(
    private val activity: Activity,
    /** The field hold-to-record applies to, or null when the center key must
     *  keep its other job (e.g. tap-to-send when the softkey bar is off). */
    private val fieldProvider: () -> EditText?,
    private val onDone: (path: String, mime: String, name: String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var pendingStart: Runnable? = null
    private var recorder: MediaRecorder? = null
    private var recording = false
    private var outFile: File? = null
    private var mime = "audio/mp4"
    private var fileName = ""

    /** True when this call consumed the event. */
    fun dispatch(event: KeyEvent): Boolean {
        if (recording) {
            // the hold continuing: keep recording
            if (event.action == KeyEvent.ACTION_DOWN &&
                event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            ) return true
            // release: stop and attach
            if (event.action == KeyEvent.ACTION_UP &&
                event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            ) {
                stopAndAttach()
                return true
            }
            // any other key mid-recording: end it, discard
            if (event.action == KeyEvent.ACTION_DOWN) discard()
            return true
        }
        val field = fieldProvider() ?: return false
        if (!field.hasFocus()) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER) return false
                if (event.repeatCount > 0) return true // the hold is in progress
                if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 72)
                    Toast.makeText(activity, R.string.mic_permission_hint, Toast.LENGTH_SHORT).show()
                    return true
                }
                pendingStart = Runnable {
                    // the focus may have moved during the hold
                    if (fieldProvider()?.hasFocus() == true) start()
                }.also { handler.postDelayed(it, HOLD_DELAY_MS) }
                return true
            }
            KeyEvent.ACTION_UP -> {
                pendingStart?.let { handler.removeCallbacks(it) }
                pendingStart = null
                // short tap: fell through the threshold, nothing happens
                return false
            }
            else -> return false
        }
    }

    /** Stop a live recording and drop the file; safe to call anytime. */
    fun cancel() {
        if (recording) discard()
        pendingStart?.let { handler.removeCallbacks(it) }
        pendingStart = null
    }

    private fun start() {
        pendingStart = null
        mime = "audio/mp4"
        val dir = File(activity.cacheDir, "compose").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val f = File(dir, "Voice_note_$stamp.m4a")
        try {
            @Suppress("DEPRECATION")
            val r = MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(64000)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            outFile = f
            fileName = f.name
            recording = true
            Toast.makeText(activity, R.string.hold_rec_hint, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            runCatching { f.delete() }
            Toast.makeText(activity, R.string.rec_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopAndAttach() {
        val r = recorder
        recorder = null
        recording = false
        val ok = try {
            r?.stop()
            outFile?.exists() == true && (outFile?.length() ?: 0L) > 0L
        } catch (_: Exception) {
            false
        }
        runCatching { r?.release() }
        val f = outFile
        outFile = null
        if (ok && f != null) {
            onDone(f.absolutePath, mime, fileName)
        } else {
            runCatching { f?.delete() }
            Toast.makeText(activity, R.string.hold_rec_too_short, Toast.LENGTH_SHORT).show()
        }
    }

    private fun discard() {
        val r = recorder
        recorder = null
        recording = false
        try { r?.stop() } catch (_: Exception) {}
        runCatching { r?.release() }
        runCatching { outFile?.delete() }
        outFile = null
    }

    companion object {
        /** How long OK/center must be held before recording starts. */
        private const val HOLD_DELAY_MS = 350L
    }
}
