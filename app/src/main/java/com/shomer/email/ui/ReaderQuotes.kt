package com.shomer.email.ui

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.Locale

/**
 * Bounded, display-only partitioning. Recognize actual quote structure or
 * complete historical headers, never guess sender/date or edit stored MIME/drafts.
 * Ambiguous inline replies keep the original rather than hiding current text.
 */
internal object ReaderQuotes {
    const val PAGE = 3
    const val MAX_PARTS = 256
    // Reader-only parser bound: deeply nested clients often wrap each quote
    // in two or three DOM elements. Keep the node/input budgets unchanged.
    const val HTML_PARSE_DEPTH = 256
    private const val MAX_MARKERS = 256
    private const val MAX_LINES = 12_000
    private const val MAX_NODES = 5_000
    private const val MAX_WRAPPERS = 32
    private const val MAX_HEADER_LINES = 16
    private const val MAX_HEADER_CHARS = 2048

    private val attribution = Regex(
        """(?i)^(?:On\s+.{1,1000}\s+wrote\s*:|Am\s+.{1,1000}\s+schrieb\s+.{1,500}\s*:|""" +
            """Le\s+.{1,1000}\s+a\s+écrit\s*:|El\s+.{1,1000}\s+escribió\s*:|""" +
            """Il\s+.{1,1000}\s+ha\s+scritto\s*:|Em\s+.{1,1000}\s+escreveu\s*:|""" +
            """Op\s+.{1,1000}\s+schreef\s+.{1,500}\s*:|בתאריך\s+.{1,1000}(?:כתב|כתבה)\s*:?)\s*$""")
    private val attributionStart = Regex("""(?i)^(?:On|Am|Le|El|Il|Em|Op|בתאריך)\s+.*""")
    private val dateEvidence = Regex(
        """(?i)(?:\b\d{1,4}[-/.]\d{1,2}(?:[-/.]\d{1,4})?\b|\b\d{1,2}:\d{2}\b|\b(?:19|20)\d{2}\b|""" +
            """\b(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\.?\s+\d{1,2}\b)""")
    private val weekdayEvidence = Regex(
        """(?i)^(?:mon(?:day)?|tue(?:sday)?|wed(?:nesday)?|thu(?:rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?|today|yesterday)\.?$""")
    private val addressEvidence = Regex("""(?i)[\p{L}\p{N}._%+\-]{1,128}@[\p{L}\p{N}.\-]{1,190}\.[\p{L}]{2,24}""")
    private val separator = Regex(
        """(?i)^(?:[-_]{2,}\s*(?:forwarded message|original message|ursprüngliche nachricht|weitergeleitete nachricht|""" +
            """message d['’]origine|message transféré|mensaje original|mensaje reenviado|messaggio originale|""" +
            """mensagem original|oorspronkelijk bericht)\s*[-_]{2,}|begin forwarded message:)\s*$""")
    private val horizontalSeparator = Regex("""^[-_]{5,}$""")
    private val whitespace = Regex("""\s+""")
    private val fieldPattern = Regex("""^([\p{L}\s\-]{1,32}):\s*([^\r\n]*\S)\s*$""")
    private enum class Field { FROM, DATE, TO, CC, SUBJECT, REPLY_TO }

    private val fields = mapOf(
        Field.FROM to setOf("from", "von", "de", "da", "van", "מאת"),
        Field.DATE to setOf("sent", "date", "gesendet", "datum", "envoyé", "envoyé le", "fecha",
            "enviado", "enviado el", "inviato", "data", "verzonden", "תאריך", "נשלח"),
        Field.TO to setOf("to", "an", "à", "para", "a", "aan", "אל"),
        Field.CC to setOf("cc", "kopie", "copie", "copia", "עותק"),
        Field.SUBJECT to setOf("subject", "betreff", "objet", "asunto", "oggetto", "assunto", "onderwerp", "נושא"),
        Field.REPLY_TO to setOf("reply-to", "reply to", "antwort an", "répondre à", "responder a")
    ).flatMap { (field, labels) -> labels.map { it to field } }.toMap()

