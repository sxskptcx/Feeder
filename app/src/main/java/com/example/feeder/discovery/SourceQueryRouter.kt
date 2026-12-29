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
        random: Random = Random.Default,
        /**
         * Rotating run counter: consecutive Refeeds assign each bare menu
         * topic to a different platform and shift the menu variant rotation.
         */
        menuRotationOffset: Int = 0,
        /**
         * Phase 6.4 live path: partition menu/free variants distinctly across
         * platforms and rotate bare menu topics. Default false preserves the
         * frozen Phase 1/3 benchmark routing byte-for-byte.
         */
        preferDistinctVariants: Boolean = false,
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
        val minPerActiveSource = minOf(8, ordered.size, cap)
        for (source in sources) {
            val scaled = (shares[source]!! * ordered.size).roundToInt()
            remaining[source] = maxOf(scaled, minPerActiveSource).coerceIn(0, cap)
        }
        if (remaining.values.all { it <= 0 }) {
            remaining[sources.first()] = 1.coerceAtMost(cap)
        }
        if (!preferDistinctVariants) {
            val bareMenuQueries = ordered.filter {
                it.reason == QueryMixPolicy.REASON_MENU &&
                    it.menuItem.isNotBlank() &&
                    it.text.equals(it.menuItem, ignoreCase = true)
            }
            for (source in sources) {
                val count = remaining[source] ?: 0
                if (count <= 0) continue
                val sampled = QuerySamplingPolicy.sampleStratified(
                    ordered,
                    count,
                    random,
                ).toMutableList()
                val present = sampled.mapTo(HashSet()) { it.text.lowercase() }
                for (bare in bareMenuQueries) {
                    if (bare.text.lowercase() in present) continue
                    val replaceIdx = sampled.indexOfLast {
                        it.reason == QueryMixPolicy.REASON_MENU &&
                            it.menuItem.equals(bare.menuItem, ignoreCase = true)
                    }
                    if (replaceIdx >= 0) {
                        present.remove(sampled[replaceIdx].text.lowercase())
                        sampled[replaceIdx] = bare
                        present.add(bare.text.lowercase())
                    }
                }
                routes[source] = sampled
            }
            val totalLegacy = routes.values.sumOf { it.size }
            return Plan(routes, null, (ordered.size - totalLegacy).coerceAtLeast(0))
        }
        val menuQueries = ordered.filter { it.reason == QueryMixPolicy.REASON_MENU }
        val freeQueries = ordered.filter {
            it.reason != QueryMixPolicy.REASON_MENU
        }.distinctBy { QueryHistoryCodec.normalizedKey(it.text) }
        // Cross-platform menu assignment: each menu variant (especially each
        // bare topic) is assigned to at most one platform per run when variants
        // exist; bare topics rotate platforms across consecutive runs.
        val assignedMenu = LinkedHashMap<String, LinkedHashMap<String, QueryMixPolicy.Query>>()
        for (source in sources) assignedMenu[source] = LinkedHashMap()
        fun assignMenu(source: String, query: QueryMixPolicy.Query): Boolean {
            val cap = remaining[source] ?: 0
            val map = assignedMenu[source] ?: return false
            val key = QueryHistoryCodec.normalizedKey(query.text)
            if (cap <= 0 || key.isEmpty() || map.size >= cap || map.containsKey(key)) return false
            map[key] = query
            return true
        }
        val bareMenuQueries = menuQueries
            .filter {
                it.menuItem.isNotBlank() &&
                    it.text.equals(it.menuItem, ignoreCase = true)
            }
            .sortedWith(compareBy<QueryMixPolicy.Query> { it.menuItem.lowercase() }.thenBy { it.text.lowercase() })
            .distinctBy { QueryHistoryCodec.normalizedKey(it.text) }
        val usedMenuKeys = HashSet<String>()
        val rotation = if (sources.isEmpty()) 0 else {
            ((menuRotationOffset % sources.size) + sources.size) % sources.size
        }
        for ((index, bare) in bareMenuQueries.withIndex()) {
            if (sources.isEmpty()) break
            val target = sources[(index + rotation) % sources.size]
            if (assignMenu(target, bare)) {
                usedMenuKeys += QueryHistoryCodec.normalizedKey(bare.text)
            }
        }
        val remainingMenu = menuQueries
            .filter { QueryHistoryCodec.normalizedKey(it.text) !in usedMenuKeys }
            .toMutableList()
        var guard = 0
        while (remainingMenu.isNotEmpty() && guard < menuQueries.size * sources.size + 4) {
            guard++
            val target = sources
                .filter { (assignedMenu[it]?.size ?: 0) < (remaining[it] ?: 0) }
                .sortedWith(
                    compareBy<String> { assignedMenu[it]?.size ?: 0 }
                        .thenByDescending { shares[it] ?: 0.0 }
                        .thenBy { if (it == "REDDIT") 0 else 1 }
                        .thenBy {
                            val base = sources.indexOf(it)
                            ((base - rotation) % sources.size + sources.size) % sources.size
                        },
                )
                .firstOrNull()
            if (target == null) break
            val query = remainingMenu.removeAt(0)
            if (assignMenu(target, query)) {
                usedMenuKeys += QueryHistoryCodec.normalizedKey(query.text)
            }
        }
        // Free queries are partitioned without replacement across platforms
        // whenever the pool has enough distinct variants, so graph/fallback
        // queries are not duplicated on multiple platforms either.
        val remainingFree = freeQueries.toMutableList()
        val freeBySource = LinkedHashMap<String, List<QueryMixPolicy.Query>>()
        for (source in sources) {
            val count = remaining[source] ?: 0
            if (count <= 0) continue
            val assignedCount = assignedMenu[source]?.size ?: 0
            val needFree = (count - assignedCount).coerceAtLeast(0)
            if (needFree <= 0) {
                freeBySource[source] = emptyList()
                continue
            }
            val picked = LinkedHashMap<String, QueryMixPolicy.Query>()
            if (remainingFree.isNotEmpty()) {
                val sampled = QuerySamplingPolicy.sampleStratified(
                    remainingFree,
                    needFree,
                    random,
                )
                for (query in sampled) {
                    val key = QueryHistoryCodec.normalizedKey(query.text)
                    if (key.isNotEmpty()) picked.putIfAbsent(key, query)
                }
                val usedKeys = picked.keys
                remainingFree.removeAll { QueryHistoryCodec.normalizedKey(it.text) in usedKeys }
            }
            if (picked.size < needFree && freeQueries.isNotEmpty()) {
                // Only wrap if the pool is genuinely smaller than the routed
                // slice capacity.
                val extra = QuerySamplingPolicy.sample(
                    freeQueries,
                    needFree - picked.size,
                    random,
                )
                for (query in extra) {
                    val key = QueryHistoryCodec.normalizedKey(query.text)
                    if (key.isNotEmpty() && picked.size < needFree) {
                        picked.putIfAbsent(key, query)
                    }
                }
            }
            freeBySource[source] = picked.values.toList()
        }
        for (source in sources) {
            val count = remaining[source] ?: 0
            if (count <= 0) continue
            val assigned = assignedMenu[source]?.values?.toList().orEmpty()
                .sortedWith(
                    compareByDescending<QueryMixPolicy.Query> { it.weight }
                        .thenBy { it.text.lowercase() },
                )
            val slice = ArrayList<QueryMixPolicy.Query>(count)
            for (query in assigned) if (slice.size < count) slice += query
            for (query in freeBySource[source].orEmpty()) if (slice.size < count) slice += query
            routes[source] = slice
        }
        val total = routes.values.sumOf { it.size }
        return Plan(routes, null, (ordered.size - total).coerceAtLeast(0))
    }
}
