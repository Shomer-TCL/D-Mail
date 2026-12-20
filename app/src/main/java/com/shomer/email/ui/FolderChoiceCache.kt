package com.shomer.email.ui

/** Bounded, exact IMAP folder names. A limited LIST is not authority to remove
 * choices from the last complete list (especially for users who open it offline). */
internal object FolderChoiceCache {
    const val MAX_NAMES = 128
    const val MAX_NAME_LENGTH = 240
    const val MAX_PREFERENCE_CHARS = 64_000

    data class Snapshot(val names: List<String>, val limited: Boolean)
    data class Refresh(
        val choices: Snapshot?,
        val savedOnly: Boolean,
        val replacement: Snapshot?
    )

    fun bound(names: List<String>, isLimited: Boolean): Snapshot {
        val valid = names.filter { it.isNotBlank() && it.length <= MAX_NAME_LENGTH }.distinct()
        return Snapshot(valid.take(MAX_NAMES),
            isLimited || names.any { it.isBlank() || it.length > MAX_NAME_LENGTH } || valid.size > MAX_NAMES)
    }

    fun refresh(previous: Snapshot?, fresh: Snapshot?): Refresh {
        if (fresh == null || fresh.names.isEmpty()) return Refresh(previous, savedOnly = true, replacement = null)
        if (!fresh.limited) return Refresh(fresh, savedOnly = false, replacement = fresh)
        val saved = previous?.names.orEmpty()
        // Display fresh names first, but keep a separate complete cache intact.
        val mixed = bound(fresh.names + saved, isLimited = true)
        val replacement = if (previous?.limited == false) null
            else bound(saved + fresh.names, isLimited = true)
        return Refresh(mixed, savedOnly = false, replacement = replacement)
    }
}
