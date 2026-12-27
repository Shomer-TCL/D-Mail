package com.shomer.email.mail

import com.shomer.email.FlavorConfig
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.internet.MimeUtility
import javax.mail.internet.ContentType
import java.io.IOException
import java.nio.charset.Charset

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

    private class Walk(maxTextBytes: Int = MAX_BODY_BYTES) {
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
        val attachments: MutableList<AttachmentMeta> = mutableListOf()
    )

    fun extract(part: Part): Extracted {
        val out = Extracted()
        traverse(part, out, seekIndex = -1, seekCid = null, walk = Walk(), depth = 0)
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
                if (out != null && out.plain == null) out.plain = walk.readText(part)
            }
            part.isMimeType("text/html") && !isAttachment -> {
                if (out != null && out.html == null) out.html = walk.readText(part)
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
