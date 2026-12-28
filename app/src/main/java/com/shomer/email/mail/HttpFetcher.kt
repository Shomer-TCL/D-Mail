package com.shomer.email.mail

import com.shomer.email.FlavorConfig
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Remote images are fetched only on current-message request. Never send account
 * credentials, cookies, referrers or proxy credentials, or follow redirects.
 * Crucially the policy's DNS answers are the socket addresses OkHttp uses.
 */
internal object HttpFetcher {
    private val client by lazy {
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = Dns.SYSTEM.lookup(hostname)
                    if (addresses.isEmpty() || addresses.any { !publicAddress(it) })
                        throw UnknownHostException("Not a public image destination")
                    return addresses
                }
            })
            .proxy(Proxy.NO_PROXY)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val fileClient by lazy {
        client.newBuilder().callTimeout(5, TimeUnit.MINUTES)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    /** HTTPS on the default port, through DNS, not a literal or local-only name. */
    fun target(raw: String): HttpUrl? {
        if (!raw.startsWith("https://", true) || raw.length > 2048 ||
            raw.any { it.isISOControl() || it == '\\' || it.isWhitespace() }) return null
        val u = raw.toHttpUrlOrNull() ?: return null
        val authority = raw.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        val suffix = u.host.substringAfterLast('.', "")
        if (u.port != 443 || '@' in authority || suffix.length < 2 || suffix.none(Char::isLetter) ||
            u.host.endsWith('.') || suffix in setOf("local", "localhost", "internal", "lan", "home", "invalid", "test"))
            return null
        return u
    }

    fun publicAddress(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val a = ip.address.map { it.toInt() and 0xff }
        return when (a.size) {
            4 -> when {
                a[0] == 0 || a[0] == 10 || a[0] == 127 || a[0] >= 224 -> false
                a[0] == 100 && a[1] in 64..127 -> false
                a[0] == 169 && a[1] == 254 -> false
                a[0] == 172 && a[1] in 16..31 -> false
                a[0] == 192 && (a[1] == 168 || (a[1] == 0 && a[2] in setOf(0, 2)) ||
                    (a[1] == 88 && a[2] == 99)) -> false
                a[0] == 198 && (a[1] in 18..19 || (a[1] == 51 && a[2] == 100)) -> false
                a[0] == 203 && a[1] == 0 && a[2] == 113 -> false
                else -> true
            }
            // Reject non-global ranges, documented special-purpose and transition prefixes.
            16 -> a[0] in 0x20..0x3f &&
                !(a[0] == 0x20 && (a[1] == 2 ||
                    (a[1] == 1 && (a[2] <= 1 || (a[2] == 0xd && a[3] == 0xb8))))) &&
                !(a[0] == 0x3f && a[1] >= 0xf0)
            else -> false
        }
    }

    fun getImage(raw: String, maxBytes: Int, checkActive: () -> Unit = {}): ImageSource.Result {
        val limit = minOf(maxBytes, ImageSource.MAX_BYTES)
        return fetch<ImageSource.Result>(raw, limit.toLong(), checkActive, failed = { it }) { body, mime ->
            val data = body.byteStream().use { ImageSource.read(it, limit, checkActive) }
                ?: return@fetch ImageSource.Result.Failure.TOO_LARGE
            if (data.isEmpty()) ImageSource.Result.Failure.UNSUPPORTED else ImageSource.Result.Data(data, mime)
        }
    }

    /** Disk transfer path used for previews and explicit originals. Same
     * consent/HTTPS/public DNS restrictions, but no 2 MiB heap admission. */
    internal fun imageTo(raw: String, temp: java.io.File, preview: Boolean,
                         onProgress: (Long) -> Unit = {}, checkActive: () -> Unit = {}): ImageSource.Original {
        require(FlavorConfig.IMAGES && (preview || FlavorConfig.ATTACHMENTS))
        val limit = if (preview) ImageSource.MAX_PREVIEW_FILE_BYTES else Long.MAX_VALUE
        return fetch<ImageSource.Original>(raw, limit, checkActive,
            failed = { ImageSource.Original.Refused(it) }, transfer = fileClient) { body, mime ->
            body.byteStream().use { ImageSource.toFile(it, temp, mime, limit, checkActive, onProgress) }
        }
    }

    internal fun originalTo(raw: String, temp: java.io.File, checkActive: () -> Unit = {},
                            onProgress: (Long) -> Unit = {}) =
        imageTo(raw, temp, preview = false, onProgress = onProgress, checkActive = checkActive)

    private fun <T> fetch(raw: String, limit: Long, checkActive: () -> Unit,
                          failed: (ImageSource.Result.Failure) -> T,
                          transfer: OkHttpClient = client,
                          consume: (okhttp3.ResponseBody, String) -> T): T {
        require(FlavorConfig.IMAGES)
        if (limit <= 0) return failed(ImageSource.Result.Failure.TOO_LARGE)
        val url = target(raw) ?: return failed(ImageSource.Result.Failure.UNSUPPORTED)
        val request = Request.Builder().url(url)
            .header("Accept", "image/*").header("Accept-Encoding", "identity")
            .get().build()
        try {
            checkActive()
            transfer.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return failed(httpFailure(response.code))
                val body = response.body ?: return failed(ImageSource.Result.Failure.UNSUPPORTED)
                if (body.contentLength() > limit) return failed(ImageSource.Result.Failure.TOO_LARGE)
                if (response.header("Content-Encoding")?.equals("identity", true) == false)
                    return failed(ImageSource.Result.Failure.UNSUPPORTED)
                val mime = body.contentType()?.takeIf { it.type == "image" }?.let { "${it.type}/${it.subtype}" }
                    ?: return failed(ImageSource.Result.Failure.UNSUPPORTED)
                return consume(body, mime)
            }
        } catch (_: java.io.IOException) {
            return failed(ImageSource.Result.Failure.RETRYABLE)
        }
    }

    // Redirects, credentials and non-image responses remain prohibited; only
    // transient request/server failures can be explicitly tried again.
    internal fun httpFailure(code: Int): ImageSource.Result.Failure =
        if (code == 408 || code == 429 || code in 500..599) ImageSource.Result.Failure.RETRYABLE
        else ImageSource.Result.Failure.UNSUPPORTED
}
