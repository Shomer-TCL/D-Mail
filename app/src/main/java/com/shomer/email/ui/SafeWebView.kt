package com.shomer.email.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.util.AttributeSet
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.shomer.email.FlavorConfig
import com.shomer.email.Settings
import java.io.ByteArrayInputStream
import java.util.UUID

/**
 * Privacy enforcement for rendering, using the capabilities compiled into each edition.
 *
 * Default state: a WebView that cannot make any network request. JavaScript
 * off, network loads blocked, every resource request intercepted with an
 * empty response, navigation swallowed, file/content access off. Bodies are
 * converted to plain text in the app's own theme — no colors, no buttons.
 *
 * Pro and Max may display approved images. The app fetches and bounds raster
 * bytes; the WebView is handed only those bytes from an in-memory local origin.
 * Original image URLs and sender-supplied data URLs never load in the viewer.
 */
class SafeWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : WebView(context, attrs) {

    enum class RenderMode { TEXT, TEXT_IMG, HTML }

    internal var onActionClicked: ((ReaderMarkup.Action) -> Unit)? = null
    private var actions: Map<String, ReaderMarkup.Action> = emptyMap()
    private var readerPage: String? = null
    private var pendingScroll: Pair<Int, Int>? = null

    /** Reading position 0–100 while the body scrolls. */
    var onScrollPercent: ((Int) -> Unit)? = null

    @Volatile private var approvedResources: Map<String, ReaderImages.Raster> = emptyMap()

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        val denom = computeVerticalScrollRange() - computeVerticalScrollExtent()
        val pct = if (denom <= 0) 100 else (computeVerticalScrollOffset() * 100 / denom).coerceIn(0, 100)
        onScrollPercent?.invoke(pct)
    }

    init {
        @SuppressLint("SetJavaScriptEnabled")
        settings.javaScriptEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.setGeolocationEnabled(false)

        // Some devices force-darken WebView content and end up inverting our
        // explicit colors (reported: black text in dark mode). We theme the
        // content ourselves, so turn algorithmic/force dark OFF everywhere.
        if (Build.VERSION.SDK_INT in 29..32) {
            @Suppress("DEPRECATION")
            settings.forceDark = WebSettings.FORCE_DARK_OFF
        }

        lockNetwork()

        isFocusable = true
        isFocusableInTouchMode = true

        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                if (url == null || url != readerPage || pendingScroll == null) return
                val anchor = pendingScroll ?: return
                // The document is still local; wait for its layout rather than applying
                // the old scroll offset to a placeholder or another message.
                postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (readerPage == url && pendingScroll == anchor) {
                            pendingScroll = null
                            scrollTo(anchor.first, anchor.second)
                        }
                    }
                })
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                if (FlavorConfig.IMAGES && !request.isForMainFrame && request.method == "GET") {
                    approvedResources[request.url.toString()]?.let { image ->
                        return WebResourceResponse(image.mime, null, ByteArrayInputStream(image.bytes))
                    }
                }
                // Never fall through to a real HTTP request, even for the synthetic host.
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame) {
                    actions[request.url.toString()]?.let { onActionClicked?.invoke(it) }
                }
                return true // never navigate
            }
        }
    }

    private fun lockNetwork() {
        approvedResources = emptyMap()
        actions = emptyMap()
        settings.blockNetworkLoads = true
        settings.blockNetworkImage = true
        settings.loadsImagesAutomatically = false
    }

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

    /** (bg, fg, link) for text rendering — the user's chosen reading
     *  background, or the theme default. Text color follows luminance. */
    private fun textColors(): Triple<String, String, String> {
        val choice = Settings.readBg(context)
        if (choice == "default") {
            return if (isNight()) Triple("#121212", "#E4E4E4", "#8AB8FF")
            else Triple("#FFFFFF", "#1A1A1A", "#1A66CC")
        }
        val c = runCatching { Color.parseColor(choice) }.getOrDefault(Color.WHITE)
        val lum = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0
        return if (lum < 0.5) Triple(choice, "#E4E4E4", "#8AB8FF")
        else Triple(choice, "#1A1A1A", "#1A66CC")
    }

    private fun fontFamily(): String = when (Settings.readFont(context)) {
        "serif" -> "serif"
        "mono" -> "monospace"
        else -> "sans-serif"
    }

    private fun textBgColor(): Int =
        runCatching { Color.parseColor(textColors().first) }.getOrDefault(Color.WHITE)

    /** Neutral placeholder (e.g. "Loading…"). */
    fun showPlaceholder(text: String) {
        readerPage = null
        pendingScroll = null
        lockNetwork()
        settings.textZoom = (Settings.textScale(context) * 100).toInt()
        setBackgroundColor(textBgColor())
        val doc = "<html><head>${headMeta(false)}<style>${baseCss()}</style></head>" +
                "<body><i>${ReaderMarkup.escape(text)}</i></body></html>"
        loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
    }

    internal fun showEmail(prepared: ReaderMarkup.Prepared, limitedText: String, preserveScroll: Boolean = false) {
        val anchor = if (preserveScroll) pendingScroll ?: (scrollX to scrollY) else null
        val page = if (anchor == null) null else "https://dmail-reader.invalid/${UUID.randomUUID()}/"
        readerPage = page
        pendingScroll = anchor
        settings.textZoom = (Settings.textScale(context) * 100).toInt()
        lockNetwork()
        setBackgroundColor(textBgColor())
        approvedResources = prepared.resources
        actions = prepared.actions
        if (prepared.resources.isNotEmpty()) {
            // Interceptor returns only approved synthetic resources; all other
            // traffic stays blocked by both the interceptor and restrictive CSP.
            settings.blockNetworkLoads = false
            settings.blockNetworkImage = false
            settings.loadsImagesAutomatically = true
        }
        val footer = if (prepared.limited) "<p><i>${ReaderMarkup.escape(limitedText)}</i></p>" else ""
        val body = prepared.body
        val doc = "<html><head>${headMeta(prepared.resources.isNotEmpty())}<style>${baseCss()}</style></head>" +
            "<body>$body$footer</body></html>"
        loadDataWithBaseURL(page, doc, "text/html", "utf-8", null)
    }

    private fun headMeta(allowLocal: Boolean): String {
        val csp = ReadPrivacyPolicy.contentSecurityPolicy(allowLocal)
        return "<meta http-equiv=\"Content-Security-Policy\" content=\"$csp\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"light dark\">"
    }

    private fun baseCss(): String {
        val (bg, fg, link) = textColors()
        val font = fontFamily()
        return "body{background:$bg;color:$fg;font-family:$font;font-size:16px;margin:8px;overflow-wrap:anywhere;}" +
            "pre{white-space:pre-wrap;word-wrap:break-word;font-family:$font;margin:0;}" +
            "a{color:$link;text-decoration:underline;}img{max-width:100%;height:auto;}" +
            "table{max-width:100%;width:100%;table-layout:fixed;}blockquote{margin-inline:12px;}" +
            ".dmail-quote{border-inline-start:2px solid currentColor;padding-inline-start:6px;margin:10px 0;}" +
            ".dmail-quote-header{font-size:0.82em;font-weight:bold;white-space:pre-wrap;margin-bottom:4px;}" +
            ".dmail-quote-more{margin:12px 0;}.dmail-quote-more a{display:block;padding:6px;}" +
            ".dmail-quote-more a:focus{outline:2px solid currentColor;}"
    }
}
