package com.shomer.email.mail

import java.io.ByteArrayOutputStream
import java.io.InputStream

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

    /** Read at most one decoded sentinel byte past the cap. Never allocate per image in advance. */
    fun read(input: InputStream, maxBytes: Int, checkActive: () -> Unit = {}): ByteArray? {
        val limit = maxBytes.coerceIn(0, MAX_BYTES)
        if (limit == 0) return null
        val sink = ByteArrayOutputStream(minOf(8192, limit))
        val chunk = ByteArray(8192)
        while (true) {
            checkActive()
            val got = input.read(chunk, 0, minOf(chunk.size, limit - sink.size() + 1))
            if (got < 0) return sink.toByteArray()
            if (got == 0) {
                val one = input.read()
                if (one < 0) return sink.toByteArray()
                if (sink.size() == limit) return null
                sink.write(one)
            } else {
                if (got > limit - sink.size()) return null
                sink.write(chunk, 0, got)
            }
        }
    }
}