    data class Part<T>(val body: T, val header: String? = null, val uncompacted: Boolean = false)
    data class Plan<T>(val current: T, val prior: List<Part<T>>,
                       /** Exact raw UTF-16 starts; only populated by the plaintext parser. */
                       val plainHistoryStarts: List<Int> = emptyList())

    private fun field(value: String): Field? {
        if (value.length > MAX_HEADER_CHARS) return null
        val match = fieldPattern.matchEntire(value.trim()) ?: return null
        return fields[match.groupValues[1].trim().lowercase(Locale.ROOT)]
    }

    private fun normalized(value: String) = value.trim().replace(whitespace, " ")
    private fun isAttribution(value: String) =
        value.length <= MAX_HEADER_CHARS && attribution.matches(normalized(value))
    // An unmarked, flattened reply must have stronger evidence than an
    // ordinary sentence ending in "wrote:". Structural quote markers need no guess.
    private fun strongAttribution(value: String): Boolean =
        isAttribution(value) && (dateEvidence.containsMatchIn(value) ||
            (addressEvidence.containsMatchIn(value) && value.contains(',')))

    private data class Line(val raw: String, val end: String, val depth: Int, val body: String) {
        val blank get() = body.isBlank()
    }
    private fun parseLine(raw: String, end: String): Line {
        // Allow the one-to-three leading spaces emitted by several clients.
        // Four spaces may be literal code/indentation; do not reinterpret it.
        var cursor = 0
        while (cursor < raw.length && cursor < 3 && raw[cursor] == ' ') cursor++
        if (cursor >= raw.length || raw[cursor] != '>') cursor = 0
        var depth = 0
        while (cursor < raw.length && raw[cursor] == '>') {
            cursor++
            depth++
            var next = cursor
            while (next < raw.length && (raw[next] == ' ' || raw[next] == '\t')) next++
            if (next < raw.length && raw[next] == '>') cursor = next
            else {
                if (cursor < raw.length && raw[cursor] == ' ') cursor++
                break
            }
        }
        return Line(raw, end, depth, raw.substring(cursor))
    }

    private fun lines(input: String, checkActive: () -> Unit): List<Line>? {
        val result = ArrayList<Line>()
        var start = 0
        while (start < input.length) {
            if (result.size >= MAX_LINES) return null
            if (result.size % 64 == 0) checkActive()
            var stop = start
            while (stop < input.length && input[stop] != '\r' && input[stop] != '\n') stop++
            val end = if (stop < input.length && input[stop] == '\r' &&
                stop + 1 < input.length && input[stop + 1] == '\n') stop + 2
                else if (stop < input.length) stop + 1 else stop
            result.add(parseLine(input.substring(start, stop), input.substring(stop, end)))
            start = end
        }
        return result
    }

    private data class HeaderBlock(val next: Int, val text: String)
    /** A field cluster must have actual sender and sent/date data; standalone
     * From:, Subject:, separator-like prose, and unsupported fragments stay body. */
    private fun headerBlock(values: List<String>, explicit: Boolean): HeaderBlock? {
        val seen = linkedSetOf<Field>()
        val retained = ArrayList<String>()
        var count = 0
        var chars = 0
        var senderEvidence = false
        var sentValue = ""
        val bounded = values.take(MAX_HEADER_LINES)
        for ((index, value) in bounded.withIndex()) {
            if (value.isBlank()) {
                if (retained.isNotEmpty() && bounded.getOrNull(index + 1)?.let(::field) != null) {
                    retained.add(value)
                    count++
                    continue
                }
                break
            }
            val kind = field(value)
            if (kind == null && !(retained.isNotEmpty() && value.firstOrNull()?.isWhitespace() == true)) break
            if (kind != null && !seen.add(kind)) break
            val fieldValue = value.substringAfter(':').trim()
            if (kind == Field.FROM) senderEvidence = addressEvidence.containsMatchIn(fieldValue)
            if (kind == Field.DATE) sentValue = fieldValue
            chars += value.length + 1
            if (chars > MAX_HEADER_CHARS) return null
            retained.add(value)
            count++
        }
        if (Field.FROM !in seen || Field.DATE !in seen || seen.size < (if (explicit) 2 else 3)) return null
        // Without a recognizable forward separator, field names alone are
        // not evidence: ordinary body text can contain From/Date/Subject too.
        if (!explicit && !dateEvidence.containsMatchIn(sentValue) &&
            !(senderEvidence && weekdayEvidence.matches(sentValue))) return null
        return HeaderBlock(count, retained.joinToString("\n"))
    }

