package com.example.feeder.discovery

/**
 * Pure-JVM measured-yield policy for discovery search surfaces.
 *
 * The ledger stores per-surface attempts and yielded items separately from
 * endpoint cooldowns/circuit state. Surface ordering uses a Laplace-smoothed
 * items-per-attempt score so a brand-new surface is neutral (0.5), a surface
 * that keeps returning nothing drops below neutral, and a productive surface
 * rises above it. No surface is ever permanently dropped; health/cooldown
 * rotation still decides which surfaces are ready to try.
 */
object SurfaceYieldPolicy {

    /** Neutral score for an unseen surface. */
    const val DEFAULT_SCORE: Double = 0.5

    /** Smoothed measured yield: (items + 1) / (attempts + 2). */
    fun score(entry: SurfaceYieldEntry?): Double {
        if (entry == null) return DEFAULT_SCORE
        val attempts = entry.attempts.coerceAtLeast(0)
        val items = entry.items.coerceAtLeast(0)
        return (items + 1.0) / (attempts + 2.0)
    }

    fun scoreAll(entries: Map<String, SurfaceYieldEntry>): Map<String, Double> =
        entries.mapValues { score(it.value) }

    /** Applies one completed surface attempt to its measured-yield record. */
    fun record(
        previous: SurfaceYieldEntry?,
        itemsProduced: Int,
        outcome: EndpointBudgetPolicy.Outcome,
    ): SurfaceYieldEntry {
        val base = previous ?: SurfaceYieldEntry()
        val items = itemsProduced.coerceAtLeast(0)
        return base.copy(
            attempts = base.attempts + 1,
            successes = base.successes + if (outcome == EndpointBudgetPolicy.Outcome.SUCCESS) 1 else 0,
            empties = base.empties + if (outcome == EndpointBudgetPolicy.Outcome.EMPTY) 1 else 0,
            throttles = base.throttles + if (outcome == EndpointBudgetPolicy.Outcome.THROTTLE) 1 else 0,
            items = base.items + items,
        )
    }

    /**
     * Orders [defaultOrder] by measured yield (highest first), preserving
     * [defaultOrder] as the tie-breaker for equal/unknown scores. Surfaces are
     * never added or removed here; callers pass only ready surfaces.
     */
    fun order(
        defaultOrder: List<String>,
        scores: Map<String, Double>,
    ): List<String> {
        if (scores.isEmpty()) return defaultOrder
        return defaultOrder.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<String>> { (_, id) ->
                    scores[id] ?: DEFAULT_SCORE
                }.thenBy { it.index },
            )
            .map { it.value }
    }
}
