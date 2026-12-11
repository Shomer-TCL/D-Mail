package com.shomer.email.mail

import com.shomer.email.FlavorConfig
import java.net.HttpURLConnection
import java.net.URL

/**
 * Bounded remote image download for Pro/Max, invoked only after an explicit
 * image action or a user-enabled automatic image preference. The caller also
 * validates decoded dimensions before anything reaches the renderer.
 */
object HttpFetcher {

    fun getImage(url: String, maxBytes: Int = 5_000_000): Pair<ByteArray, String>? {
        require(FlavorConfig.IMAGES) { "images are not available in this flavor" }
        var conn: HttpURLConnection? = null
        return try {
            if (maxBytes <= 0) return null
            val uri = URL(url)
            if (uri.protocol.lowercase() !in setOf("http", "https") || uri.userInfo != null ||
                uri.host.equals("dmail-images.invalid", true)) return null
            val deadline = System.nanoTime() + 20_000_000_000L
            conn = uri.openConnection() as HttpURLConnection
            conn.connectTimeout = 7000
            conn.readTimeout = 7000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "image/*")
            if (conn.responseCode !in 200..299 || conn.contentLength > maxBytes) return null
            val mime = (conn.contentType ?: "image/*").substringBefore(';').trim().lowercase()
            if (!mime.startsWith("image/")) return null
            val bytes = conn.inputStream.use { input ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    if (System.nanoTime() - deadline >= 0L) return null
                    val n = input.read(chunk, 0, minOf(chunk.size, maxBytes - total + 1))
                    if (n < 0) break
                    if (n == 0) {
                        val byte = input.read()
                        if (byte < 0) break
                        if (total == maxBytes) return null
                        buf.write(byte)
                        total++
                    } else {
                        total += n
                        if (total > maxBytes) return null
                        buf.write(chunk, 0, n)
                    }
                }
                buf.toByteArray()
            }
            bytes to mime
        } catch (e: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
