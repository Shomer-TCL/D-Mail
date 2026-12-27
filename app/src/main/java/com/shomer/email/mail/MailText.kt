package com.shomer.email.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/** Non-networked conversion for a quoted copy of an HTML-only message. */
object MailText {
    private val breaks = setOf("p", "div", "pre", "blockquote", "li", "tr", "br", "hr", "h1", "h2", "h3", "h4")
    private val hidden = setOf("script", "style", "template", "form", "iframe", "object", "embed", "svg", "math", "head")
    internal fun parsedBody(html: String, maxDepth: Int = 64): Element =
        Jsoup.parse(html.take(BodyExtractor.MAX_BODY_BYTES), "",
            Parser.htmlParser().setMaxDepth(maxDepth.coerceIn(64, 256))).body()

    data class PlainCopy(val text: String, val truncated: Boolean)

    fun htmlToPlain(html: String): String = htmlToPlainCopy(html).text

    fun htmlToPlainCopy(html: String): PlainCopy {
        val root = parsedBody(html)
        val stack = ArrayDeque<Pair<Node, Boolean>>()
        val text = StringBuilder()
        root.childNodes().asReversed().forEach { stack.addLast(it to false) }
        var visited = 0
        while (stack.isNotEmpty() && visited++ < 5_000 && text.length < BodyExtractor.MAX_BODY_BYTES) {
            val (node, close) = stack.removeLast()
            if (close) {
                if (text.isNotEmpty() && text.last() != '\n') text.append('\n')
                continue
            }
            when (node) {
                is TextNode -> text.append(node.wholeText)
                is Element -> {
                    val tag = node.normalName()
                    if (tag in hidden) continue
                    if (tag in breaks) {
                        if (text.isNotEmpty() && text.last() != '\n') text.append('\n')
                        stack.addLast(node to true)
                    }
                    node.childNodes().asReversed().forEach { stack.addLast(it to false) }
                }
            }
        }
        val budget = BodyExtractor.MAX_BODY_BYTES
        val truncated = html.length > budget || stack.isNotEmpty() || text.length > budget
        var end = minOf(text.length, budget)
        if (end < text.length && end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return PlainCopy(text.substring(0, end).trim(), truncated)
    }
}
