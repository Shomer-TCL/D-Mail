package com.shomer.email.mail

import java.util.concurrent.CancellationException

/** A seed is only the verified server portion of this exact search visit, never cached matches. */
internal data class StructuredBulkSeed(
    val criteria: SearchCriteria, val account: MailAccount, val folders: List<String>?,
    val includeTrashJunk: Boolean, val cursors: Map<String, StructuredSearchCursor>,
    val origins: Set<SearchOrigin>, val includedFolders: Set<String>,
    val excludedFolders: Set<String> = emptySet(), val partial: Boolean = false
)

internal data class StructuredBulkTarget(
    val account: MailAccount, val folders: List<String>?, val includeTrashJunk: Boolean,
    val seed: StructuredBulkSeed? = null
)

internal enum class StructuredBulkOutcome { COMPLETE, PARTIAL, CANCELLED, LIMIT }

/** Only COMPLETE can carry origins that are eligible for a later separately-confirmed action. */
internal data class StructuredBulkResult(
    val outcome: StructuredBulkOutcome, val origins: Set<SearchOrigin> = emptySet()
) {
    init { require(outcome == StructuredBulkOutcome.COMPLETE || origins.isEmpty()) }
}

internal fun interface StructuredBulkFetch {
    fun fetch(
        target: StructuredBulkTarget, criteria: SearchCriteria, cursors: Map<String, StructuredSearchCursor>,
        shouldContinue: () -> Boolean, onBatch: (StructuredSearchBatch) -> Unit
    ): StructuredSearchSummary
}

/**
 * Enumerate read-only server matches for an explicitly requested bulk action. Never write cache,
 * fetch content, or perform that action here. The result is bounded, exact-origin, and fail-closed:
 * no subset is returned on any incomplete account/folder. This is a series of server snapshots,
 * not an atomic IMAP transaction; later mutations must revalidate the account and UIDVALIDITY.
 */
internal object StructuredBulkSearch {
    data class Limits(
        val maxOrigins: Int = 25_000, val maxVisits: Int = 1_024, val maxElapsedMillis: Long = 600_000L
    ) {
        init { require(maxOrigins > 0 && maxVisits > 0 && maxElapsedMillis > 0) }
    }

    private val readOnlyFetch = StructuredBulkFetch { target, criteria, cursors, active, onBatch ->
        ImapService(target.account).structuredSearch(
            criteria, target.folders, target.includeTrashJunk, cursors, active, onBatch
        )
    }

    private class Stop(val outcome: StructuredBulkOutcome) : RuntimeException()

