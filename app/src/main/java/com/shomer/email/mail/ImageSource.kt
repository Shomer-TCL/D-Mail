package com.shomer.email.mail

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import com.shomer.email.attach.AttachmentCache

/** Source transfer limit is separate from the much smaller retained raster budget. */
internal object ImageSource {
    const val MAX_BYTES = 2 * 1024 * 1024
    // CID BODYSTRUCTURE size is transfer-encoded and can exceed decoded bytes.
    // Keep a separate wire-size admission ceiling, then enforce the actual stream limit.
    const val MAX_CID_WIRE_BYTES = 3 * MAX_BYTES

    sealed interface Result {
        data class Data(val bytes: ByteArray, val mime: String) : Result
        enum class Failure : Result { TOO_LARGE, UNSUPPORTED, RETRYABLE }
    }

    sealed interface Original {
        data class Ready(val declaredMime: String) : Original
        data class Refused(val reason: Result.Failure) : Original
    }

    /** Read at most one decoded sentinel byte past the cap. */
    fun read(input: InputStream, maxBytes: Int, checkActive: () -> Unit = {}): ByteArray? {
        val limit = maxBytes.coerceIn(0, MAX_BYTES)
        if (limit == 0) return null
        val sink = ByteArrayOutputStream(minOf(8192, limit))
        return if (copy(input, sink, limit.toLong(), checkActive) == null) null else sink.toByteArray()
    }

    /** Explicit original save streams to a private temporary file, never a large byte array. */
    fun copy(input: InputStream, output: OutputStream, maxBytes: Long, checkActive: () -> Unit = {}): Long? {
        require(maxBytes in 1..AttachmentCache.MAX_BYTES)
        val chunk = ByteArray(8192)
        var copied = 0L
        while (true) {
            checkActive()
            val got = input.read(chunk, 0, minOf(chunk.size.toLong(), maxBytes - copied + 1).toInt())
            if (got < 0) return copied
            if (got == 0) {
                val one = input.read()
                if (one < 0) return copied
                if (copied == maxBytes) return null
                output.write(one)
                copied++
            } else {
                if (got > maxBytes - copied) return null
                output.write(chunk, 0, got)
                copied += got
            }
        }
    }
}
