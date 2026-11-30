package io.github.theonionsarewatching.shtigletz.util

import io.github.theonionsarewatching.shtigletz.db.MailDb

/**
 * Groups one folder's messages into conversations: messages are joined when
 * one's Message-ID appears in another's In-Reply-To or References, and when
 * their subjects match after dropping Re:/Fwd: prefixes. Groups keep the
 * input order (newest first), keyed by their first (newest) message.
 */
object Threads {
    private val idRe = Regex("<[^<>\\s]+>")
    private val prefixRe = Regex("^\\s*((re|fw|fwd|aw|sv|vs)(\\[\\d+])?\\s*:\\s*)+", RegexOption.IGNORE_CASE)

    fun normalizeSubject(s: String): String =
        s.replace(prefixRe, "").trim().lowercase().replace(Regex("\\s+"), " ")

    private fun ids(s: String): List<String> = idRe.findAll(s).map { it.value.lowercase() }.toList()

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
        val byId = HashMap<String, Int>()
        val bySubject = HashMap<String, Int>()
        rows.forEachIndexed { i, m ->
            val own = ids(m.messageId).firstOrNull()
            if (own != null) byId[own]?.let { union(it, i) } ?: byId.put(own, i)
            val subj = normalizeSubject(m.subject)
            if (subj.isNotEmpty() && subj != "(no subject)") {
                bySubject[subj]?.let { union(it, i) } ?: bySubject.put(subj, i)
            }
        }
        rows.forEachIndexed { i, m ->
            for (ref in ids(m.inReplyTo) + ids(m.refs)) byId[ref]?.let { union(it, i) }
        }
        val groups = LinkedHashMap<Int, MutableList<MailDb.CachedMessage>>()
        rows.forEachIndexed { i, m -> groups.getOrPut(find(i)) { ArrayList() }.add(m) }
        // Keep first-appearance order: the root of each set is its smallest index.
        return groups.entries.sortedBy { it.key }.map { it.value }
    }
}