    fun run(
        criteria: SearchCriteria, targets: List<StructuredBulkTarget>, shouldContinue: () -> Boolean,
        onProgress: (Int) -> Unit = {}, fetch: StructuredBulkFetch = readOnlyFetch,
        limits: Limits = Limits(), nowMillis: () -> Long = { System.nanoTime() / 1_000_000L }
    ): StructuredBulkResult {
        val started = nowMillis()
        val origins = LinkedHashSet<SearchOrigin>()
        var visits = 0

        fun reason(): StructuredBulkOutcome? {
            if (!shouldContinue()) return StructuredBulkOutcome.CANCELLED
            val elapsed = nowMillis() - started
            return if (elapsed < 0L || elapsed >= limits.maxElapsedMillis) StructuredBulkOutcome.LIMIT else null
        }
        fun active() { reason()?.let { throw Stop(it) } }
        fun requireProof(condition: Boolean) { if (!condition) throw Stop(StructuredBulkOutcome.PARTIAL) }
        fun add(origin: SearchOrigin) {
            requireProof(origins.add(origin))
            if (origins.size > limits.maxOrigins) throw Stop(StructuredBulkOutcome.LIMIT)
        }

        try {
            active()
            requireProof(targets.isNotEmpty() && targets.map { it.account.id }.distinct().size == targets.size)
            if (targets.size > limits.maxVisits || targets.any { (it.seed?.origins?.size ?: 0) > limits.maxOrigins })
                throw Stop(StructuredBulkOutcome.LIMIT)
            // Defensive copies of scope and seed containers. MailAccount and SearchCriteria are immutable.
            val snapshots = targets.map { target ->
                target.copy(folders = target.folders?.toList(), seed = target.seed?.let { seed ->
                    seed.copy(folders = seed.folders?.toList(), cursors = seed.cursors.toMap(),
                        origins = seed.origins.toSet(), includedFolders = seed.includedFolders.toSet(),
                        excludedFolders = seed.excludedFolders.toSet())
                })
            }
            for (target in snapshots) {
                active()
                requireProof(target.account.id.isNotBlank() &&
                    (target.folders == null || target.folders.isNotEmpty() &&
                        validFolders(target.folders) && target.folders.distinct().size == target.folders.size))
                val cursors = LinkedHashMap<String, StructuredSearchCursor>()
                var included: Set<String>? = null
                var excluded: Set<String>? = null
                val seed = target.seed
                if (seed != null) {
                    requireProof(validSeed(criteria, target, seed))
                    included = seed.includedFolders
                    excluded = seed.excludedFolders
                    cursors.putAll(seed.cursors)
                    for (origin in seed.origins) { active(); add(origin) }
                    onProgress(origins.size)
                }

                // Even a fully traversed seed must obtain a fresh complete scope listing. A changing
                // LIST cannot silently add or drop folders from a bulk operation.
                while (true) {
                    active()
                    if (visits >= limits.maxVisits) throw Stop(StructuredBulkOutcome.LIMIT)
                    visits++
                    val batched = HashSet<String>()
                    val summary = fetch.fetch(target, criteria, cursors.toMap(), { reason() == null }) { batch ->
                        active()
                        requireProof(!batch.partial && validFolder(batch.folder) && batched.add(batch.folder))
                        requireProof(included?.contains(batch.folder) != false &&
                            target.folders?.contains(batch.folder) != false)
                        val before = cursors[batch.folder]
                        val page = batch.page ?: throw Stop(StructuredBulkOutcome.PARTIAL)
                        val after = batch.cursor
                        requireProof(!page.searchIncomplete && page.verifiedRange == null &&
                            page.nextBeforeUid == null && page.mailboxObservation > 0L && page.totalCount >= 0 &&
                            page.uidValidity == after.validity && page.searchTruncated == !after.done &&
                            page.envelopes.size <= UidPaging.MAX_SEARCH_HITS && validCursor(after))
                        requireProof(after.round == (before?.round ?: 0) + 1 &&
                            (before == null || !before.done && before.validity == after.validity &&
                                (after.done || after.beforeUid!! < before.beforeUid!!)))
                        // No page may contain a UID beyond the old exclusive boundary, below the
                        // new scanned boundary, from another generation, or a duplicate origin.
                        for (envelope in page.envelopes) {
                            active()
                            requireProof(envelope.uid in 1..UidPaging.MAX_UID &&
                                envelope.uidValidity == after.validity &&
                                envelope.mailboxObservation == page.mailboxObservation &&
                                (before?.beforeUid?.let { envelope.uid < it } != false) &&
                                (after.beforeUid?.let { envelope.uid >= it } != false))
                            add(SearchOrigin(target.account.id, batch.folder, after.validity, envelope.uid))
                        }
                        cursors[batch.folder] = after
                        onProgress(origins.size)
                    }
                    active()
                    val returned = summary.includedFolders ?: throw Stop(StructuredBulkOutcome.PARTIAL)
                    requireProof(!summary.partial && !summary.listingFailed &&
                        validListing(target, returned, summary.excludedFolders))
                    val currentIncluded = returned.toSet()
                    val currentExcluded = summary.excludedFolders.toSet()
                    requireProof(included == null || included == currentIncluded)
                    requireProof(excluded == null || excluded == currentExcluded)
                    included = currentIncluded
                    excluded = currentExcluded
                    requireProof(cursors.keys.all { it in currentIncluded })
                    val pending = currentIncluded.any { cursors[it]?.done != true }
                    requireProof(summary.pending == pending)
                    if (!pending) break
                    requireProof(batched.isNotEmpty()) // No cursor progress is not a successful continuation.
                }
            }
            active()
            return StructuredBulkResult(StructuredBulkOutcome.COMPLETE, origins.toSet())
        } catch (stop: Stop) {
            return StructuredBulkResult(stop.outcome)
        } catch (_: CancellationException) {
            return StructuredBulkResult(StructuredBulkOutcome.CANCELLED)
        } catch (_: Exception) {
            return StructuredBulkResult(try { reason() ?: StructuredBulkOutcome.PARTIAL }
                catch (_: CancellationException) { StructuredBulkOutcome.CANCELLED }
                catch (_: Exception) { StructuredBulkOutcome.PARTIAL })
        }
    }

    private fun validFolder(name: String): Boolean =
        name.isNotBlank() && name.length <= MailboxLimits.FOLDER_NAME

    private fun validFolders(names: Collection<String>): Boolean =
        names.size <= MailboxLimits.FOLDERS && names.all(::validFolder) &&
            names.count { it.equals("INBOX", true) } <= 1

    private fun validListing(target: StructuredBulkTarget, included: Set<String>, excluded: Set<String>): Boolean =
        included.isNotEmpty() && validFolders(included) && validFolders(excluded) &&
            excluded.none { it in included } &&
            (!target.includeTrashJunk || excluded.isEmpty()) &&
            (target.folders == null || (target.folders.toSet() == included && excluded.isEmpty()))

    private fun validCursor(cursor: StructuredSearchCursor): Boolean =
        cursor.validity in 1..UidPaging.MAX_UID && cursor.round > 0 &&
            (if (cursor.done) cursor.beforeUid == null else cursor.beforeUid?.let { it in 2L..UidPaging.MAX_UID } == true)

    private fun validSeed(criteria: SearchCriteria, target: StructuredBulkTarget, seed: StructuredBulkSeed): Boolean =
        !seed.partial && seed.criteria == criteria && seed.account == target.account &&
            seed.folders?.toSet() == target.folders?.toSet() &&
            seed.includeTrashJunk == target.includeTrashJunk &&
            validListing(target, seed.includedFolders, seed.excludedFolders) &&
            seed.cursors.all { (folder, cursor) -> folder in seed.includedFolders && validCursor(cursor) } &&
            seed.origins.all { origin ->
                val cursor = seed.cursors[origin.folder]
                origin.accountId == target.account.id && origin.uid in 1..UidPaging.MAX_UID &&
                    cursor != null && origin.uidValidity == cursor.validity &&
                    (cursor.beforeUid?.let { origin.uid >= it } != false)
            }
}