    private data class AttributionBlock(val next: Int, val text: String)
    private fun attributionBlock(values: List<String>): AttributionBlock? {
        if (values.firstOrNull()?.trim()?.takeIf { it.length <= MAX_HEADER_CHARS }
                ?.let(attributionStart::matches) != true) return null
        val selected = ArrayList<String>()
        var chars = 0
        for (value in values.take(4)) {
            if (value.isBlank()) break
            chars += value.length + 1
            if (chars > MAX_HEADER_CHARS) break
            selected.add(value)
            val joined = selected.joinToString("\n")
            if (isAttribution(joined)) return AttributionBlock(selected.size, joined)
        }
        return null
    }

    private data class PlainBoundary(val next: Int, val depth: Int, val header: String)
    private fun plainBoundary(lines: List<Line>, i: Int): PlainBoundary? {
        val line = lines[i]
        val depth = line.depth
        val explicit = line.body.length <= MAX_HEADER_CHARS &&
            (separator.matches(line.body.trim()) || horizontalSeparator.matches(line.body.trim()))
        fun atSameDepth(start: Int, cap: Int): List<String> =
            lines.subList(start, minOf(lines.size, start + cap)).takeWhile { it.depth == depth }.map { it.body }
        fun bodyAfter(start: Int): Int {
            var next = start
            while (next < lines.size && lines[next].blank) next++
            return next
        }
        val metadataStart = if (explicit) bodyAfter(i + 1) else i
        if (metadataStart < lines.size && (explicit || field(line.body) == Field.FROM)) {
            val header = headerBlock(atSameDepth(metadataStart, MAX_HEADER_LINES), explicit)
            if (header != null) {
                val next = bodyAfter(metadataStart + header.next)
                if (next < lines.size && lines[next].depth in depth..depth + 1) {
                    val text = if (explicit) line.body + "\n" + header.text else header.text
                    return PlainBoundary(next, lines[next].depth, text)
                }
            }
        }
        if (explicit) return null
        val attribution = attributionBlock(atSameDepth(i, 4)) ?: return null
        val next = bodyAfter(i + attribution.next)
        if (next == lines.size) return null
        val bodyDepth = lines[next].depth
        if (bodyDepth == depth + 1 || (bodyDepth == depth && strongAttribution(attribution.text)))
            return PlainBoundary(next, bodyDepth, attribution.text)
        return null
    }

