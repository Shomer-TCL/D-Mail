package com.shomer.email.mail

import com.shomer.email.FlavorConfig
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.internet.MimeUtility
import javax.mail.internet.ContentType
import java.io.IOException
import java.nio.charset.Charset
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * KOSHER ENFORCEMENT — NETWORK LAYER (kosher flavor). Compiled in per flavor.
 *
 * Walks a message's MIME tree and reads ONLY text/plain and text/html parts.
 * With Jakarta Mail over IMAP, calling getContent() on a Multipart fetches the
 * BODYSTRUCTURE (metadata only), and opening a specific text
 * stream issues a FETCH for that section only. Non-text parts are counted and
 * their names/sizes recorded from BODYSTRUCTURE — metadata only; their BYTES
 * are never requested unless a fetch function below is called, and those
 * functions hard-require the flavor capability:
 *  - findBlockedPart: FlavorConfig.ATTACHMENTS (Plus, Pro, Max)
 *  - findCidPart:     FlavorConfig.IMAGES      (Pro, Max)
 * In the Kosher flavor both constants are false, so no code path can read a
 * non-text part's content. Do not weaken this class.
 */
object BodyExtractor {
    // Keep both alternatives together well below SQLite's CursorWindow and avoid
    // reading an entire decoded part into JavaMail's text content handler.
    const val MAX_BODY_BYTES = 256 * 1024
    private const val MAX_DEPTH = 12
    class LimitExceeded : IOException("Message exceeds the reader limit")

    /** Bound and classify the part as before; only recover from an unusable declared charset. */
    internal fun declaredTextEncoding(label: String?): Charset {
        if (label.isNullOrBlank()) return Charsets.US_ASCII
        return try {
            Charset.forName(MimeUtility.javaCharset(label))
        } catch (_: java.nio.charset.UnsupportedCharsetException) {
            Charsets.UTF_8
        } catch (_: java.nio.charset.IllegalCharsetNameException) {
            Charsets.UTF_8
        }
    }

    private class Walk(maxTextBytes: Int = MAX_BODY_BYTES, val remotePartial: Boolean = false) {
        var visited = 0
        var blocked = 0
        var remaining = maxTextBytes
        var utf8Remaining = maxTextBytes

        fun readText(part: Part): String {
            val encoding = declaredTextEncoding(ContentType(part.contentType).getParameter("charset"))
            val bytes = part.inputStream.use { input ->
                val result = java.io.ByteArrayOutputStream(minOf(remaining, 8192))
                val chunk = ByteArray(8192)
                while (true) {
                    // Read at most one sentinel byte past the decoded limit.
                    val read = input.read(chunk, 0, minOf(chunk.size, remaining + 1))
                    if (read < 0) break
                    if (read == 0) {
                        val b = input.read()
                        if (b < 0) break
                        if (remaining == 0) throw LimitExceeded()
                        result.write(b)
                        remaining--
                    } else {
                        if (read > remaining) throw LimitExceeded()
                        result.write(chunk, 0, read)
                        remaining -= read
                    }
                }
                result.toByteArray()
            }
            return bytes.toString(encoding).also { decoded ->
                utf8Remaining -= decoded.toByteArray(Charsets.UTF_8).size
                if (utf8Remaining < 0) throw LimitExceeded()
            }
        }
    }

    data class AttachmentMeta(
        val index: Int,        // stable position in traversal order
        val name: String,
        val mime: String,
        val sizeBytes: Int     // -1 when the server didn't report it
    )

    data class Extracted(
        var plain: String? = null,
        var html: String? = null,
        /** Number of non-text parts present and not fetched. */
        var blockedParts: Int = 0,
        /** Metadata (names/types/sizes) of those parts — from BODYSTRUCTURE only. */
        val attachments: MutableList<AttachmentMeta> = mutableListOf(),
        /** Independent coverage: a partial alternative never makes a complete one unusable. */
        var plainPartial: Boolean = false,
        var htmlPartial: Boolean = false,
        /** A structural bound stopped the walk before all metadata could be enumerated. */
        var attachmentsPartial: Boolean = false
    )

    fun extract(part: Part): Extracted {
        val out = Extracted()
        traverse(part, out, seekIndex = -1, seekCid = null, walk = Walk(), depth = 0)
        return out
    }

