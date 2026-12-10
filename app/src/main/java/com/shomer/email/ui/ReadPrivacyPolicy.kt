package com.shomer.email.ui

import com.shomer.email.FlavorConfig

/** The WebView's network gate is separate from display mode and always starts off. */
internal object ReadPrivacyPolicy {
    fun mayRenderImages(requestsImages: Boolean): Boolean = FlavorConfig.IMAGES && requestsImages

    fun mayLoadRemoteImagesInHtml(explicitlyAllowed: Boolean): Boolean =
        FlavorConfig.IMAGES && explicitlyAllowed

    fun mayLoadNativeImagesInText(explicitImageMarker: Boolean): Boolean =
        FlavorConfig.IMAGES && FlavorConfig.WEBVIEW_IMAGES && explicitImageMarker

    fun mayAutoLoadImages(globalOptIn: Boolean, senderOptIn: Boolean): Boolean =
        FlavorConfig.IMAGES && (globalOptIn || senderOptIn)

    /** CSP limits open network access to images even after the user has opted in. */
    fun contentSecurityPolicy(allowRemoteImages: Boolean): String {
        val images = if (allowRemoteImages && FlavorConfig.IMAGES) "data: http: https:" else "data:"
        return "default-src 'none'; img-src $images; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'"
    }

    fun mayAllowResource(scheme: String?, mainFrame: Boolean, localImages: Boolean, network: Boolean): Boolean =
        FlavorConfig.IMAGES && !mainFrame && when {
            scheme.equals("data", ignoreCase = true) -> localImages
            scheme.equals("https", ignoreCase = true) || scheme.equals("http", ignoreCase = true) -> network
            else -> false
        }
}

/** Only results started for the currently opened message may affect its rendered image state. */
internal class ReadMessageScope {
    var token: Long = 0
        private set

    fun next(): Long = ++token

    fun isCurrent(requestToken: Long): Boolean = requestToken == token
}
