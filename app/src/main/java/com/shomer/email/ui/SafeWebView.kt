package com.shomer.email.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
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

    enum class RenderMode(val preference: String, val images: Boolean, val formatted: Boolean,
                          val autoEmbedded: Boolean, val autoRemote: Boolean) {
        TEXT("text", false, false, false, false),
        TEXT_IMG("textimg", true, false, false, false),
        HTML("html", true, true, true, false),
        AUTO("auto", true, true, true, true);

        companion object {
            fun fromPreference(value: String, imagesAllowed: Boolean): RenderMode =
                if (!imagesAllowed) TEXT else entries.firstOrNull { it.preference == value } ?: TEXT_IMG
        }
    }

    internal data class PageAction(val id: String, val action: ReaderMarkup.Action, val label: String?)
    internal var onActionClicked: ((ReaderMarkup.Action) -> Unit)? = null
    internal var onKeyboardActions: ((List<PageAction>) -> Unit)? = null
    private var actions: Map<String, ReaderMarkup.Action> = emptyMap()
    private var actionLabels: Map<String, String> = emptyMap()
    private data class CenterPress(val code: Int, val device: Int, val downTime: Long,
                                   val page: Map<String, ReaderMarkup.Action>)
    private var centerPress: CenterPress? = null
    private data class VerticalPress(val code: Int, val device: Int, val source: Int, val downTime: Long)
    private var verticalPress: VerticalPress? = null
    private var readerPage: String? = null
    internal var readerRenderSequence = 0L
        private set
    internal fun readerLayoutSettled(): Boolean = pendingScroll == null && progress == 100 && contentHeight > 0
    private var pendingScroll: Pair<Int, Int>? = null
    private var quoteFocusEnabled = false
    private var quoteFocusOnLightBackground = false
    private val quoteFocusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(31, 86, 165)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Reading position 0–100 while the body scrolls. */
    var onScrollPercent: ((Int) -> Unit)? = null

    @Volatile private var approvedResources: Map<String, ReaderImages.Raster> = emptyMap()

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        val denom = computeVerticalScrollRange() - computeVerticalScrollExtent()
        val pct = if (denom <= 0) 100 else (computeVerticalScrollOffset() * 100 / denom).coerceIn(0, 100)
        onScrollPercent?.invoke(pct)
        if (quoteFocusEnabled) invalidate()
    }

    /** Vertical keypad movement reads the page, rather than Chromium's spatial
     * link focus navigation (which can jump between very tall side-by-side links).
     * At the top, Up still permits normal movement to the reader controls. */
    // ReadActivity routes these keys here before Chromium or the framework can
    // consume either half of a physical press. The fallback is useful if this
    // local reader view is ever embedded elsewhere.
    internal fun handleReaderKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            val press = VerticalPress(code, event.deviceId, event.source, event.downTime)
            // Up at the top can return focus to native controls on Down.
            // The matching repeat/release still belongs to this reader press.
            if (event.action == KeyEvent.ACTION_UP && verticalPress == press) {
                verticalPress = null
                return true
            }
            if (!hasWindowFocus()) {
                verticalPress = null
                centerPress = null
                return false
            }
            if (!hasFocus()) return verticalPress == press && event.repeatCount > 0
            centerPress = null
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.isCanceled) { verticalPress = null; return true }
                if (event.repeatCount == 0) verticalPress = press
                val up = code == KeyEvent.KEYCODE_DPAD_UP
                val step = (height / 3).coerceAtLeast(1)
                val restore = pendingScroll
                if (restore != null) {
                    // A local page replacement is still measuring its content.
                    // Apply the *newest user-requested* position on visual-ready,
                    // not the stale pre-render anchor that would undo key presses.
                    val y = (restore.second.toLong() + if (up) -step else step)
                        .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                    pendingScroll = restore.first to y
                }
                if (up && scrollY <= 0 && (restore?.second ?: 0) <= 0) {
                    if (event.repeatCount == 0) {
                        val target = focusSearch(View.FOCUS_UP)
                        if (target != null && target !== this) target.requestFocus()
                    }
                } else {
                    val before = scrollY
                    val limit = (computeVerticalScrollRange() - computeVerticalScrollExtent()).coerceAtLeast(0)
                    val target = if (up) (before - step).coerceAtLeast(0)
                        else (before.toLong() + step).coerceIn(before.toLong(), maxOf(before, limit).toLong()).toInt()
                    if (target != before) scrollTo(scrollX, target)
                    // Chromium's exposed range can be zero/stale around a plain
                    // document load. Ask WebView's own page scroller when the
                    // reported range would swallow Down; at the true bottom it
                    // is a no-op. Never give the key back to its link traversal.
                    else if (!up) pageDown(false)
                }
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) verticalPress = null
        if (!hasFocus() || !hasWindowFocus()) {
            centerPress = null
            return false
        }
        if (code in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (actions.isEmpty() && centerPress == null) return false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                centerPress = CenterPress(code, event.deviceId, event.downTime, actions)
            } else if (event.action == KeyEvent.ACTION_UP) {
                val press = centerPress
                centerPress = null
                if (press != null && press.code == code && press.device == event.deviceId &&
                    press.downTime == event.downTime && !event.isCanceled && press.page === actions) {
                    val available = currentPageActions()
                    // The bottom pagination row is an explicit local action; retain
                    // its one-press behavior after the user scrolls to the end.
                    val more = bottomQuoteAction(available)
                    if (more != null) activatePageAction(more)
                    else if (available.isNotEmpty()) onKeyboardActions?.invoke(available)
                }
            }
            return true
        }
        // A different key invalidates an unfinished physical OK press.
        if (event.action == KeyEvent.ACTION_DOWN) centerPress = null
        return false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        handleReaderKey(event) || super.dispatchKeyEvent(event)

    private fun bottomQuoteAction(available: List<PageAction> = currentPageActions()): PageAction? =
        if (canScrollVertically(1)) null else available.firstOrNull {
            it.action is ReaderMarkup.Action.MoreQuotes || it.action === ReaderMarkup.Action.RetryBody
        }

    /** Physical D-pad focus belongs to the native WebView, not Chromium's
     * anchor. Paint the selected action's lower edge and corners on the
     * native foreground when that exact local pagination shortcut is armed.
     * The footer CSS keeps its bottom margin zero and body inset 8px,
     * allowing this accent to follow the real footer even at changed zoom.
     * No DOM scripting, focus traversal or page relayout is involved. */
    internal fun hasQuoteActionFocus(): Boolean =
        quoteFocusEnabled && hasFocus() && hasWindowFocus() && isShown &&
            progress == 100 && contentHeight > 0 && pendingScroll == null && bottomQuoteAction() != null

    override fun onDrawForeground(canvas: Canvas) {
        super.onDrawForeground(canvas)
        if (!hasQuoteActionFocus()) return
        @Suppress("DEPRECATION")
        val pageScale = scale.takeIf { it.isFinite() && it > 0f } ?: resources.displayMetrics.density
        val inset = 8f * pageScale
        val stroke = 3f * resources.displayMetrics.density
        val left = scrollX + inset + stroke / 2
        val right = scrollX + width - inset - stroke / 2
        val bottom = scrollY + height - inset - stroke / 2
        val corner = 12f * pageScale
        if (right <= left || bottom - corner < scrollY) return
        quoteFocusPaint.strokeWidth = stroke
        canvas.drawLine(left, bottom - corner, left, bottom, quoteFocusPaint)
        canvas.drawLine(left, bottom, right, bottom, quoteFocusPaint)
        canvas.drawLine(right, bottom, right, bottom - corner, quoteFocusPaint)
    }

    internal fun approvedImageCount(): Int = approvedResources.size

    internal fun currentPageActions(): List<PageAction> =
        actions.map { (id, action) -> PageAction(id, action, actionLabels[id]) }

    internal fun activatePageAction(choice: PageAction): Boolean {
        // Every render gets new opaque IDs. A picker for an older message or render
        // cannot activate an action from the replacement page.
        if (actions[choice.id] !== choice.action) return false
        onActionClicked?.invoke(choice.action)
        return true
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        if (!focused) centerPress = null
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        if (quoteFocusEnabled) invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (!hasWindowFocus) {
            centerPress = null
            verticalPress = null
        }
        super.onWindowFocusChanged(hasWindowFocus)
        if (quoteFocusEnabled) invalidate()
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
                if (quoteFocusEnabled) invalidate()
                if (url == null || url != readerPage || pendingScroll == null) return
                // The document is still local; wait for its layout rather than applying
                // the old scroll offset to a placeholder or another message.
                postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (readerPage == url) {
                            val newest = pendingScroll ?: return
                            pendingScroll = null
                            scrollTo(newest.first, newest.second)
                            if (quoteFocusEnabled) invalidate()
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
        actionLabels = emptyMap()
        centerPress = null
        verticalPress = null
        quoteFocusEnabled = false
        invalidate()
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
            else Triple("#F4EFE3", "#142A46", "#2459A7")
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
    fun showPlaceholder(text: String, retryLabel: String? = null) {
        readerPage = null
        pendingScroll = null
        lockNetwork()
        settings.textZoom = (Settings.textScale(context) * 100).toInt()
        setBackgroundColor(textBgColor())
        val retry = retryLabel?.let { label ->
            val id = "https://dmail-actions.invalid/${UUID.randomUUID()}/retry"
            actions = mapOf(id to ReaderMarkup.Action.RetryBody)
            actionLabels = mapOf(id to label)
            "<p class=\"dmail-quote-more\"><a href=\"$id\">${ReaderMarkup.escape(label)}</a></p>"
        }.orEmpty()
        quoteFocusEnabled = retryLabel != null
        quoteFocusOnLightBackground = Color.luminance(textBgColor()) > 0.35f
        quoteFocusPaint.color = if (quoteFocusOnLightBackground) Color.rgb(31, 86, 165) else Color.rgb(61, 139, 255)
        val doc = "<html><head>${headMeta(false)}<style>${baseCss()}</style></head>" +
                "<body><p>${ReaderMarkup.escape(text)}</p>$retry</body></html>"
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
        actionLabels = prepared.actionLabels
        // Use the reading surface (including a custom background), not just
        // app night mode. Both palettes have an obvious native focus accent.
        quoteFocusEnabled = actions.values.any { it is ReaderMarkup.Action.MoreQuotes }
        quoteFocusOnLightBackground = Color.luminance(textBgColor()) > 0.35f
        quoteFocusPaint.color = if (quoteFocusOnLightBackground)
            Color.rgb(31, 86, 165) else Color.rgb(61, 139, 255)
        if (prepared.resources.isNotEmpty()) {
            // Interceptor returns only approved synthetic resources; all other
            // traffic stays blocked by both the interceptor and restrictive CSP.
            settings.blockNetworkLoads = false
            settings.blockNetworkImage = false
            settings.loadsImagesAutomatically = true
        }
        val footer = if (prepared.limited) "<p><i>${ReaderMarkup.escape(limitedText)}</i></p>" else ""
        val body = prepared.body
        val notice = prepared.sourceNotice?.let { "<p><i>${ReaderMarkup.escape(it)}</i></p>" }.orEmpty()
        val doc = "<html><head>${headMeta(prepared.resources.isNotEmpty())}<style>${baseCss()}</style></head>" +
            "<body>$notice$body$footer</body></html>"
        readerRenderSequence++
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
            "pre{white-space:pre-wrap;line-height:1.22;word-wrap:break-word;font-family:$font;margin:0;}" +
            "a{color:$link;text-decoration:underline;}img{max-width:100%;height:auto;display:inline-block;}" +
            ".dmail-image-action,.dmail-image-status{display:block;padding:6px;margin:3px 0;" +
            "border:1px solid currentColor;border-radius:3px;white-space:normal;overflow-wrap:anywhere;}" +
            ".dmail-image-action:focus{outline:3px solid $link;}" +
            "table{max-width:100%;width:100%;table-layout:fixed;}blockquote{margin-inline:12px;}" +
            // Narrow displays must not force long link labels into three tiny
            // side-by-side cells. Preserve source order and every cell's content.
            "@media(max-width:360px){table,thead,tbody,tfoot,tr,td,th{display:block;width:auto;max-width:100%;}" +
            "tr{margin:4px 0;}td,th{padding:2px 0;}a{overflow-wrap:anywhere;}}" +
            ".dmail-quote{border-inline-start:2px solid currentColor;padding-inline-start:6px;margin:10px 0;}" +
            ".dmail-quote-header{font-size:0.82em;font-weight:bold;white-space:pre-wrap;margin-bottom:4px;}" +
            if (quoteFocusEnabled) {
                val border = if (quoteFocusOnLightBackground) "#8B9BB0" else "#46576C"
                val fill = if (quoteFocusOnLightBackground) "#E9E2D2" else "#161B22"
                val focus = if (quoteFocusOnLightBackground) "#1F56A5" else "#3D8BFF"
                val focusFill = if (quoteFocusOnLightBackground) "#D2E3F5" else "#1E2A3C"
                ".dmail-quote-more{margin:12px 0 0;}" +
                    ".dmail-quote-more a{display:block;padding:6px;border:1px solid $border;" +
                    "border-radius:3px;background:$fill;}" +
                    ".dmail-quote-more a:focus{outline:3px solid $focus;background:$focusFill;}"
            } else {
                ".dmail-quote-more{margin:12px 0;}.dmail-quote-more a{display:block;padding:6px;}" +
                    ".dmail-quote-more a:focus{outline:2px solid currentColor;}"
            }
    }
}