    fun plain(input: String, checkActive: () -> Unit = {}): Plan<String>? {
        val lines = lines(input, checkActive) ?: return null
        // Pick the earliest grounded historical boundary (not just the first
        // chevron); Outlook/Roundcube can flatten every reply to the same level.
        var boundary = -1
        for (i in lines.indices) {
            if (i % 64 == 0) checkActive()
            val line = lines[i]
            if (!line.blank && (line.depth > 0 || plainBoundary(lines, i) != null ||
                    (line.body.length <= MAX_HEADER_CHARS && separator.matches(line.body.trim())))) {
                boundary = i
                break
            }
        }
        if (boundary < 0) return null
        var blankStart = boundary
        var markedBlank = false
        while (blankStart > 0 && lines[blankStart - 1].blank) {
            blankStart--
            if (lines[blankStart].depth > 0) markedBlank = true
        }
        val currentEnd = if (markedBlank) blankStart else boundary
        val current = lines.subList(0, currentEnd).joinToString("") { it.raw + it.end }
        if (current.isBlank()) return null

        val starts = ArrayList<Int>()
        val offsets = IntArray(lines.size + 1)
        for (n in lines.indices) offsets[n + 1] = offsets[n] + lines[n].raw.length + lines[n].end.length
        var partStart = currentEnd
        val prior = ArrayList<Part<String>>()
        var level = -1
        var header: String? = null
        var body = StringBuilder()
        var pendingBlank = StringBuilder()
        fun commit(): Boolean {
            if (body.isBlank() || prior.size >= MAX_PARTS) return false
            starts.add(offsets[partStart])
            prior.add(Part(body.toString(), header))
            body = StringBuilder()
            pendingBlank = StringBuilder()
            header = null
            return true
        }

        var partBodyStart = boundary
        fun partial(): Plan<String>? {
            // Only retain a verified leading chain if the entire uncertain
            // remainder stays inside its historical depth. Outdent/inline
            // current text still forces original display. The tail includes
            // exact raw prefixes, headers and line endings, never guessed parts.
            if (prior.isEmpty() || prior.size >= MAX_PARTS || level < 0 ||
                (level == 0 && header == null) ||
                lines.subList(partBodyStart, lines.size).any { !it.blank && it.depth < level }) return null
            val raw = lines.subList(partStart, lines.size).joinToString("") { it.raw + it.end }
            if (raw.isBlank()) return null
            starts.add(offsets[partStart])
            prior.add(Part(raw, uncompacted = true))
            return Plan(current, prior, starts)
        }

        var i = boundary
        while (i < lines.size) {
            if (i % 64 == 0) checkActive()
            val line = lines[i]
            if (line.depth > MAX_MARKERS) return partial()
            if (line.blank) {
                // Strip marker-only rows; retain a genuine blank paragraph
                // only when another body line in this same section follows.
                if (line.depth == 0 && body.isNotEmpty() && pendingBlank.isEmpty()) pendingBlank.append(line.end)
                i++
                continue
            }
            val found = plainBoundary(lines, i)
            if (found != null) {
                // A lower-depth unmarked response inside a marked chain may
                // be the current author's inline reply, never hide it.
                if (level >= 0 && line.depth != level && line.depth != level + 1) return partial()
                if (level < 0 && line.depth != 0) return null
                if (level >= 0 && (prior.size >= MAX_PARTS - 1 || !commit())) return partial()
                if (level >= 0) partStart = i
                partBodyStart = found.next
                level = found.depth
                header = found.header
                i = found.next
                continue
            }
            // A malformed explicit separator or exact attribution with an
            // inconsistent following level is not safe historical provenance.
            if (line.body.length <= MAX_HEADER_CHARS && separator.matches(line.body.trim())) return partial()
            val candidates = lines.subList(i, minOf(lines.size, i + 4))
                .takeWhile { it.depth == line.depth }.map { it.body }
            if (attributionBlock(candidates) != null) return partial()
            if (level < 0) {
                if (line.depth != 1) return null
                level = 1
            } else if (line.depth == level + 1) {
                if (prior.size >= MAX_PARTS - 1 || !commit()) return partial()
                partStart = i
                partBodyStart = i
                level++
            } else if (line.depth != level) return partial()
            body.append(pendingBlank)
            pendingBlank.clear()
            body.append(line.body).append(line.end)
            i++
        }
        if (!commit() || prior.isEmpty()) return null
        return Plan(current, prior, starts)
    }

    /** Preview status only; never supplies a partition or mutates a draft. */
    fun mayHaveHistory(input: String, checkActive: () -> Unit = {}): Boolean {
        val lines = lines(input, checkActive) ?: return true
        for (i in lines.indices) {
            if (i % 64 == 0) checkActive()
            val value = lines[i]
            if (value.depth > 0 || plainBoundary(lines, i) != null ||
                (value.body.length <= MAX_HEADER_CHARS && separator.matches(value.body.trim()))) return true
        }
        return false
    }

