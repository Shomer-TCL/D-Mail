package com.shomer.email.db

/** Deterministic max-min retention quotas. Rows and bodies use independent budgets.
 * An account with fewer rows than its fair share keeps them all; spare quota
 * is redistributed among larger accounts. No quota invents rows or exceeds the cap.
 */
internal object CacheFairShare {
    fun retain(counts: Map<String, Int>, limit: Int, preferredAccount: String? = null): Map<String, Int> {
        require(limit >= 0 && counts.values.all { it >= 0 })
        val sorted = counts.toSortedMap()
        val total = sorted.values.sumOf { it.toLong() }
        val target = minOf(total, limit.toLong())
        if (total <= target) return sorted

        // Largest uniform water level whose total allocation fits. Use Long arithmetic
        // for midpoint and sums so even arbitrary Int-sized input cannot wrap.
        fun used(level: Long): Long = sorted.values.sumOf { minOf(it.toLong(), level) }
        var low = 0L
        var high = target
        while (low < high) {
            val mid = low + (high - low + 1) / 2
            if (used(mid) <= target) low = mid else high = mid - 1
        }
        val result = sorted.mapValuesTo(linkedMapOf()) { (_, count) -> minOf(count.toLong(), low).toInt() }
        var remainder = target - result.values.sumOf { it.toLong() }
        // At the maximal level each unsatisfied account needs at most one extra
        // quota for the remainder. The newly saved body's account receives first
        // preference, including when active accounts exceed the entire body cap.
        fun extra(account: String) {
            val retained = result[account] ?: return
            if (remainder > 0 && retained < sorted.getValue(account)) {
                result[account] = retained + 1
                remainder--
            }
        }
        preferredAccount?.let(::extra)
        for (account in sorted.keys) if (account != preferredAccount) extra(account)
        check(remainder == 0L)
        return result
    }
}
