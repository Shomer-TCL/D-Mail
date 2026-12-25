package com.shomer.email.ui

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/** Display-only partitioning. A plan is offered only for an unambiguous trailing quote chain.
 * Original storage and the normal renderer are deliberately untouched on a failed parse. */
internal object ReaderQuotes {
    const val PAGE = 3
    private const val MAX_DEPTH = 64
    private const val MAX_LINES = 12_000
    private const val MAX_NODES = 5_000
    private val attribution = Regex("""(?i)^On\s+.{1,500}\s+wrote:\s*$""")
    private val forwarded = Regex("""(?i)^(?:-{2,}\s*(?:forwarded message|original message)\s*-{2,}|begin forwarded message:)\s*$""")
    private val forwardHeader = Regex("""(?i)^(?:from|date|sent|to|cc|subject|reply-to):\s+\S.*$""")

    data class Part<T>(val body: T, val header: String? = null)
    data class Plan<T>(val current: T, val prior: List<Part<T>>)

    private data class Line(val raw: String, val end: String, val depth: Int, val body: String) {
        val blank get() = body.isBlank()
    }

    private fun parseLine(raw: String, end: String): Line {
        var cursor = 0
        var depth = 0
        while (cursor < raw.length && raw[cursor] == '>') {
            cursor++
            depth++
            var next = cursor
            while (next < raw.length && (raw[next] == ' ' || raw[next] == '\t')) next++
            if (next < raw.length && raw[next] == '>') cursor = next
            else {
                // Only the ordinary separator space belongs to the quote marker;
                // keep indentation of the quoted message's actual text.
                if (cursor < raw.length && raw[cursor] == ' ') cursor++
                break
            }
        }
        return Line(raw, end, depth, raw.substring(cursor))
    }

    fun plain(input: String, checkActive: () -> Unit = {}): Plan<String>? {
        // Preserve exact current-message characters and line endings. Use offsets rather
        // than splitting on every possible Unicode line-breaking character.
        val lines = ArrayList<Line>()
        var start = 0
        while (start < input.length) {
            if (lines.size >= MAX_LINES) return null
            if (lines.size % 64 == 0) checkActive()
            var stop = start
            while (stop < input.length && input[stop] != '\r' && input[stop] != '\n') stop++
            val end = if (stop < input.length && input[stop] == '\r' &&
                stop + 1 < input.length && input[stop + 1] == '\n') stop + 2
                else if (stop < input.length) stop + 1 else stop
            lines.add(parseLine(input.substring(start, stop), input.substring(stop, end)))
            start = end
        }
        val first = lines.indexOfFirst { !it.blank && (it.depth > 0 || forwarded.matches(it.body.trim())) }
        if (first < 0) return null
        var boundary = first
        var blankStart = first
        var markedBlank = false
        while (blankStart > 0 && lines[blankStart - 1].blank) {
            blankStart--
            if (lines[blankStart].depth > 0) markedBlank = true
        }
        if (markedBlank) boundary = blankStart
        // A reply attribution belongs to the following quote, not the new message.
        if (lines[first].depth == 1) {
            var previous = boundary - 1
            while (previous >= 0 && lines[previous].blank && lines[previous].depth == 0) previous--
            if (previous >= 0 && lines[previous].depth == 0 && attribution.matches(lines[previous].body.trim()))
                boundary = previous
        }
        val current = lines.subList(0, boundary).joinToString("") { it.raw + it.end }
        // A quote chain without any current text could be a pasted excerpt. Show original.
        if (current.isBlank()) return null
        val prior = ArrayList<Part<String>>()
        var level = -1
        var header: String? = null
        var body = StringBuilder()
        var pendingBlank = StringBuilder()
        fun commit(): Boolean {
            if (body.isBlank()) return false
            prior.add(Part(body.toString(), header))
            body = StringBuilder()
            pendingBlank = StringBuilder()
            header = null
            return prior.size < MAX_DEPTH
        }
        var i = boundary
        while (i < lines.size) {
            if (i % 64 == 0) checkActive()
            val line = lines[i]
            if (line.depth > MAX_DEPTH) return null
            if (line.blank) {
                // Strip marker-only lines. Keep a single actual blank paragraph between
                // content lines in the same section, but not rows of empty quote chevrons.
                if (line.depth == 0 && body.isNotEmpty() && pendingBlank.isEmpty()) pendingBlank.append(line.end)
                i++
                continue
            }
            val value = line.body.trim()
            if (forwarded.matches(value)) {
                if (level >= 0 && line.depth != level) return null
                if (level >= 0 && !commit()) return null
                level = line.depth
                val metadata = ArrayList<String>()
                var next = i + 1
                while (next < lines.size && metadata.size < 8) {
                    val candidate = lines[next]
                    if (candidate.depth != level || !forwardHeader.matches(candidate.body.trim())) break
                    metadata.add(candidate.body)
                    next++
                }
                // No inferred author/date from a loose separator.
                if (metadata.none { it.startsWith("From:", true) } ||
                    metadata.none { it.startsWith("Date:", true) || it.startsWith("Sent:", true) }) return null
                header = (listOf(line.body) + metadata).joinToString("\n")
                i = next
                continue
            }
            if (attribution.matches(value)) {
                var next = i + 1
                while (next < lines.size && lines[next].blank) next++
                if (next == lines.size || lines[next].depth != line.depth + 1 ||
                    (level >= 0 && line.depth != level) || (level < 0 && line.depth != 0)) return null
                if (level >= 0 && !commit()) return null
                level = line.depth + 1
                header = line.body
                i = next
                continue
            }
            if (level < 0) {
                if (line.depth != 1) return null
                level = 1
            } else if (line.depth == level + 1) {
                if (!commit()) return null
                level++
            } else if (line.depth != level) {
                // Outdented nonblank text can be an inline answer or signature of the
                // current author. Never hide it inside a compact history.
                return null
            }
            body.append(pendingBlank)
            pendingBlank.clear()
            body.append(line.body).append(line.end)
            i++
        }
        if (!commit() || prior.isEmpty()) return null
        return Plan(current, prior)
    }

