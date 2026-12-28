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
        data object RetryBody : Action
    }
    data class Prepared(val body: String, val sources: ReaderImages.Sources,
        val actions: Map<String, Action>, val resources: Map<String, ReaderImages.Raster>, val limited: Boolean,
        val quoteCount: Int = 0, val actionLabels: Map<String, String> = emptyMap(),
        val sourceNotice: String? = null)
    data class ImagePresentation(
        val embedded: String = "Embedded image · OK to load",
        val external: String = "External image · OK to load",
        val loading: String = "Loading image…",
        val retry: String = "Image not loaded · Retry",
        val refused: String = "Image unavailable",
        val loadingSources: Set<String> = emptySet(),
        val failures: Map<String, ReaderImages.Failure> = emptyMap(),
        val automaticEnabled: Boolean = false,
        val automaticAttempted: Set<String> = emptySet()
    )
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
                moreLabel: String = "Load 3 more", imagePresentation: ImagePresentation = ImagePresentation(),
                uncompactedLabel: String = "Remaining quoted text (not compacted)",
                plainPartial: Boolean = false, htmlPartial: Boolean = false, attachmentsPartial: Boolean = false,
                partialLabel: String = "Only part of the original message is available. The original remains unchanged.",
                alternateLabel: String = "Formatted content is incomplete. Showing the complete text alternative.",
                structureLabel: String = "Some message parts may be missing. The original remains unchanged.",
                checkActive: () -> Unit = {}): Prepared {
        val plainInput = plain.orEmpty()
        val detectedHtml = ReaderLiteralHtml.recognize(truncateUtf16(plainInput, MAX_INPUT))
        // The two image-bearing visual styles consume one canonical HTML
        // alternative, keeping actual image positions, headings and quotes.
        // Text only retains genuine plain text if supplied. A malformed document
        // in a plain MIME part still goes through the bounded HTML parser.
        val completePlain = plainInput.isNotBlank() && !plainPartial
        val completeHtml = !html.isNullOrBlank() && !htmlPartial
        val preferHtml = mode.images || plain.isNullOrBlank() || detectedHtml != null
        // The complete alternate remains readable even when the preferred
        // representation hit its extraction or combined-cache budget.
        val useHtmlPart = !html.isNullOrBlank() && when {
            completePlain && htmlPartial -> false
            completeHtml && plainPartial -> true
            // A tiny HTML remainder may be all that fits alongside a
            // full-budget plain prefix. Do not make it the primary reader
            // body: preserve the readable plain prefix and its quote plan.
            plainInput.isNotBlank() && plainPartial && htmlPartial && detectedHtml == null -> false
            else -> preferHtml
        }
        val selectedPartial = if (useHtmlPart) htmlPartial else plainPartial
        var sourcePartial = selectedPartial
        val fallbackFromHtml = preferHtml && !useHtmlPart && htmlPartial && completePlain
        val markup = useHtmlPart || detectedHtml != null
        val rich = markup && mode.formatted
        val input = if (useHtmlPart) html.orEmpty() else detectedHtml ?: plainInput
        val output = StringBuilder()
        val nonce = UUID.randomUUID().toString()
        val sources = linkedSetOf<String>()
        val resources = linkedMapOf<String, ReaderImages.Raster>()
        val actions = linkedMapOf<String, Action>()
        val actionLabels = linkedMapOf<String, String>()
        val imageActionIds = linkedMapOf<String, String>()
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
        // Only the small automatic page may display a pending placeholder.
        // Later references must remain individual actions, not perpetual
        // "Loading image…" labels after the automatic budget is exhausted.
        val automaticPage = linkedSetOf<String>()
        val automaticSlots = (ReaderImages.MAX_IMAGES - imagePresentation.automaticAttempted.size).coerceAtLeast(0)
        fun image(raw: String, linkedHref: String? = null) {
            if (!mode.images) return
            val source = raw.trim()
            if (!ReaderImages.allowedReference(source) ||
                source !in sources && sources.size >= ReaderImages.MAX_REFERENCES) {
                imageLimited = true
                return
            }
            val raster = images[source]
            if (raster != null) {
                sources.add(source)
                val url = "${ReaderImages.ORIGIN}/$nonce/${resources.size}"
                // Preserve repeated visual positions but reuse the exact raster URL.
                val local = resources.entries.firstOrNull { it.value === raster }?.key ?: url.also { resources[it] = raster }
                if (linkedHref != null) output.append("<a href=\"$linkedHref\">")
                output.append("<img src=\"$local\" alt=\"\">")
                if (linkedHref != null) output.append("</a>")
                return
            }
            val failure = imagePresentation.failures[source]
            val eligibleAutomatic = imagePresentation.automaticEnabled &&
                source !in imagePresentation.automaticAttempted && failure == null &&
                (if (ReaderImages.embedded(source)) mode.autoEmbedded else mode.autoRemote)
            val pendingAutomatic = eligibleAutomatic &&
                (source in automaticPage || automaticPage.size < automaticSlots && automaticPage.add(source))
            val loading = source in imagePresentation.loadingSources || pendingAutomatic
            val label = when {
                loading -> imagePresentation.loading
                failure == ReaderImages.Failure.TOO_LARGE || failure == ReaderImages.Failure.UNSUPPORTED -> imagePresentation.refused
                failure != null -> imagePresentation.retry
                ReaderImages.embedded(source) -> imagePresentation.embedded
                else -> imagePresentation.external
            }
            if (loading || failure == ReaderImages.Failure.TOO_LARGE ||
                failure == ReaderImages.Failure.UNSUPPORTED) {
                sources.add(source)
                output.append("<span class=\"dmail-image-status\">${escape(label)}</span>")
            } else {
                val action = imageActionIds[source] ?: href(Action.Image(source), label)?.also { imageActionIds[source] = it }
                if (action == null) imageLimited = true
                else {
                    sources.add(source)
                    output.append("<a class=\"dmail-image-action\" href=\"$action\">${escape(label)}</a>")
                }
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
                val header = if (part.uncompacted) listOfNotNull(uncompactedLabel, part.header).joinToString("\n")
                    else part.header
                openQuote(header)
                render(part.body)
                closeQuote()
            }
        }
        if (!markup) {
            val plan = if (!limited && !original) ReaderQuotes.plain(truncated, checkActive) else null
            if (plan == null) { openPart(); text(ReaderPlainLayout.plain(truncated), linkify = true) }
            else compact(plan) { text(ReaderPlainLayout.plain(it), linkify = true) }
            if (plan == null) closePart()
        } else {
            val root = MailText.parsedBody(truncated, maxDepth = ReaderQuotes.HTML_PARSE_DEPTH)
            if (useHtmlPart && plainInput.isNotBlank() && detectedHtml == null &&
                !hasVisibleText(root, checkActive)) {
                // Image-only/empty HTML alternate does not replace the actual
                // plaintext message. No placement is invented: render that
                // part first, then the separately supplied visual document.
                output.append("<pre>")
                text(ReaderPlainLayout.plain(truncateUtf16(plainInput, MAX_INPUT)), linkify = true)
                output.append("</pre>")
                if (plainInput.length > MAX_INPUT) limited = true
                if (plainPartial) sourcePartial = true
            }
            data class Frame(val node: Node, val insideAnchor: Boolean, val anchor: String? = null,
                             val close: String? = null, val boundary: Int = 0, val preformatted: Boolean = false)
            var count = 0
            fun renderNodes(nodes: List<Node>) {
                val flow = ReaderPlainLayout.Flow { output.append(it) }
                val stack = ArrayDeque<Frame>()
                nodes.asReversed().forEach { stack.addLast(Frame(it, false)) }
                while (stack.isNotEmpty()) {
                    if (count++ % 64 == 0) checkActive()
                    val (node, insideAnchor, anchor, close, boundary, preformatted) = stack.removeLast()
                    if (close != null) { output.append(close); continue }
                    if (boundary > 0) { flow.boundary(boundary); continue }
                    if (count > MAX_NODES || output.length >= MAX_OUTPUT) { limited = true; break }
                    when (node) {
                        is TextNode -> {
                            // Link only the text itself, not an enclosing sender subtree.
                            // Images within <a> have a separate deliberate image action.
                            fun emit(value: String) {
                                if (anchor != null && value.isNotBlank()) {
                                    output.append("<a href=\"$anchor\">")
                                    text(value, false)
                                    output.append("</a>")
                                } else text(value, !insideAnchor)
                            }
                            if (rich) emit(node.wholeText)
                            else flow.text(node.wholeText, preformatted, ::emit)
                        }
                        is Element -> {
                            val tag = node.normalName()
                            if (tag in hidden) continue
                            if (tag == "img") {
                                if (rich) image(node.attr("src"), anchor)
                                else if (mode.images) flow.atomic {
                                    val before = output.length
                                    image(node.attr("src"), anchor)
                                    output.length > before
                                }
                                continue
                            }
                            if (tag == "br" || tag == "hr") {
                                if (rich) output.append("<br>") else flow.hardBreak()
                                continue
                            }
                            val breakLines = if (rich) 0 else when (tag) {
                                "p", "h1", "h2", "h3", "h4", "blockquote" -> 2
                                in blocks, "td", "th" -> 1
                                else -> 0
                            }
                            if (breakLines > 0) flow.boundary(breakLines)
                            if (!rich && tag == "li") flow.text("• ", false) { text(it, false) }
                            val nextAnchor = if (tag == "a" && !insideAnchor) {
                                safeLink(node.attr("href"), showLinks, contacts)?.let {
                                    href(Action.Link(it), anchorLabel(node))
                                }
                            } else anchor
                            val actual = if (rich && tag in styles) tag.also { output.append("<$it>") } else null
                            if (actual != null) stack.addLast(Frame(node, insideAnchor, anchor, "</$actual>"))
                            else if (breakLines > 0) stack.addLast(Frame(node, insideAnchor, anchor, boundary = breakLines))
                            node.childNodes().asReversed().forEach {
                                stack.addLast(Frame(it, insideAnchor || tag == "a", nextAnchor,
                                    preformatted = preformatted || tag == "pre"))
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
        if (output.length > MAX_OUTPUT) {
            val end = if (output[MAX_OUTPUT - 1].isHighSurrogate()) MAX_OUTPUT - 1 else MAX_OUTPUT
            output.setLength(end)
            limited = true
        }
        if (limited) moreAction?.let { actions.remove(it); actionLabels.remove(it) }
        if (limited && useHtmlPart && completePlain) {
            // Even a fully fetched HTML part can exceed bounded DOM/output
            // limits. Prefer the independent complete text alternative rather
            // than showing a broken formatting-heavy fragment.
            return prepare(plain, null, mode, showLinks, contacts, images, quoteLimit, original,
                moreLabel, imagePresentation, uncompactedLabel, plainPartial = false, htmlPartial = true,
                attachmentsPartial = attachmentsPartial, partialLabel = partialLabel,
                alternateLabel = alternateLabel, structureLabel = structureLabel, checkActive = checkActive)
        }
        return Prepared(
            output.toString(),
            ReaderImages.Sources(sources.toList(), imageLimited), actions, resources, limited, quoteCount, actionLabels,
            buildList {
                if (sourcePartial) add(partialLabel)
                if (fallbackFromHtml) add(alternateLabel)
                if (attachmentsPartial) add(structureLabel)
            }.takeIf { it.isNotEmpty() }?.joinToString(" ")
        )
    }

    /** Labels may only summarize text the reader would render. In particular,
     * don't include script/form/template/other suppressed descendants in the picker. */
    private fun hasVisibleText(root: Element, checkActive: () -> Unit): Boolean {
        val nodes = ArrayDeque<Node>()
        root.childNodes().asReversed().forEach(nodes::addLast)
        var visited = 0
        while (nodes.isNotEmpty() && visited++ < MAX_NODES) {
            if (visited % 64 == 0) checkActive()
            when (val node = nodes.removeLast()) {
                is TextNode -> if (node.wholeText.isNotBlank()) return true
                is Element -> if (node.normalName() !in hidden)
                    node.childNodes().asReversed().forEach(nodes::addLast)
            }
        }
        return false
    }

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
