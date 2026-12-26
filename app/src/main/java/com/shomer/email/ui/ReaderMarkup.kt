package com.shomer.email.ui

import com.shomer.email.mail.MailtoLink
import com.shomer.email.mail.MailText
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.UUID

/** No sender markup leaves this off-main parser; the viewer gets generated HTML and typed actions. */
internal object ReaderMarkup {
    sealed interface Action {
        data class Link(val url: String) : Action
        data class Image(val source: String) : Action
        data class MoreQuotes(val shown: Int) : Action
    }
    data class Prepared(val body: String, val sources: ReaderImages.Sources,
        val actions: Map<String, Action>, val resources: Map<String, ReaderImages.Raster>, val limited: Boolean,
        val quoteCount: Int = 0, val actionLabels: Map<String, String> = emptyMap())
    private const val MAX_INPUT = 256 * 1024
    private const val MAX_NODES = 5_000
    private const val MAX_ACTIONS = 512
    private const val MAX_OUTPUT = 768 * 1024
    private val styles = setOf("b", "strong", "i", "em", "u", "s", "code", "pre", "blockquote",
        "p", "div", "h1", "h2", "h3", "h4", "ul", "ol", "li", "table", "thead", "tbody", "tr", "td", "th", "span")
    private val blocks = setOf("p", "div", "pre", "blockquote", "li", "tr", "h1", "h2", "h3", "h4")
    private val hidden = setOf("script", "style", "template", "form", "iframe", "object", "embed", "svg", "math", "head",
        "audio", "video", "picture", "title", "meta", "link", "base")
    private val links = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"']{1,2048}|(?<![\w.])[A-Z0-9._%+\-]{1,128}@[A-Z0-9.\-]{1,190}\.[A-Z]{2,24}\b|(?<!\d)\+?\d[\d \t().\-]{7,25}\d(?!\d)""")

    fun prepare(plain: String?, html: String?, mode: SafeWebView.RenderMode, showLinks: Boolean,
                contacts: Boolean, images: Map<String, ReaderImages.Raster>,
                quoteLimit: Int = ReaderQuotes.PAGE, original: Boolean = false,
                moreLabel: String = "Load 3 more", checkActive: () -> Unit = {}): Prepared {
        val plainInput = plain.orEmpty()
        val detectedHtml = ReaderLiteralHtml.recognize(truncateUtf16(plainInput, MAX_INPUT))
        val useHtmlPart = !html.isNullOrBlank() &&
            (mode == SafeWebView.RenderMode.HTML || plain.isNullOrBlank() || detectedHtml != null)
        val markup = useHtmlPart || detectedHtml != null
        val rich = markup && mode == SafeWebView.RenderMode.HTML
        val input = if (useHtmlPart) html.orEmpty() else detectedHtml ?: plainInput
        val output = StringBuilder()
        val nonce = UUID.randomUUID().toString()
        val sources = linkedSetOf<String>()
        val resources = linkedMapOf<String, ReaderImages.Raster>()
        val actions = linkedMapOf<String, Action>()
        val actionLabels = linkedMapOf<String, String>()
        var sourceCount = 0
        var imageLimited = false
        var limited = input.length > MAX_INPUT || (!useHtmlPart && plainInput.length > MAX_INPUT)
        fun href(action: Action, label: String? = null): String? {
            if (actions.size >= MAX_ACTIONS) return null
            val id = "https://dmail-actions.invalid/$nonce/${actions.size}"
            actions[id] = action
            label?.take(180)?.filterNot(Char::isISOControl)?.trim()?.takeIf { it.isNotEmpty() }?.let { actionLabels[id] = it }
            return id
        }
        fun text(value: String, linkify: Boolean) {
            if (!linkify || (!showLinks && !contacts)) {
                output.append(escape(value))
                return
            }
            var end = 0
            for (word in links.findAll(value)) {
                if (output.length >= MAX_OUTPUT || actions.size >= MAX_ACTIONS) break
                val raw = word.value
                val url = when {
                    raw.startsWith("www.", true) -> if (showLinks) "https://$raw" else null
                    raw.startsWith("http://", true) || raw.startsWith("https://", true) -> raw.takeIf { showLinks }
                    '@' in raw -> if (contacts) MailtoLink.fromBareAddress(raw) else null
                    else -> if (contacts) dialLink(raw) else null
                }
                output.append(escape(value.substring(end, word.range.first)))
                val action = url?.let { href(Action.Link(it), raw) }
                if (action == null) output.append(escape(raw))
                else output.append("<a href=\"$action\">${escape(raw)}</a>")
                end = word.range.last + 1
            }
            output.append(escape(value.substring(end)))
        }
        fun image(raw: String, linkedHref: String? = null) {
            if (mode == SafeWebView.RenderMode.TEXT) return
            val source = raw.trim()
            if (++sourceCount > ReaderImages.MAX_IMAGES || !ReaderImages.allowedReference(source)) {
                imageLimited = true
                return
            }
            sources.add(source)
            val raster = images[source]
            if (raster != null) {
                val url = "${ReaderImages.ORIGIN}/$nonce/${resources.size}"
                resources[url] = raster
                if (linkedHref != null) output.append("<a href=\"$linkedHref\">")
                output.append("<img src=\"$url\" alt=\"\">")
                if (linkedHref != null) output.append("</a>")
            } else {
                val action = href(Action.Image(source))
                if (action == null) imageLimited = true
                else output.append("<a href=\"$action\">[image]</a>")
            }
        }
        val truncated = truncateUtf16(input, MAX_INPUT)
        var quoteCount = 0
        var moreAction: String? = null
        fun closePart() { if (!rich) output.append("</pre>") }
        fun openPart() { if (!rich) output.append("<pre>") }
        fun openQuote(header: String?) {
            output.append("<div class=\"dmail-quote\">")
            if (header != null) {
                output.append("<div class=\"dmail-quote-header\">")
                output.append(escape(header))
                output.append("</div>")
            }
            openPart()
        }
        fun closeQuote() {
            closePart()
            output.append("</div>")
        }
        fun <T> compact(plan: ReaderQuotes.Plan<T>, render: (T) -> Unit) {
            quoteCount = plan.prior.size
            val shown = quoteLimit.coerceIn(ReaderQuotes.PAGE, maxOf(ReaderQuotes.PAGE, quoteCount))
            // Reserve the pagination action before untrusted content fills the action budget.
            moreAction = if (shown < quoteCount) href(Action.MoreQuotes(shown)) else null
            openPart()
            render(plan.current)
            closePart()
            for (part in plan.prior.take(shown)) {
                if (output.length >= MAX_OUTPUT || limited) { limited = true; break }
                openQuote(part.header)
                render(part.body)
                closeQuote()
            }
        }
        if (!markup) {
            val plan = if (!limited && !original) ReaderQuotes.plain(truncated, checkActive) else null
            if (plan == null) { openPart(); text(truncated, linkify = true) }
            else compact(plan) { text(it, linkify = true) }
            if (mode == SafeWebView.RenderMode.TEXT_IMG && !html.isNullOrBlank()) {
                // Multipart/alternative often supplies both plain text and HTML.
                // Keep the plain version; only surface image placeholders from the alternate.
                if (plan != null) openPart()
                val root = MailText.parsedBody(truncateUtf16(html, MAX_INPUT))
                val nodes = ArrayDeque<Node>()
                root.childNodes().asReversed().forEach(nodes::addLast)
                var inspected = 0
                while (nodes.isNotEmpty() && inspected++ < MAX_NODES && sourceCount <= ReaderImages.MAX_IMAGES) {
                    if (inspected % 64 == 0) checkActive()
                    val next = nodes.removeLast() as? Element ?: continue
                    if (next.normalName() in hidden) continue
                    if (next.normalName() == "img") {
                        val count = sources.size
                        image(next.attr("src"))
                        if (sources.size > count) output.append('\n')
                    } else next.childNodes().asReversed().forEach(nodes::addLast)
                }
                if (nodes.isNotEmpty()) imageLimited = true
                if (plan != null) closePart()
            }
            if (plan == null) closePart()
        } else {
            val root = MailText.parsedBody(truncated)
            data class Frame(val node: Node, val insideAnchor: Boolean, val anchor: String? = null,
                             val close: String? = null)
            var count = 0
            fun lineBreak() {
                if (output.isNotEmpty() && output.last() != '\n') output.append('\n')
            }
            fun renderNodes(nodes: List<Node>) {
                val stack = ArrayDeque<Frame>()
                nodes.asReversed().forEach { stack.addLast(Frame(it, false)) }
                while (stack.isNotEmpty()) {
                    if (count++ % 64 == 0) checkActive()
                    val (node, insideAnchor, anchor, close) = stack.removeLast()
                    if (close != null) { output.append(close); continue }
                    if (count > MAX_NODES || output.length >= MAX_OUTPUT) { limited = true; break }
                    when (node) {
                        is TextNode -> {
                            // Link only the text itself, not an enclosing sender subtree.
                            // Images within <a> have a separate deliberate image action:
                            // generating nested anchors produces invalid HTML and focus loops.
                            if (anchor != null && node.wholeText.isNotBlank()) {
                                output.append("<a href=\"$anchor\">")
                                text(node.wholeText, false)
                                output.append("</a>")
                            } else text(node.wholeText, !insideAnchor)
                        }
                        is Element -> {
                            val tag = node.normalName()
                            if (tag in hidden) continue
                            if (tag == "img") { image(node.attr("src"), anchor); continue }
                            if (tag == "br" || tag == "hr") { output.append("<br>"); continue }
                            if (!rich && (tag in blocks || tag in setOf("td", "th"))) lineBreak()
                            if (!rich && tag == "li") output.append("• ")
                            val nextAnchor = if (tag == "a" && !insideAnchor) {
                                safeLink(node.attr("href"), showLinks, contacts)?.let {
                                    href(Action.Link(it), anchorLabel(node))
                                }
                            } else anchor
                            val actual = if (rich && tag in styles) tag.also { output.append("<$it>") } else null
                            if (actual != null) stack.addLast(Frame(node, insideAnchor, anchor, "</$actual>"))
                            else if (!rich && (tag in blocks || tag in setOf("td", "th")))
                                stack.addLast(Frame(node, insideAnchor, anchor, "\n"))
                            node.childNodes().asReversed().forEach {
                                stack.addLast(Frame(it, insideAnchor || tag == "a", nextAnchor))
                            }
                        }
                    }
                }
            }
            val plan = if (!limited && !original) ReaderQuotes.html(root, checkActive) else null
            if (plan == null) { openPart(); renderNodes(root.childNodes()); closePart() }
            else compact(plan, ::renderNodes)
        }
        if (!limited) moreAction?.let { more ->
            output.append("<p class=\"dmail-quote-more\"><a href=\"$more\">${escape(moreLabel)}</a></p>")
        }
        if (output.length > MAX_OUTPUT) { output.setLength(MAX_OUTPUT); limited = true }
        if (limited) moreAction?.let { actions.remove(it); actionLabels.remove(it) }
        return Prepared(
            output.toString(),
            ReaderImages.Sources(sources.toList(), imageLimited), actions, resources, limited, quoteCount, actionLabels
        )
    }

    /** Labels may only summarize text the reader would render. In particular,
     * don't include script/form/template/other suppressed descendants in the picker. */
    private fun anchorLabel(element: Element): String {
        val pending = ArrayDeque<Node>()
        element.childNodes().asReversed().forEach(pending::addLast)
        val label = StringBuilder()
        var visited = 0
        while (pending.isNotEmpty() && visited++ < 128 && label.length < 180) {
            when (val node = pending.removeLast()) {
                is TextNode -> {
                    if (label.isNotEmpty() && !label.last().isWhitespace()) label.append(' ')
                    label.append(node.wholeText.take(180 - label.length))
                }
                is Element -> if (node.normalName() !in hidden && node.normalName() != "img")
                    node.childNodes().asReversed().forEach(pending::addLast)
            }
        }
        return label.toString().trim().replace(Regex("\\s+"), " ")
    }

    private fun truncateUtf16(value: String, max: Int): String = value.take(
        if (value.length > max && value[max - 1].isHighSurrogate()) max - 1 else max
    )

    private fun safeLink(raw: String, showLinks: Boolean, contacts: Boolean): String? {
        val href = raw.trim()
        if (href.length !in 1..8192 || href.any { it.isISOControl() }) return null
        return when {
            href.startsWith("http://", true) || href.startsWith("https://", true) -> href.takeIf { showLinks }
            href.startsWith("mailto:", true) -> href.takeIf { contacts && MailtoLink.parse(it) != null }
            href.startsWith("tel:", true) && contacts -> dialLink(href.substringAfter(':'))
            else -> null
        }
    }

    private fun dialLink(number: String): String? {
        if (number.length !in 9..32 || number.any { it !in "+0123456789 -.()" } || '+' in number.drop(1)) return null
        val digits = number.filter { it in '0'..'9' }
        return if (digits.length in 9..15) "tel:" + (if (number.startsWith('+')) "+" else "") + digits else null
    }

    fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
