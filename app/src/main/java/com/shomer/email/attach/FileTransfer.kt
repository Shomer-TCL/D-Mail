package com.shomer.email.attach

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A disk transfer is not a heap allocation. Bound actual bytes, leave
 * filesystem headroom and check cancellation between small chunks. */
internal object FileTransfer {
    private const val CHUNK = 16 * 1024
    private const val RESERVE = 8L * 1024 * 1024
    /** Automatic/preview transfer budget (disk, not decoded raster memory). */
    const val PREVIEW_BYTES = 64L * 1024 * 1024
    class TooLarge : IOException("Transfer exceeds limit")
    class NoSpace : IOException("Not enough storage")

    /** Recheck usable space continuously, not a server's transfer-encoded size. */
    fun diskGuard(file: File): (Int) -> Unit = { next ->
        val parent = file.parentFile ?: throw NoSpace()
        if (parent.usableSpace < RESERVE + next) throw NoSpace()
    }

    fun copy(input: InputStream, output: OutputStream, limit: Long = Long.MAX_VALUE,
             checkActive: () -> Unit = {}, checkSpace: (Int) -> Unit = {},
             onProgress: (Long) -> Unit = {}): Long {
        require(limit >= 0)
        val chunk = ByteArray(CHUNK)
        var count = 0L
        while (true) {
            checkActive()
            val remaining = limit - count
            val request = if (remaining >= chunk.size) chunk.size else (remaining + 1).toInt()
            var got = input.read(chunk, 0, request)
            if (got < 0) return count
            if (got == 0) {
                val one = input.read()
                if (one < 0) return count
                chunk[0] = one.toByte()
                got = 1
            }
            if (got > remaining) throw TooLarge()
            checkActive()
            checkSpace(got)
            output.write(chunk, 0, got)
            count += got
            onProgress(count)
        }
    }
}
