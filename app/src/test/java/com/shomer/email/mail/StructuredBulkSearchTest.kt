package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class StructuredBulkSearchTest {
    private val criteria = SearchCriteria(read = SearchChoice.NO)
    private fun account(id: String) = MailAccount(id, id, "$id@example.test", "fixture",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)
    private val a = account("a")
    private val b = account("b")
    private fun target(account: MailAccount = a, folders: List<String>? = null, seed: StructuredBulkSeed? = null) =
        StructuredBulkTarget(account, folders, false, seed)
    private fun batch(folder: String, validity: Long = 7, round: Int = 1, boundary: Long? = null,
                      vararg uids: Long): StructuredSearchBatch {
        val stamp = round.toLong()
        val envelopes = uids.map { uid ->
            ImapService.Envelope(uid, "Sender", "sender@example.test", "Subject", 1L,
                false, false, false, uidValidity = validity, mailboxObservation = stamp)
        }
        val page = ImapService.Page(envelopes, 10, null, validity, stamp, searchTruncated = boundary != null)
        return StructuredSearchBatch(folder, page,
            StructuredSearchCursor(validity, boundary, boundary == null, round), false)
    }
    private fun summary(pending: Boolean, vararg folders: String, excluded: Set<String> = emptySet()) =
        StructuredSearchSummary(pending, false, excludedFolders = excluded, includedFolders = folders.toSet())
    private fun origin(account: MailAccount, folder: String, uid: Long, validity: Long = 7) =
        SearchOrigin(account.id, folder, validity, uid)
    private fun run(targets: List<StructuredBulkTarget> = listOf(target()),
                    fetch: StructuredBulkFetch,
                    limits: StructuredBulkSearch.Limits = StructuredBulkSearch.Limits(),
                    active: () -> Boolean = { true }, now: () -> Long = { 0L }) =
        StructuredBulkSearch.run(criteria, targets, active, fetch = fetch, limits = limits, nowMillis = now)
    private fun failed(result: StructuredBulkResult, outcome: StructuredBulkOutcome = StructuredBulkOutcome.PARTIAL) {
        assertEquals(outcome, result.outcome)
        assertTrue(result.origins.isEmpty())
    }

    @Test fun visitsEveryFolderAndAccountAndUsesOnlyFilteredPageNotCacheCandidates() {
        var calls = 0
        val result = run(listOf(target(a), target(b)), StructuredBulkFetch { t, c, cursors, _, emit ->
            assertEquals(criteria, c)
            calls++
            if (t.account == a && cursors.isEmpty()) {
                val hits = batch("INBOX", 7, 1, 5, 9)
                val cache = hits.page!!
                emit(hits.copy(cachePage = cache.copy(envelopes = cache.envelopes +
                    cache.envelopes.first().copy(uid = 10))))
                summary(true, "INBOX", "Archive", excluded = setOf("Trash"))
            } else if (t.account == a) {
                assertEquals(5L, cursors.getValue("INBOX").beforeUid ?: -1L)
                emit(batch("INBOX", 7, 2, null, 3))
                emit(batch("Archive", 8, 1, null, 9))
                summary(false, "INBOX", "Archive", excluded = setOf("Trash"))
            } else {
                assertTrue(cursors.isEmpty())
                emit(batch("INBOX", 7, 1, null, 9))
                summary(false, "INBOX")
            }
        })
        assertEquals(StructuredBulkOutcome.COMPLETE, result.outcome)
        assertEquals(setOf(origin(a, "INBOX", 9), origin(a, "INBOX", 3),
            origin(a, "Archive", 9, 8), origin(b, "INBOX", 9)), result.origins)
        assertEquals(3, calls)
    }

    @Test fun verifiedSeedResumesWithoutRescanningAndCompletedSeedRelistsScope() {
        val cursor = StructuredSearchCursor(7, 5, false, 1)
        val seed = StructuredBulkSeed(criteria, a, null, false, mapOf("INBOX" to cursor),
            setOf(origin(a, "INBOX", 9)), setOf("INBOX"), setOf("Trash"))
        var calls = 0
        val result = run(listOf(target(seed = seed)), StructuredBulkFetch { _, _, cursors, _, emit ->
            calls++
            assertEquals(cursor, cursors["INBOX"])
            emit(batch("INBOX", 7, 2, null, 3))
            summary(false, "INBOX", excluded = setOf("Trash"))
        })
        assertEquals(StructuredBulkOutcome.COMPLETE, result.outcome)
        assertEquals(setOf(origin(a, "INBOX", 9), origin(a, "INBOX", 3)), result.origins)
        assertEquals(1, calls)
        val complete = seed.copy(cursors = mapOf("INBOX" to StructuredSearchCursor(7, done = true, round = 2)))
        val relisted = run(listOf(target(seed = complete)), StructuredBulkFetch { _, _, cursors, _, _ ->
            assertTrue(cursors.getValue("INBOX").done)
            calls++
            summary(false, "INBOX", excluded = setOf("Trash"))
        })
        assertEquals(StructuredBulkOutcome.COMPLETE, relisted.outcome)
        assertEquals(2, calls)
    }

    @Test fun partialOrInvalidSeedCannotBecomeAnActionSubset() {
        val seed = StructuredBulkSeed(criteria, a, null, false,
            mapOf("INBOX" to StructuredSearchCursor(7, 5, false, 1)),
            setOf(origin(a, "INBOX", 9)), setOf("INBOX"))
        var calls = 0
        val never = StructuredBulkFetch { _, _, _, _, _ -> calls++; error("invalid seed must not fetch") }
        failed(run(listOf(target(seed = seed.copy(partial = true))), never))
        failed(run(listOf(target(seed = seed.copy(criteria = SearchCriteria()))), never))
        failed(run(listOf(target(seed = seed.copy(origins = setOf(origin(b, "INBOX", 9))))), never))
        failed(run(listOf(target(seed = seed.copy(origins = setOf(origin(a, "INBOX", 3))))), never))
        failed(run(listOf(target(seed = seed.copy(includedFolders = setOf("Archive")))), never))
        failed(run(listOf(target(a.copy(password = "new"), seed = seed)), never))
        assertEquals(0, calls)
    }

    @Test fun partialListingAndScopeChangesDiscardAllPreviouslyVerifiedOrigins() {
        for (bad in listOf(StructuredSearchSummary(false, true, includedFolders = setOf("INBOX")),
            StructuredSearchSummary(false, false), StructuredSearchSummary(false, false, true, includedFolders = setOf("INBOX")))) {
            failed(run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
                emit(batch("INBOX", 7, 1, null, 9)); bad
            }))
        }
        for (changed in listOf(summary(false, "INBOX", "Archive"),
            summary(false, "INBOX", excluded = setOf("Junk")))) {
            failed(run(fetch = StructuredBulkFetch { _, _, cursors, _, emit ->
                if (cursors.isEmpty()) {
                    emit(batch("INBOX", 7, 1, 5, 9))
                    summary(true, "INBOX", excluded = setOf("Trash"))
                } else { emit(batch("INBOX", 7, 2, null, 3)); changed }
            }))
        }
        failed(run(listOf(target(folders = listOf("INBOX"))), StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX", 7, 1, null, 9)); summary(false, "INBOX", "Archive")
        }))
    }

    @Test fun noProgressGenerationChangesWrongStampAndOwnedBoundaryFailClosed() {
        failed(run(fetch = StructuredBulkFetch { _, _, _, _, _ -> summary(true, "INBOX") }))
        for (bad in listOf(batch("INBOX", 8, 2, null, 3),
            batch("INBOX", 7, 2, 5, 3), batch("INBOX", 7, 2, null, 9),
            batch("INBOX", 7, 2, null, 3).let { it.copy(page = it.page!!.copy(searchIncomplete = true)) },
            batch("INBOX", 7, 2, null, 3).let { value ->
                val page = value.page!!
                value.copy(page = page.copy(envelopes = page.envelopes.map { e -> e.copy(mailboxObservation = 999) }))
            })) {
            failed(run(fetch = StructuredBulkFetch { _, _, cursors, _, emit ->
                if (cursors.isEmpty()) { emit(batch("INBOX", 7, 1, 5, 9)); summary(true, "INBOX") }
                else { emit(bad); summary(false, "INBOX") }
            }))
        }
        failed(run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX", 7, 1, null, 8, 8)); summary(false, "INBOX")
        }))
        failed(run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX", 7, 1, null, 8)); summary(false, "INBOX", "Unvisited")
        }))
    }

    @Test fun cancellationAndAllThreeLimitsNeverExposePartialMatchSet() {
        var continued = true
        failed(run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX", 7, 1, null, 9)); continued = false; summary(false, "INBOX")
        }, active = { continued }), StructuredBulkOutcome.CANCELLED)
        failed(run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX", 7, 1, null, 8, 9)); summary(false, "INBOX")
        }, limits = StructuredBulkSearch.Limits(maxOrigins = 1)), StructuredBulkOutcome.LIMIT)
        failed(run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX", 7, 1, 5, 9)); summary(true, "INBOX")
        }, limits = StructuredBulkSearch.Limits(maxVisits = 1)), StructuredBulkOutcome.LIMIT)
        var clock = 0L
        failed(run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX", 7, 1, null, 9)); clock = 100L; summary(false, "INBOX")
        }, limits = StructuredBulkSearch.Limits(maxElapsedMillis = 100L), now = { clock }), StructuredBulkOutcome.LIMIT)
    }

    @Test fun completeEmptyMailboxHasNoOriginsAndNoFalsePending() {
        val result = run(fetch = StructuredBulkFetch { _, _, _, _, emit ->
            emit(batch("INBOX")); summary(false, "INBOX")
        })
        assertEquals(StructuredBulkOutcome.COMPLETE, result.outcome)
        assertTrue(result.origins.isEmpty())
    }
}
