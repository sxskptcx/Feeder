package com.example.feeder.discovery

import com.example.feeder.language.LanguagePolicy
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Phase 3.5h - routes the weighted query mix to the five platforms.
 *
 * The user's source weights decide how many queries each platform receives:
 * equal weights split the slice counts evenly, a 0% platform gets nothing,
 * and a single 100% platform takes all slots (strict mode, capped per source).
 * Each source's slice is a stratified sample from the FULL eligible mix, so it
 * preserves the global comfort/menu share by count and the menu item Frequency
 * weight split instead of dealing arbitrary disjoint blocks.
 *
 * Routed values stay full [QueryMixPolicy.Query] objects (text + weight +
 * reason + menu item identity/item weight) so fetchers can honor the mix.
 *
 * Pure JVM and deterministic.
 */
object SourceQueryRouter {

    const val MAX_PER_SOURCE: Int = 30

    data class Plan(
        val routes: Map<String, List<QueryMixPolicy.Query>>,
        val strictSource: String?,
        /** Queries that did not fit under the per-source cap. */
        val dropped: Int,
    ) {
        val total: Int get() = routes.values.sumOf { it.size }
    }

    fun route(
        queries: List<QueryMixPolicy.Query>,
        weights: Map<String, Double>,
        available: Set<String> = SourceWeightPolicy.SOURCES.toSet(),
        maxPerSource: Int = MAX_PER_SOURCE,
        allowedLanguages: Collection<String> = emptyList(),
    ): Plan {
        val cap = maxPerSource.coerceAtLeast(0)
        val allowed = SourceWeightPolicy.SOURCES.filter { it in available }
        val routes = SourceWeightPolicy.SOURCES
            .associateWith { emptyList<QueryMixPolicy.Query>() }
            .toMutableMap()
        val eligible = if (allowedLanguages.isEmpty()) {
            queries
        } else {
            // Confidently off-language queries are never sent to a platform;
            // unknown ("und") / proper-noun queries pass so a filter cannot
            // starve the routed mix. Insert-time filtering still applies.
            queries.filter { LanguagePolicy.allowsText(it.text, allowedLanguages) }
        }
        if (eligible.isEmpty() || allowed.isEmpty() || cap == 0) {
            return Plan(routes, SourceWeightPolicy.strictSource(weights), 0)
        }
        val ordered = eligible.sortedWith(
            compareByDescending<QueryMixPolicy.Query> { it.weight }.thenBy { it.text },
        )
        val strict = SourceWeightPolicy.strictSource(weights)
            ?.takeIf { it in allowed }
        if (strict != null) {
            val taken = ordered.take(cap)
            routes[strict] = taken
            return Plan(routes, strict, ordered.size - taken.size)
        }

        val shares = SourceWeightPolicy.effective(weights, available)
        val sources = shares.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key },
            )
            .map { it.key }
        val remaining = LinkedHashMap<String, Int>()
        for (source in sources) {
            remaining[source] = (shares[source]!! * ordered.size)
                .roundToInt()
                .coerceIn(0, cap)
        }
        // Rounding can zero every share when a strict language filter leaves
        // only a couple of queries. Never starve routing to zero when at least
        // one eligible query exists.
        if (remaining.values.all { it <= 0 }) {
            remaining[sources.first()] = 1.coerceAtMost(cap)
        }
        // Every source receives a stratified sample from the FULL eligible mix
        // (reason share + menu-item Frequency weights), not an arbitrary
        // disjoint slice. Deterministic per source name for repeatable tests.
        for (source in sources) {
            val count = remaining[source] ?: 0
            if (count <= 0) continue
            val seed = source.hashCode() * 31 + 0x5EED
            routes[source] = QuerySamplingPolicy.sampleStratified(
                ordered,
                count,
                Random(seed),
            )
        }
        val total = routes.values.sumOf { it.size }
        return Plan(routes, null, (ordered.size - total).coerceAtLeast(0))
    }
}
