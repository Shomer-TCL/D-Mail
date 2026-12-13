package com.shomer.email.ui

import com.shomer.email.FlavorConfig

/** Network stays off by default and the WebView can only use approved in-memory raster URLs. */
internal object ReadPrivacyPolicy {
    fun mayRenderImages(requestsImages: Boolean): Boolean = FlavorConfig.IMAGES && requestsImages

    fun contentSecurityPolicy(allowLocalImages: Boolean): String {
        val images = if (allowLocalImages && FlavorConfig.IMAGES) ReaderImages.ORIGIN else "'none'"
        return "default-src 'none'; img-src $images; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'"
    }
}

/** Only results started for the currently opened message may affect its rendered image state. */
internal class ReadMessageScope {
    var token: Long = 0
        private set

    fun next(): Long = ++token

    fun isCurrent(requestToken: Long): Boolean = requestToken == token
}
