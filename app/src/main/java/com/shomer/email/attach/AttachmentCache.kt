package com.shomer.email.attach

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal object AttachmentCache {
    const val MAX_BYTES = 32L * 1024L * 1024L

    fun identity(account: String, folder: String, validity: Long, uid: Long, part: Int): String {
        require(account.isNotBlank() && folder.isNotBlank() && validity > 0 && uid > 0 && part >= 0)
        val hash = MessageDigest.getInstance("SHA-256")
        listOf(account, folder, validity.toString(), uid.toString(), part.toString()).forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            hash.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            hash.update(':'.code.toByte())
            hash.update(bytes)
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun ensure(dest: File, write: (File) -> Boolean): Boolean {
        if (dest.isFile) return true
        val dir = dest.parentFile ?: return false
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return false
        val temp = File.createTempFile(".part-", ".tmp", dir)
        return try {
            if (!write(temp) || temp.length() > MAX_BYTES) false
            else {
                FileOutputStream(temp, true).use { it.fd.sync() }
                temp.renameTo(dest) || dest.isFile
            }
        } finally {
            temp.delete()
        }
    }

    fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long = MAX_BYTES) {
        val buffer = ByteArray(16 * 1024)
        var remaining = maxBytes
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return
            if (count == 0) {
                val one = input.read()
                if (one < 0) return
                if (remaining == 0L) throw IOException("File is too large")
                output.write(one)
                --remaining
                continue
            }
            if (count > remaining) throw IOException("File is too large")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
}
