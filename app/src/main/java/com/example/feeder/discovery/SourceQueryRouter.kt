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
        val slots = ArrayList<String>()
        for ((source, share) in shares.entries.sortedWith(
            compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key },
        )) {
            val count = (share * ordered.size).roundToInt().coerceIn(0, cap)
            repeat(count) { slots += source }
        }
        // Rounding can leave too many or too few slots; trim or top up the
        // strongest source that is still under its cap.
        while (slots.size > ordered.size) slots.removeAt(slots.lastIndex)
        var index = 0
        while (slots.size < ordered.size) {
            val source = shares.entries
                .sortedByDescending { it.value }
                .map { it.key }
                .getOrNull(index % shares.size)
                ?: break
            if (routes[source].orEmpty().size + slots.count { it == source } < cap) {
                slots += source
            }
            index++
            if (index > ordered.size * 2) break
        }
        val grouped = LinkedHashMap<String, MutableList<String>>()
        for ((i, query) in ordered.withIndex()) {
            val source = slots.getOrNull(i) ?: continue
            grouped.getOrPut(source) { ArrayList() } += query.text
        }
        for ((source, list) in grouped) routes[source] = list
        return Plan(routes, null, ordered.size - slots.size)
    }
}
