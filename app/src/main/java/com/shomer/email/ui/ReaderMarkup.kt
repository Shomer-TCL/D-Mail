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
    }
    data class Prepared(val body: String, val sources: ReaderImages.Sources,
        val actions: Map<String, Action>, val resources: Map<String, ReaderImages.Raster>, val limited: Boolean)
    private const val MAX_INPUT = 256 * 1024
    private const val MAX_NODES = 5_000
    private const val MAX_ACTIONS = 512
    private const val MAX_OUTPUT = 768 * 1024
    private val styles = setOf("b", "strong", "i", "em", "u", "s", "code", "pre", "blockquote",
        "p", "div", "h1", "h2", "h3", "h4", "ul", "ol", "li", "table", "thead", "tbody", "tr", "td", "th", "span")
    private val blocks = setOf("p", "div", "pre", "blockquote", "li", "tr", "h1", "h2", "h3", "h4")
    private val hidden = setOf("script", "style", "template", "form", "iframe", "object", "embed", "svg", "math", "head",
        "audio", "video", "picture")
    private val links = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"']{1,2048}|(?<![\w.])[A-Z0-9._%+\-]{1,128}@[A-Z0-9.\-]{1,190}\.[A-Z]{2,24}\b|(?<!\d)\+?\d[\d \t().\-]{7,25}\d(?!\d)""")

    fun prepare(plain: String?, html: String?, mode: SafeWebView.RenderMode, showLinks: Boolean,
                contacts: Boolean, images: Map<String, ReaderImages.Raster>,
                checkActive: () -> Unit = {}): Prepared {
        val markup = !html.isNullOrBlank() && (mode == SafeWebView.RenderMode.HTML || plain.isNullOrBlank())
        val rich = markup && mode == SafeWebView.RenderMode.HTML
        val input = (if (markup) html else plain).orEmpty()
        val output = StringBuilder()
        val nonce = UUID.randomUUID().toString()
        val sources = linkedSetOf<String>()
        val resources = linkedMapOf<String, ReaderImages.Raster>()
        val actions = linkedMapOf<String, Action>()
        var sourceCount = 0
        var imageLimited = false
        var limited = input.length > MAX_INPUT
        fun href(action: Action): String? {
            if (actions.size >= MAX_ACTIONS) return null
            val id = "https://dmail-actions.invalid/$nonce/${actions.size}"
            actions[id] = action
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
                val action = url?.let { href(Action.Link(it)) }
                if (action == null) output.append(escape(raw))
                else output.append("<a href=\"$action\">${escape(raw)}</a>")
                end = word.range.last + 1
            }
            output.append(escape(value.substring(end)))
        }
        fun image(raw: String) {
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
                output.append("<img src=\"$url\" alt=\"\">")
            } else {
                val action = href(Action.Image(source))
                if (action == null) imageLimited = true
                else output.append("<a href=\"$action\">[image]</a>")
            }
        }
        val truncated = truncateUtf16(input, MAX_INPUT)
        if (!markup) {
            text(truncated, linkify = true)
            if (mode == SafeWebView.RenderMode.TEXT_IMG && !html.isNullOrBlank()) {
                // Multipart/alternative often supplies both plain text and HTML.
                // Keep the plain version; only surface image placeholders from the alternate.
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
            }
        } else {
            val root = MailText.parsedBody(truncated)
            data class Frame(val node: Node, val insideAnchor: Boolean, val close: String? = null)
            val stack = ArrayDeque<Frame>()
            root.childNodes().asReversed().forEach { stack.addLast(Frame(it, false)) }
            var count = 0
            while (stack.isNotEmpty()) {
                if (count++ % 64 == 0) checkActive()
                val (node, insideAnchor, close) = stack.removeLast()
                if (close != null) { output.append(close); continue }
                if (count > MAX_NODES || output.length >= MAX_OUTPUT) { limited = true; break }
                when (node) {
                    is TextNode -> text(node.wholeText, !insideAnchor)
                    is Element -> {
                        val tag = node.normalName()
                        if (tag in hidden) continue
                        if (tag == "img") { image(node.attr("src")); continue }
                        if (tag == "br" || tag == "hr") { output.append("<br>"); continue }
                        if (tag in blocks && !rich) output.append('\n')
                        val actual = when {
                            tag == "a" && !insideAnchor -> safeLink(node.attr("href"), showLinks, contacts)
                                ?.let { href(Action.Link(it)) }
                                ?.also { output.append("<a href=\"$it\">") }?.let { "a" }
                            rich && tag in styles -> tag.also { output.append("<$it>") }
                            else -> null
                        }
                        if (actual != null) stack.addLast(Frame(node, insideAnchor, "</$actual>"))
                        node.childNodes().asReversed().forEach { stack.addLast(Frame(it, insideAnchor || tag == "a")) }
                    }
                }
            }
        }
        if (output.length > MAX_OUTPUT) { output.setLength(MAX_OUTPUT); limited = true }
        return Prepared(
            if (rich) output.toString() else "<pre>$output</pre>",
            ReaderImages.Sources(sources.toList(), imageLimited), actions, resources, limited
        )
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
