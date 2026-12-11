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
import com.shomer.email.mail.MailtoLink
import com.shomer.email.mail.MailText
import java.io.ByteArrayInputStream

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

    /** Tapped element href: "http…", "mailto:…", "tel:…", or "dimg:<n>". */
    var onLinkClicked: ((String) -> Unit)? = null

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
                val url = request.url?.toString()
                if (!url.isNullOrBlank()) onLinkClicked?.invoke(url)
                return true // never navigate
            }
        }
    }

    private fun lockNetwork() {
        approvedResources = emptyMap()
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
        lockNetwork()
        settings.textZoom = (Settings.textScale(context) * 100).toInt()
        setBackgroundColor(textBgColor())
        val doc = "<html><head>${headMeta(false)}<style>${baseCss()}</style></head>" +
                "<body><i>${escape(text)}</i></body></html>"
        loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
    }

    /** Render text or original HTML, substituting approved local images only. */
    internal fun showEmail(
        plain: String?,
        html: String?,
        showLinks: Boolean,
        mode: RenderMode = RenderMode.TEXT,
        loadedImages: Map<String, ReaderImages.Raster> = emptyMap()
    ): ReaderImages.Sources {
        val effMode = if (ReadPrivacyPolicy.mayRenderImages(mode != RenderMode.TEXT)) mode else RenderMode.TEXT
        settings.textZoom = (Settings.textScale(context) * 100).toInt()
        lockNetwork()

        val sources = ImageReferences()
        val resources = linkedMapOf<String, ReaderImages.Raster>()
        val local = mutableMapOf<String, String>()
        // Different render URLs also prevent a prior WebView resource cache
        // from reusing a preceding message's image after a fast keypad move.
        val nonce = java.util.UUID.randomUUID().toString()
        fun approved(src: String): String? {
            val raster = loadedImages[src] ?: return null
            return local.getOrPut(src) {
                "${ReaderImages.ORIGIN}/$nonce/${local.size}".also { resources[it] = raster }
            }
        }
        val doc = when {
            effMode == RenderMode.HTML && !html.isNullOrBlank() -> {
                setBackgroundColor(Color.WHITE)
                buildHtmlDoc(html, sources, ::approved)
            }
            else -> {
                setBackgroundColor(textBgColor())
                buildTextDoc(plain, html, showLinks, if (effMode == RenderMode.TEXT_IMG) sources else null, ::approved)
            }
        }
        if (resources.isNotEmpty()) {
            approvedResources = resources.toMap()
            // This only enables delivery of intercepted, synthetic HTTPS images.
            // CSP and the unconditional interceptor deny all other resources.
            settings.blockNetworkLoads = false
            settings.blockNetworkImage = false
            settings.loadsImagesAutomatically = true
        }
        loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
        return ReaderImages.Sources(sources.urls.toList(), sources.limited)
    }

    private fun headMeta(allowLocal: Boolean, colorScheme: String = "light dark"): String {
        val images = if (allowLocal && FlavorConfig.IMAGES) ReaderImages.ORIGIN else "'none'"
        val csp = "default-src 'none'; img-src $images; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'"
        return "<meta http-equiv=\"Content-Security-Policy\" content=\"$csp\">" +
                "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
                "<meta name=\"color-scheme\" content=\"$colorScheme\">"
    }

    private class ImageReferences {
        val urls = linkedSetOf<String>()
        var limited = false
            private set
        private var count = 0

        fun add(src: String): Boolean {
            // Count occurrences as well as unique sources: repeated use of the
            // same raster must not produce hundreds of rendered elements.
            if (++count > ReaderImages.MAX_IMAGES || !ReaderImages.allowedReference(src)) {
                limited = true
                return false
            }
            urls.add(src)
            return true
        }
    }

    private fun baseCss(): String {
        val (bg, fg, link) = textColors()
        val font = fontFamily()
        return "body{background:$bg;color:$fg;font-family:$font;font-size:16px;margin:8px;}" +
                "pre{white-space:pre-wrap;word-wrap:break-word;font-family:$font;margin:0;}" +
                "a{color:$link;text-decoration:underline;}" +
                "img{max-width:100%;height:auto;}"
    }

    private fun buildTextDoc(
        plain: String?,
        html: String?,
        showLinks: Boolean,
        sources: ImageReferences?,
        approved: (String) -> String?
    ): String {
        val targets = ArrayList<Target>()
        val text = when {
            !plain.isNullOrBlank() -> plain
            !html.isNullOrBlank() ->
                htmlToText(stripActiveContent(html), showLinks, targets, sources)
            else -> null
        }
        val body =
            if (text.isNullOrBlank() && targets.isEmpty()) "<i>(empty message)</i>"
            else "<pre>${renderText(text ?: "", showLinks, Settings.tapContacts(context), targets, approved)}</pre>"
        return "<html><head>${headMeta(sources != null)}<style>${baseCss()}</style></head><body>$body</body></html>"
    }

    /** Remote and sender-supplied data URLs stay blocked by CSP. */
    private fun buildHtmlDoc(html: String, sources: ImageReferences, approved: (String) -> String?): String {
        val out = imgRegex.replace(stripActiveContent(html)) { m ->
            val src = imageSource(m)
            val url = if (sources.add(src)) approved(src) else null
            if (url == null) "[image]" else "<img src=\"${attr(url)}\"/>"
        }
        val style = "<style>img{max-width:100%;height:auto;}body{margin:8px;}</style>"
        return "<html><head>${headMeta(true, "light")}$style</head><body>$out</body></html>"
    }

    // ---- Text pipeline ----

    private data class Target(
        val href: String,
        val label: String,
        val imageIndex: Int = -1,
        val srcUrl: String = ""
    )

    private val urlRegex = Regex("""(?i)\b((?:https?://|www\.)[^\s<>"']+)""")
    private val emailRegex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val phoneRegex = Regex("""(?<!\d)\+?\d[\d\s().\-]{7,}\d(?!\d)""")
    private val imgRegex = Regex("""(?is)<img\b[^>]*>""")
    private val imgSrc = Regex("""(?is)\ssrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
    private fun imageSource(tag: MatchResult): String =
        imgSrc.find(tag.value)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.trim().orEmpty()

    private fun token(i: Int) = "\u0002$i\u0003"

    private fun htmlToText(
        html: String,
        showLinks: Boolean,
        targets: MutableList<Target>,
        sources: ImageReferences?
    ): String {
        var work = html
        if (sources != null && FlavorConfig.IMAGES) {
            work = imgRegex.replace(work) { m ->
                val src = imageSource(m)
                if (!sources.add(src)) "" else {
                    val idx = sources.urls.indexOf(src)
                    targets.add(Target("dimg:$idx", "[image]", imageIndex = idx, srcUrl = src))
                    " ${token(targets.size - 1)} "
                }
            }
        }
        val anchorRegex = Regex("(?is)<a\\b[^>]*?href\\s*=\\s*([\"'])(.*?)\\1[^>]*>(.*?)</a>")
        work = anchorRegex.replace(work) { m ->
            val href = m.groupValues[2].trim()
            val inner = m.groupValues[3]
            // keep any image tokens already inside the anchor
            val innerTokens = Regex("\u0002\\d+\u0003").findAll(inner).joinToString(" ") { it.value }
            val label = inner.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            val labelUseless = label.isBlank() || label.length > 60 || urlRegex.containsMatchIn(label)
            val kept = if (!showLinks || href.isBlank() || href.startsWith("#") ||
                href.startsWith("javascript:", true)
            ) {
                if (labelUseless) "" else label
            } else {
                targets.add(Target(href, "[link]"))
                val marker = token(targets.size - 1)
                if (labelUseless) marker else "$label $marker"
            }
            if (innerTokens.isBlank()) kept else "$kept $innerTokens"
        }
        return MailText.htmlToPlain(work)
    }

    private fun renderText(
        text: String,
        showLinks: Boolean,
        tappable: Boolean,
        targets: MutableList<Target>,
        approved: (String) -> String?
    ): String {
        var out = escape(text)

        out = urlRegex.replace(out) { m ->
            if (!showLinks) "" else {
                val raw = m.groupValues[1]
                val href = if (raw.startsWith("www.", true)) "http://$raw" else raw
                targets.add(Target(href, "[link]"))
                token(targets.size - 1)
            }
        }

        if (tappable) {
            out = emailRegex.replace(out) { m ->
                targets.add(Target(MailtoLink.fromBareAddress(m.value), m.value))
                token(targets.size - 1)
            }
            out = phoneRegex.replace(out) { m ->
                val digits = m.value.filter { it.isDigit() }
                if (digits.length !in 9..15) m.value
                else {
                    targets.add(Target("tel:${m.value.trim()}", m.value.trim()))
                    token(targets.size - 1)
                }
            }
        }

        return Regex("\u0002(\\d+)\u0003").replace(out) { m ->
            val t = m.groupValues[1].toIntOrNull()?.let(targets::getOrNull) ?: return@replace ""
            val data = if (t.imageIndex >= 0) approved(t.srcUrl) else null
            when {
                data != null -> "<img src=\"${attr(data)}\"/>"
                else -> "<a href=\"${attr(t.href)}\">${escape(t.label)}</a>"
            }
        }
    }

    private fun escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun attr(s: String): String = s.replace("\"", "&quot;")

    private fun stripActiveContent(html: String): String =
        html.replace(Regex("(?is)<script.*?</script>"), "")
            .replace(Regex("(?is)<script[^>]*>"), "")
            .replace(Regex("(?is)<iframe.*?</iframe>"), "")
            .replace(Regex("(?is)<object.*?</object>"), "")
            .replace(Regex("(?is)<embed[^>]*>"), "")
            .replace(Regex("(?is)<meta\\b[^>]*>"), "")
            .replace(Regex("(?is)<base\\b[^>]*>"), "")
            .replace(Regex("(?is)\\son\\w+\\s*=\\s*\"[^\"]*\""), "")
            .replace(Regex("(?is)\\son\\w+\\s*=\\s*'[^']*'"), "")
}