    /**
     * Peel trailing structural blockquotes only. A surrounding quote wrapper div may
     * contain an exact attribution and whitespace, but arbitrary sibling content,
     * inline replies and formatting spanning a boundary cause a full-render fallback.
     * Nodes continue through ReaderMarkup's normal sanitizer; no sender HTML is emitted.
     */
    fun html(root: Element, checkActive: () -> Unit = {}): Plan<List<Node>>? {
        var inspected = 0
        val stack = ArrayDeque<Node>()
        root.childNodes().asReversed().forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            if (++inspected > MAX_NODES) return null
            if (inspected % 64 == 0) checkActive()
            stack.removeLast().childNodes().asReversed().forEach(stack::addLast)
        }
        fun blank(node: Node): Boolean = (node is TextNode && node.wholeText.isBlank()) ||
            (node is Element && node.normalName() == "br")
        fun quote(node: Node) = node is Element && node.normalName() == "blockquote"
        fun label(node: Node): String? {
            val value = when (node) {
                is TextNode -> node.wholeText
                is Element -> {
                    if (node.normalName() !in setOf("div", "p", "span")) return null
                    val pending = ArrayDeque<Node>()
                    node.childNodes().asReversed().forEach(pending::addLast)
                    var count = 0
                    while (pending.isNotEmpty()) {
                        if (++count > 64) return null
                        val child = pending.removeLast()
                        if (child is TextNode) continue
                        if (child !is Element || child.normalName() !in setOf("span", "a", "b", "strong", "em", "i", "u", "br")) return null
                        child.childNodes().asReversed().forEach(pending::addLast)
                    }
                    node.text()
                }
                else -> return null
            }.trim()
            return value.takeIf(attribution::matches)
        }
        data class Split(val prefix: List<Node>, val quote: Element, val header: String?)
        fun split(nodes: List<Node>): Split? {
            val last = nodes.indexOfLast { !blank(it) }
            if (last < 0) return null
            val end = nodes[last]
            var q: Element? = null
            var head: String? = null
            var cut = last
            if (quote(end)) {
                q = end as Element
                val prev = nodes.subList(0, last).indexOfLast { !blank(it) }
                if (prev >= 0) label(nodes[prev])?.let { head = it; cut = prev }
            } else if (end is Element && end.normalName() == "div") {
                val children = end.childNodes().filterNot(::blank)
                if (children.size in 1..2 && quote(children.last()) &&
                    (children.size == 1 || label(children.first()) != null)) {
                    q = children.last() as Element
                    if (children.size == 2) head = label(children.first())
                }
            }
            if (q == null) return null
            return Split(nodes.subList(0, cut), q, head)
        }
        fun hasQuote(nodes: List<Node>): Boolean {
            val pending = ArrayDeque<Node>()
            nodes.asReversed().forEach(pending::addLast)
            while (pending.isNotEmpty()) {
                val node = pending.removeLast()
                if (quote(node)) return true
                node.childNodes().asReversed().forEach(pending::addLast)
            }
            return false
        }
        val first = split(root.childNodes()) ?: return null
        if (first.prefix.all(::blank) || hasQuote(first.prefix)) return null
        var next = first
        val parts = ArrayList<Part<List<Node>>>()
        while (parts.size < MAX_DEPTH) {
            checkActive()
            val children = next.quote.childNodes()
            val nested = split(children)
            val content = nested?.prefix ?: children
            if (content.all(::blank) || hasQuote(content)) return null
            parts.add(Part(content, next.header))
            if (nested == null) return Plan(first.prefix, parts)
            next = nested
        }
        return null
    }
}