    private val quoteClasses = setOf("gmail_quote", "gmail_quote_container", "yahoo_quoted",
        "moz-forward-container", "protonmail_quote", "appleoriginalcontents")
    private val attributeClasses = setOf("gmail_attr", "moz-cite-prefix", "apple-mail-quote")
    private val wrappers = setOf("div", "section", "article", "span")
    private val headerTags = setOf("div", "p", "span", "a", "b", "strong", "em", "i", "u", "font", "br", "hr")
    private fun quote(node: Node) = node is Element && node.normalName() == "blockquote"
    private fun blank(node: Node): Boolean = (node is TextNode && node.wholeText.isBlank()) ||
        (node is Element && (node.normalName() == "br" ||
            (node.normalName() in wrappers && node.childNodes().isNotEmpty() &&
                node.childNodes().all { it is TextNode && it.wholeText.isBlank() })))
    private fun knownWrapper(node: Element): Boolean =
        node.classNames().any { it.lowercase(Locale.ROOT) in quoteClasses } ||
            node.id().lowercase(Locale.ROOT) in quoteClasses
    private fun knownAttribution(node: Node): Boolean = node is Element &&
        node.classNames().any { it.lowercase(Locale.ROOT) in attributeClasses }

    /** Text only for a genuine small header; do not peel nodes with images,
     * arbitrary tables, media, forms or hidden data into a header string. */
    private fun headerText(node: Node): String? {
        val pending = ArrayDeque<Pair<Node, Boolean>>()
        pending.addLast(node to false)
        val text = StringBuilder()
        var visited = 0
        fun newline() { if (text.isNotEmpty() && text.last() != '\n') text.append('\n') }
        while (pending.isNotEmpty()) {
            if (++visited > 128 || text.length > MAX_HEADER_CHARS) return null
            val (current, close) = pending.removeLast()
            if (close) { newline(); continue }
            when (current) {
                is TextNode -> text.append(current.wholeText)
                is Element -> {
                    val tag = current.normalName()
                    if (tag !in headerTags || tag == "hr") return null
                    if (tag == "br") { newline(); continue }
                    if (tag == "div" || tag == "p") {
                        newline()
                        pending.addLast(current to true)
                    }
                    current.childNodes().asReversed().forEach { pending.addLast(it to false) }
                }
                else -> return null
            }
        }
        return text.toString().trim().takeIf { it.length <= MAX_HEADER_CHARS }
    }

    private data class HtmlHeader(val next: Int, val text: String)
    private fun htmlHeader(nodes: List<Node>, i: Int, allowWeakAttribution: Boolean = false): HtmlHeader? {
        if (i >= nodes.size || blank(nodes[i])) return null
        val first = nodes[i]
        val firstText = headerText(first)
        val isHr = first is Element && first.normalName() == "hr"
        val explicit = isHr || firstText?.let { separator.matches(it) || horizontalSeparator.matches(it) } == true
        var start = i
        val retained = ArrayList<String>()
        if (explicit) {
            if (!isHr && firstText != null) retained.add(firstText)
            start++
            while (start < nodes.size && blank(nodes[start])) start++
        }
        if (start >= nodes.size) return null

        // Outlook often wraps all fields in a single div or p with <br>,
        // while other senders use one native block for each field.
        val fieldLines = ArrayList<String>()
        var after = start
        var chars = 0
        for (j in start until minOf(nodes.size, start + MAX_HEADER_LINES)) {
            val node = nodes[j]
            if (blank(node)) {
                // HTML source commonly indents adjacent provider header divs
                // with whitespace TextNodes (and occasionally <br>). Those
                // nodes are not a historical boundary or a body field. Skip
                // within this bounded candidate; complete field/date proof
                // below still decides whether anything is extracted.
                after = j + 1
                continue
            }
            val value = headerText(node) ?: break
            val lines = value.split('\n')
            if (lines.isEmpty() || lines.any { it.isNotBlank() &&
                    (field(it) == null && !it.first().isWhitespace()) }) break
            chars += value.length + 1
            if (chars > MAX_HEADER_CHARS || fieldLines.size + lines.size > MAX_HEADER_LINES) break
            fieldLines.addAll(lines)
            after = j + 1
        }
        val fieldBlock = headerBlock(fieldLines, explicit)
        if (fieldBlock != null && fieldBlock.next == fieldLines.size && after < nodes.size) {
            val text = (retained + fieldBlock.text).joinToString("\n")
            return HtmlHeader(after, text)
        }
        if (explicit) return null

        // A wrapped attribution can occupy adjacent blocks, but every block
        // must be included in the bounded, complete localized attribution.
        val attributionLines = ArrayList<String>()
        for (j in i until minOf(nodes.size, i + 4)) {
            val value = headerText(nodes[j]) ?: break
            if (value.isBlank()) break
            attributionLines.add(value)
            val joined = attributionLines.joinToString("\n")
            if (joined.length > MAX_HEADER_CHARS) break
            if (isAttribution(joined) && (allowWeakAttribution || knownAttribution(first) || strongAttribution(joined)))
                return HtmlHeader(j + 1, joined)
        }
        return null
    }

