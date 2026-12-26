package com.shomer.email.ui

import org.jsoup.parser.Parser

/**
 * Some servers put an actual HTML document in text/plain, sometimes entity escaped.
 * Only recognize document-shaped input from the very start: ordinary prose, examples
 * embedded in prose, fenced code, and loose inline/fragment tags remain literal.
 * The caller supplies a bounded input and still renders through the normal sanitizer.
 */
internal object ReaderLiteralHtml {
    private val start = Regex("""(?i)^(?:<!doctype\s+html(?:\s|>)|<html(?:\s|>)|<head(?:\s|>)|<body(?:\s|>)|<meta(?:\s|/?>)|<title(?:\s|>)|<style(?:\s|>))""")
    private val explicitBody = Regex("""(?i)<body(?:\s|>)""")
    private val explicitHead = Regex("""(?i)<head(?:\s|>)""")
    private val document = Regex("""(?i)^(?:<!doctype\s+html(?:\s|>)|<html(?:\s|>))""")
    private val headTag = Regex("""(?i)<(meta|title|style)(?:\s|/?>)""")
    private val contentTag = Regex("""(?i)<(?:p|div|table|ul|ol|li|h[1-6]|blockquote|a|img|br|section|article)(?:\s|/?>)""")
    private val escapedStart = Regex("""(?i)^(?:&lt;|&#0*60;|&#x0*3c;)""")

    fun recognize(value: String): String? {
        val trimmed = value.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.isEmpty()) return null
        val candidate = if (escapedStart.containsMatchIn(trimmed)) {
            // Decode exactly one entity layer, never decode a regular literal fragment.
            Parser.unescapeEntities(trimmed, false)
        } else trimmed
        // A trailing fence strongly suggests an HTML example, not a malformed MIME part.
        if (!start.containsMatchIn(candidate) || candidate.trimEnd().endsWith("```")) return null
        val hasBody = explicitBody.containsMatchIn(candidate)
        val hasHead = explicitHead.containsMatchIn(candidate)
        val metadata = headTag.findAll(candidate).map { it.groupValues[1].lowercase(java.util.Locale.ROOT) }.take(8).toSet()
        val hasContent = contentTag.containsMatchIn(candidate)
        val clearlyDocument = document.containsMatchIn(candidate) && (hasHead || hasBody || metadata.size >= 2)
        val clearlyBody = candidate.startsWith("<body", true) && hasContent && Regex("""(?i)</body\s*>""").containsMatchIn(candidate)
        // Head-only prefixes in email are often malformed fragments; require multiple
        // distinct metadata tags and actual body structure, never a lone <meta> sample.
        val clearlyMetadata = metadata.size >= 2 && hasContent
        return candidate.takeIf { clearlyDocument || clearlyBody || clearlyMetadata }
    }
}