    private data class Prefix(val text: String, val partial: Boolean)

    /** Remote body reading admits a bounded beginning, independently per
     * alternative. At most two text leaves are ever opened; each consumes no
     * more than MAX_BODY_BYTES + one sentinel decoded-stream byte. */
    private fun remotePrefix(part: Part): Prefix {
        val encoding = declaredTextEncoding(ContentType(part.contentType).getParameter("charset"))
        val bytes = java.io.ByteArrayOutputStream(8192)
        var more = false
        part.inputStream.use { input ->
            val chunk = ByteArray(8192)
            while (bytes.size() < MAX_BODY_BYTES) {
                val count = input.read(chunk, 0, minOf(chunk.size, MAX_BODY_BYTES - bytes.size()))
                if (count < 0) break
                if (count == 0) {
                    val one = input.read()
                    if (one < 0) break
                    bytes.write(one)
                } else bytes.write(chunk, 0, count)
            }
            if (bytes.size() == MAX_BODY_BYTES) more = input.read() >= 0
        }
        // A length-limited byte stream may end inside a character. Decode
        // without an EOF indication in that case so an incomplete final code
        // unit is not invented as a replacement character.
        val decoder = encoding.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val chars = CharBuffer.allocate(MAX_BODY_BYTES + 1)
        val input = ByteBuffer.wrap(bytes.toByteArray())
        val result = decoder.decode(input, chars, !more)
        var partial = more || result.isOverflow || input.hasRemaining()
        if (!more && !result.isOverflow && decoder.flush(chars).isOverflow) partial = true
        chars.flip()
        val decoded = chars.toString()
        val clipped = clipUtf8(decoded, MAX_BODY_BYTES)
        return Prefix(clipped.text, partial || clipped.partial)
    }

    /** Bounded UTF-8 cache representation, preserving complete codepoints. */
    private fun clipUtf8(text: String, cap: Int): Prefix {
        var used = 0
        var end = 0
        while (end < text.length) {
            val point = Character.codePointAt(text, end)
            val width = when {
                point < 0x80 -> 1
                point < 0x800 -> 2
                point < 0x10000 -> 3
                else -> 4
            }
            if (used + width > cap) break
            used += width
            end += Character.charCount(point)
        }
        return Prefix(text.substring(0, end), end != text.length)
    }

    /** Keep a complete nonempty alternate over an incomplete one and prefer
     * genuine plaintext when both are complete. SQLite still receives at
     * most MAX_BODY_BYTES combined; both remote inputs stay independently
     * bounded, never promote a clipped body to complete. */
    internal fun extractRemote(part: Part): Extracted {
        val out = Extracted()
        try {
            traverse(part, out, seekIndex = -1, seekCid = null, walk = Walk(remotePartial = true), depth = 0)
        } catch (_: LimitExceeded) {
            // Prefix text and metadata preceding the structural cutoff remain
            // usable. Don't skip an unwalked subtree and renumber attachments.
            out.attachmentsPartial = true
        }
        val plain = out.plain
        val html = out.html
        if (plain != null && html != null) {
            val keepHtml = (plain.isBlank() && html.isNotBlank()) ||
                (out.plainPartial && !out.htmlPartial && html.isNotBlank())
            if (keepHtml) {
                val other = clipUtf8(plain, MAX_BODY_BYTES - html.toByteArray(Charsets.UTF_8).size)
                out.plain = other.text.takeUnless { it.isEmpty() && other.partial }
                out.plainPartial = out.plainPartial || other.partial
            } else {
                val other = clipUtf8(html, MAX_BODY_BYTES - plain.toByteArray(Charsets.UTF_8).size)
                out.html = other.text.takeUnless { it.isEmpty() && other.partial }
                out.htmlPartial = out.htmlPartial || other.partial
            }
        }
        return out
    }

    /** Local frozen outgoing MIME was bounded at composition. MIME line endings
     * can expand the original text; keep the larger local budget separate
     * from network reader limits. No attachment bytes are read. */
    internal fun extractLocalPending(part: Part): Extracted {
        val out = Extracted()
        traverse(part, out, seekIndex = -1, seekCid = null,
            walk = Walk(PendingTextBudget.MAX_BODY_BYTES * 2), depth = 0)
        return out
    }