    private fun neutralHtmlText(root: Element, checkActive: () -> Unit): String? {
        val pending = ArrayDeque<Pair<Node, Boolean>>()
        root.childNodes().asReversed().forEach { pending.addLast(it to false) }
        val text = StringBuilder()
        var visited = 0
        fun lineBreak() { if (text.isNotEmpty() && text.last() != '\n') text.append('\n') }
        while (pending.isNotEmpty()) {
            if (++visited > MAX_NODES || text.length > 256 * 1024) return null
            if (visited % 64 == 0) checkActive()
            val (node, close) = pending.removeLast()
            if (close) { lineBreak(); continue }
            when (node) {
                is TextNode -> text.append(node.wholeText)
                is Element -> {
                    val tag = node.normalName()
                    if (tag !in setOf("div", "p", "pre", "span", "br")) return null
                    if (tag == "br") { text.append('\n'); continue }
                    if (tag != "span") {
                        lineBreak()
                        pending.addLast(node to true)
                    }
                    node.childNodes().asReversed().forEach { pending.addLast(it to false) }
                }
                else -> return null
            }
        }
        return text.toString().takeIf { it.length <= 256 * 1024 }
    }

    private data class HtmlSplit(val prefix: List<Node>, val tail: List<Node>, val header: String?)
    fun html(root: Element, checkActive: () -> Unit = {}): Plan<List<Node>>? {
        // Count every sender node once before any structural parsing.
        var inspected = 0
        val stack = ArrayDeque<Node>()
        root.childNodes().asReversed().forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            if (++inspected > MAX_NODES) return null
            if (inspected % 64 == 0) checkActive()
            stack.removeLast().childNodes().asReversed().forEach(stack::addLast)
        }
        var operations = 0
        fun step() {
            if (++operations % 64 == 0) checkActive()
        }
        fun hasQuote(nodes: List<Node>): Boolean {
            val pending = ArrayDeque<Node>()
            nodes.asReversed().forEach(pending::addLast)
            while (pending.isNotEmpty()) {
                step()
                val node = pending.removeLast()
                if (quote(node) || node is Element && knownWrapper(node)) return true
                node.childNodes().asReversed().forEach(pending::addLast)
            }
            return false
        }
        fun nonblank(nodes: List<Node>) = nodes.any { !blank(it) }
        fun split(nodes: List<Node>, depth: Int = 0): HtmlSplit? {
            if (depth >= MAX_WRAPPERS || operations > MAX_NODES * 12) return null
            step()
            val last = nodes.indexOfLast { !blank(it) }
            if (last < 0) return null
            val end = nodes[last]

            // Recognize historical sibling header chains before examining the
            // final blockquote: a deeper tail must not swallow earlier Outlook
            // replies into the current message's prefix.
            for (i in 0..last) {
                step()
                if (operations > MAX_NODES * 12) return null
                if (blank(nodes[i])) continue
                val heading = htmlHeader(nodes, i) ?: continue
                var next = heading.next
                while (next <= last && blank(nodes[next])) next++
                if (next > last) continue
                val tail = nodes.subList(next, last + 1)
                val prefix = nodes.subList(0, i)
                if (hasQuote(prefix)) return null
                if (tail.size == 1 && quote(tail.single()))
                    return HtmlSplit(prefix, tail.single().childNodes(), heading.text)
                if (tail.size == 1 && tail.single() is Element && knownWrapper(tail.single() as Element)) {
                    val wrapper = tail.single() as Element
                    val embedded = split(wrapper.childNodes(), depth + 1)
                    if (embedded != null && !nonblank(embedded.prefix))
                        return HtmlSplit(prefix, embedded.tail, listOfNotNull(heading.text, embedded.header).joinToString("\n"))
                    return HtmlSplit(prefix, wrapper.childNodes(), heading.text)
                }
                // A quoted node followed by unmarked content may be an inline
                // reply. Only a genuinely flattened (unquoted) tail is safe.
                if (!quote(tail.first()) && nonblank(tail))
                    return HtmlSplit(prefix, tail, heading.text)
            }

            // A structural trailing blockquote is sufficient even without a
            // recognized attribution. Include one or several immediately
            // preceding wrapped attribution blocks when they really match.
            fun precedingHeader(cut: Int): Pair<Int, String?> {
                for (i in maxOf(0, cut - 5) until cut) {
                    val header = htmlHeader(nodes, i, allowWeakAttribution = true) ?: continue
                    if (header.next <= cut && nodes.subList(header.next, cut).all(::blank))
                        return i to header.text
                }
                return cut to null
            }
            if (quote(end)) {
                val (cut, header) = precedingHeader(last)
                return HtmlSplit(nodes.subList(0, cut), end.childNodes(), header)
            }
            if (end is Element && end.normalName() in wrappers) {
                val inner = split(end.childNodes(), depth + 1)
                val (cut, outerHeader) = precedingHeader(last)
                val prefix = nodes.subList(0, cut)
                if (knownWrapper(end)) {
                    // Recognized provider wrapper is historical; its own
                    // current text is the first prior message. A pure wrapper
                    // around an attribution + quote should not create an empty part.
                    if (inner != null && !nonblank(inner.prefix))
                        return HtmlSplit(prefix, inner.tail, listOfNotNull(outerHeader, inner.header)
                            .takeIf { it.isNotEmpty() }?.joinToString("\n"))
                    if (inner != null || !hasQuote(end.childNodes()))
                        return HtmlSplit(prefix, end.childNodes(), outerHeader)
                    return null
                }
                // Generic layout wrappers alone prove nothing. Traverse them
                // only if a real trailing quote/header was found inside.
                if (inner != null)
                    return HtmlSplit(prefix + inner.prefix, inner.tail, listOfNotNull(outerHeader, inner.header)
                        .takeIf { it.isNotEmpty() }?.joinToString("\n"))
            }
            return null
        }

