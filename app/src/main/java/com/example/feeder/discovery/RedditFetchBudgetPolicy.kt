package com.example.feeder.discovery

/**
 * Pure wall-clock budget rules for one Reddit Refeed:
 *  - scoped/global menu searches get a clean sub-budget so they cannot starve
 *    fast browse/top-up filling the remaining Reddit quota;
 *  - browse keeps the full source deadline and only needs Embed top-up when
 *    Shreddit browse did not fill the remaining quota.
 */
object RedditFetchBudgetPolicy {
    const val SCOPED_SEARCH_SUB_BUDGET_MS: Long = 7_500L
    const val MAX_SHREDDIT_RANDOM_SLOTS: Int = 8
    const val EMBED_TOPUP_CONCURRENCY: Int = 6
    const val DIRECT_EMPTY_MENU_EMBED_CONCURRENCY: Int = 6

    fun searchDeadlineAt(runStartedMs: Long, sourceDeadlineAtMs: Long?): Long {
        val subBudgetDeadline = runStartedMs.coerceAtLeast(0L) + SCOPED_SEARCH_SUB_BUDGET_MS
        return if (sourceDeadlineAtMs == null) {
            subBudgetDeadline
        } else {
            minOf(sourceDeadlineAtMs, subBudgetDeadline)
        }
    }

    fun searchBudgetMs(runStartedMs: Long, sourceDeadlineAtMs: Long?): Long =
        (searchDeadlineAt(runStartedMs, sourceDeadlineAtMs) - runStartedMs).coerceAtLeast(0L)

    fun remainingQuotaAfterSearch(quota: Int, searchAccepted: Int): Int =
        (quota.coerceAtLeast(0) - searchAccepted.coerceAtLeast(0)).coerceAtLeast(0)

    fun needsEmbedTopUp(quota: Int, acceptedSoFar: Int): Boolean =
        acceptedSoFar.coerceAtLeast(0) < quota.coerceAtLeast(0)
}
