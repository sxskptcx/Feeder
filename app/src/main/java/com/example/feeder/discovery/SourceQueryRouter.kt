package com.example.feeder.discovery

import kotlin.math.roundToInt

/**
 * Phase 3.5h - routes the weighted query mix to the five platforms.
 *
 * The user's source weights decide how many queries each platform receives:
 * equal weights split the batch evenly, a 0% platform gets nothing, and a
 * single 100% platform takes them all (strict mode, capped per platform).
 * A query is routed to one platform (the request budget stays bounded);
 * the adapter for that platform decides how to turn it into candidates.
 *
 * Pure JVM and deterministic.
 */
object SourceQueryRouter {

    const val MAX_PER_SOURCE: Int = 30

    data class Plan(
        val routes: Map<String, List<String>>,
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
    ): Plan {
        val cap = maxPerSource.coerceAtLeast(0)
        val allowed = SourceWeightPolicy.SOURCES.filter { it in available }
        val routes = SourceWeightPolicy.SOURCES.associateWith { emptyList<String>() }
            .toMutableMap()
        if (queries.isEmpty() || allowed.isEmpty() || cap == 0) {
            return Plan(routes, SourceWeightPolicy.strictSource(weights), 0)
        }
        val ordered = queries.sortedWith(
            compareByDescending<QueryMixPolicy.Query> { it.weight }.thenBy { it.text },
        )
        val strict = SourceWeightPolicy.strictSource(weights)
            ?.takeIf { it in allowed }
        if (strict != null) {
            val taken = ordered.take(cap).map { it.text }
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
        // Deal round-robin in weight order: every platform receives a
        // representative slice of the whole mix (menu, adjacent, AI)
        // instead of an arbitrary contiguous block.
        var cursor = 0
        for (query in ordered) {
            var tries = 0
            while (tries < sources.size && (remaining[sources[cursor]] ?: 0) <= 0) {
                cursor = (cursor + 1) % sources.size
                tries++
            }
            val source = sources[cursor]
            if ((remaining[source] ?: 0) <= 0) break
            val already = routes[source].orEmpty()
            if (query.text.lowercase() !in already.map { it.lowercase() }) {
                routes[source] = already + query.text
                remaining[source] = remaining[source]!! - 1
            }
            cursor = (cursor + 1) % sources.size
        }
        return Plan(routes, null, ordered.size - routes.values.sumOf { it.size })
    }
}