        val first = split(root.childNodes())
        if (first == null) {
            // Some HTML-only clients put the actual > chains into div/pre
            // text rather than structural blockquotes. Only inert text-only
            // markup is eligible; links/images/formatting cannot be lost.
            if (hasQuote(root.childNodes())) return null
            val textual = neutralHtmlText(root, checkActive)?.let { plain(it, checkActive) } ?: return null
            fun nodes(text: String): List<Node> = listOf(Element("pre").appendChild(TextNode(text)))
            return Plan(nodes(textual.current), textual.prior.map {
                Part(nodes(it.body), it.header, it.uncompacted)
            })
        }
        if (!nonblank(first.prefix) || hasQuote(first.prefix)) return null
        var remainder = first.tail
        var header = first.header
        val parts = ArrayList<Part<List<Node>>>()
        while (parts.size < MAX_PARTS && operations <= MAX_NODES * 12) {
            checkActive()
            val nested = split(remainder)
            val content = nested?.prefix ?: remainder
            if (!nonblank(content) || hasQuote(content) || (parts.size >= MAX_PARTS - 1 && nested != null)) {
                // The top-level boundary and earlier sections are already
                // proved. Retain the rest as one explicitly un-compacted
                // safe-rendered tail, never discard text or deeper nodes.
                if (parts.isEmpty() || !nonblank(remainder)) return null
                parts.add(Part(remainder, header, uncompacted = true))
                return Plan(first.prefix, parts)
            }
            parts.add(Part(content, header))
            if (nested == null) return Plan(first.prefix, parts)
            remainder = nested.tail
            header = nested.header
        }
        if (parts.isNotEmpty() && parts.size < MAX_PARTS && nonblank(remainder)) {
            parts.add(Part(remainder, header, uncompacted = true))
            return Plan(first.prefix, parts)
        }
        return null
    }
}