    /** The Nth blocked part (bytes will be read by the caller). Plus/Pro only. */
    fun findBlockedPart(root: Part, index: Int): Part? {
        require(FlavorConfig.ATTACHMENTS) { "attachments are not available in this flavor" }
        return runCatching {
            traverse(root, out = null, seekIndex = index, seekCid = null, walk = Walk(), depth = 0)
        }.getOrNull()
    }

    /** Compare BODYSTRUCTURE metadata before opening an attachment stream. */
    internal fun matchesAttachment(root: Part, expected: AttachmentMeta): Part? {
        val part = findBlockedPart(root, expected.index) ?: return null
        return part.takeIf { describeAttachment(it, expected.index, it.fileName) == expected }
    }

    private fun describeAttachment(part: Part, index: Int, filename: String?) = AttachmentMeta(
        index = index,
        name = runCatching { filename?.take(1024)?.let { MimeUtility.decodeText(it).take(256) } }
            .getOrNull() ?: "part-$index",
        mime = runCatching { part.contentType.substringBefore(';').trim().lowercase().take(96) }
            .getOrDefault("application/octet-stream"),
        sizeBytes = runCatching { part.size }.getOrDefault(-1)
    )

    /** The blocked part with the given Content-ID. Pro only. */
    fun findCidPart(root: Part, cid: String): Part? {
        require(FlavorConfig.IMAGES) { "images are not available in this flavor" }
        return runCatching { findCidPartChecked(root, cid) }.getOrNull()
    }

    /** The same gated CID lookup, allowing the reader to distinguish a failed
     * IMAP structure fetch from a genuinely absent/non-image part. */
    internal fun findCidPartChecked(root: Part, cid: String): Part? {
        require(FlavorConfig.IMAGES) { "images are not available in this flavor" }
        val want = cid.trim().removePrefix("<").removeSuffix(">")
        return traverse(root, out = null, seekIndex = -1, seekCid = want, walk = Walk(), depth = 0)
    }

    /**
     * One traversal, three uses: fill [out] with text bodies + metadata,
     * and/or return the blocked part matching [seekIndex] or [seekCid].
     * Blocked-part numbering is identical in every mode by construction.
     */
    private fun traverse(part: Part, out: Extracted?, seekIndex: Int, seekCid: String?, walk: Walk, depth: Int): Part? {
        if (depth > MAX_DEPTH || ++walk.visited > MailPartLimits.MAX_READER_PARTS) throw LimitExceeded()
        val disposition = part.disposition
        val filename = part.fileName
        // Some senders omit Content-Disposition and set only a filename.
        // Explicit/named multipart attachments are opaque too: don't traverse
        // their children and accidentally fetch an attached text body.
        val isAttachment = disposition.equals(Part.ATTACHMENT, ignoreCase = true) || !filename.isNullOrBlank()

        when {
            part.isMimeType("multipart/*") && !isAttachment -> {
                // Structure only — this does not pull part bodies over IMAP.
                val mp = part.content as? Multipart ?: error("Message structure unavailable")
                for (i in 0 until mp.count) {
                    val hit = traverse(mp.getBodyPart(i), out, seekIndex, seekCid, walk, depth + 1)
                    if (hit != null) return hit
                }
            }
            part.isMimeType("text/plain") && !isAttachment -> {
                if (out != null && out.plain == null) {
                    if (walk.remotePartial) remotePrefix(part).let {
                        out.plain = it.text
                        out.plainPartial = it.partial
                    } else out.plain = walk.readText(part)
                }
            }
            part.isMimeType("text/html") && !isAttachment -> {
                if (out != null && out.html == null) {
                    if (walk.remotePartial) remotePrefix(part).let {
                        out.html = it.text
                        out.htmlPartial = it.partial
                    } else out.html = walk.readText(part)
                }
            }
            else -> {
                val idx = walk.blocked++
                if (out != null) {
                    out.blockedParts++
                    out.attachments.add(describeAttachment(part, idx, filename))
                }
                if (seekIndex == idx) return part
                if (seekCid != null && part.isMimeType("image/*")) {
                    val partCid = runCatching { part.getHeader("Content-ID")?.firstOrNull() }
                        .getOrNull()?.trim()?.removePrefix("<")?.removeSuffix(">")
                    if (partCid != null && partCid.equals(seekCid, ignoreCase = true)) return part
                }
            }
        }
        return null
    }
}
