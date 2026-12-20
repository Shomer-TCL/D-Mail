package com.shomer.email.util

import com.shomer.email.db.MailDb
import java.util.Locale

/**
 * Group by Message-ID, In-Reply-To and References within the same mailbox.
 * Subject is only a fallback for a headerless reply with one plausible parent.
 * Groups and members are ordered by their first appearance in the input.
 */
object Threads {
    private val idRe = Regex("<[^<>\\s]+>")
    private val prefixRe = Regex("^\\s*((re|fw|fwd|aw|sv|vs)(\\[\\d+])?\\s*:\\s*)+", RegexOption.IGNORE_CASE)
    private val replyPrefix = Regex("^\\s*(re|aw|sv|vs)(\\[\\d+])?\\s*:", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("\\s+")
    private const val FALLBACK_AGE_MS = 14L * 24 * 60 * 60 * 1_000

    fun normalizeSubject(s: String): String =
        s.replace(prefixRe, "").trim().lowercase(Locale.ROOT).replace(whitespace, " ")

    private fun ids(s: String): List<String> = idRe.findAll(s).map { it.value }.toList()

    private data class Scope(val account: String, val folder: String, val validity: Long)
    private fun scope(m: MailDb.CachedMessage) = Scope(m.accountId, m.folder, m.uidValidity)
    private data class FallbackKey(val scope: Scope, val subject: String, val from: String, val to: String, val cc: String)
    private fun fallbackKey(m: MailDb.CachedMessage): FallbackKey? {
        val subject = normalizeSubject(m.subject)
        val from = m.fromEmail.trim().lowercase(Locale.ROOT)
        val to = m.originalToAddresses?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val cc = m.originalCcAddresses?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (subject.isBlank() || subject == "(no subject)" || from.isBlank() || to.isBlank() ||
            m.originalCcAddresses == null || m.dateMillis <= 0L) return null
        return FallbackKey(scope(m), subject, from, to, cc)
    }

    fun group(rows: List<MailDb.CachedMessage>): List<List<MailDb.CachedMessage>> {
        val parent = IntArray(rows.size) { it }
        fun find(i: Int): Int {
            var x = i
            while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }
            return x
        }
        fun union(a: Int, b: Int) {
            val ra = find(a); val rb = find(b)
            if (ra != rb) { if (ra < rb) parent[rb] = ra else parent[ra] = rb }
        }
        val byId = HashMap<Pair<Scope, String>, Int>()
        val ownIds = rows.map { ids(it.messageId).firstOrNull() }
        val references = rows.map { ids(it.inReplyTo) + ids(it.refs) }
        rows.forEachIndexed { i, m ->
            // Keep missing ancestors as shared keys: two replies to the same
            // uncached original still belong together, even with different subjects.
            val scope = scope(m)
            for (id in listOfNotNull(ownIds[i]) + references[i]) {
                val previous = byId.putIfAbsent(scope to id, i)
                if (previous != null) union(previous, i)
            }
        }

        val fallbackRoots = HashMap<FallbackKey, MutableList<Int>>()
        val fallbackReplies = ArrayList<Pair<FallbackKey, Int>>()
        rows.forEachIndexed { i, m ->
            // A present but malformed header is not permission to guess.
            if (m.inReplyTo.isNotBlank() || m.refs.isNotBlank()) return@forEachIndexed
            val key = fallbackKey(m) ?: return@forEachIndexed
            val countsAsReply = replyPrefix.containsMatchIn(m.subject)
            if (countsAsReply && m.messageId.isBlank()) fallbackReplies += key to i
            if (!prefixRe.containsMatchIn(m.subject)) fallbackRoots.getOrPut(key) { ArrayList() }.add(i)
        }
        for ((key, i) in fallbackReplies) {
            var candidate = -1
            val sent = rows[i].dateMillis
            for (root in fallbackRoots[key].orEmpty()) {
                val earlier = rows[root].dateMillis
                if (earlier >= sent || sent - earlier > FALLBACK_AGE_MS) continue
                if (candidate != -1) {
                    candidate = -1 // Distinct plausible parents: don't guess.
                    break
                }
                candidate = root
            }
            if (candidate != -1) union(candidate, i)
        }

        val groups = LinkedHashMap<Int, MutableList<MailDb.CachedMessage>>()
        rows.forEachIndexed { i, m -> groups.getOrPut(find(i)) { ArrayList() }.add(m) }
        return groups.values.toList()
    }
}
