package com.shomer.email.mail

/** A server HEADER search finds candidates, not proof of an exact, live copy. */
internal object SentMessageIdentity {
    enum class Result { PRESENT, ABSENT, UNVERIFIED }

    data class Candidate(val uid: Long, val messageIds: List<String>, val deleted: Boolean)

    private val id = Regex("<[^<>\\s@]+@[^<>\\s@]+>")

    fun expected(headers: Array<String>?): String? =
        headers?.singleOrNull()?.trim()?.takeIf(id::matches)

    fun check(
        expected: String, searchUids: LongArray, truncated: Boolean, candidates: List<Candidate>
    ): Result {
        val requested = searchUids.toSet()
        val byUid = candidates.groupBy { it.uid }
        // One unambiguous live exact match is sufficient even if there were
        // additional substring matches. Only a complete negative can append.
        if (requested.any { uid ->
                byUid[uid]?.singleOrNull()?.let {
                    !it.deleted && it.messageIds.singleOrNull()?.trim() == expected
                } == true
            }) return Result.PRESENT
        if (truncated || requested.size != searchUids.size || byUid.keys != requested ||
            byUid.any { (_, hits) ->
                val hit = hits.singleOrNull() ?: return@any true
                hit.messageIds.size != 1 || hit.messageIds.single().trim() == expected
            }) return Result.UNVERIFIED
        return Result.ABSENT
    }
}
