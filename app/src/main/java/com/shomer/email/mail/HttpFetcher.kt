package com.shomer.email.mail

import com.shomer.email.FlavorConfig
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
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

    fun getImage(raw: String, maxBytes: Int, checkActive: () -> Unit = {}): Pair<ByteArray, String>? {
        require(FlavorConfig.IMAGES)
        if (maxBytes <= 0) return null
        val url = target(raw) ?: return null
        val request = Request.Builder().url(url)
            .header("Accept", "image/*").header("Accept-Encoding", "identity")
            .get().build()
        try {
            checkActive()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                if (body.contentLength() > maxBytes ||
                    response.header("Content-Encoding")?.equals("identity", true) == false) return null
                val mime = body.contentType()?.takeIf { it.type == "image" }?.let { "${it.type}/${it.subtype}" }
                    ?: return null
                val data = body.byteStream().use { inStream ->
                    val sink = ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (true) {
                        checkActive()
                        val got = inStream.read(chunk, 0, minOf(chunk.size, maxBytes - sink.size() + 1))
                        if (got < 0) break
                        if (got == 0 || got > maxBytes - sink.size()) return null
                        sink.write(chunk, 0, got)
                    }
                    sink.toByteArray()
                }
                return data to mime
            }
        } catch (_: java.io.IOException) {
            return null
        }
    }
}
