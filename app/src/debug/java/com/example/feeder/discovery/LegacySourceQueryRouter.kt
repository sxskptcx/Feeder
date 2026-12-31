package com.example.feeder.discovery

import com.example.feeder.discovery.SourceQueryRouter.Plan
import com.example.feeder.language.LanguagePolicy
import kotlin.math.roundToInt
import kotlin.random.Random

fun SourceQueryRouter.route(
        queries: List<QueryMixPolicy.Query>,
        weights: Map<String, Double>,
        available: Set<String> = SourceWeightPolicy.SOURCES.toSet(),
        maxPerSource: Int = SourceQueryRouter.MAX_PER_SOURCE,
        allowedLanguages: Collection<String> = emptyList(),
        /** Optional quota-proportional routing shares (e.g. 31/30/13/13/13). */
        quotaShares: Map<String, Double> = emptyMap(),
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
        /** Preserve old weighted menu split for the pure benchmark baseline. */
        legacyWeightedMenuSplit: Boolean = false,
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

        val quotaAllowed = quotaShares.filterKeys { it in allowed }.filterValues { it.isFinite() && it > 0.0 }
        val quotaTotal = quotaAllowed.values.sum()
        val shares = if (quotaTotal > 0.0) {
            quotaAllowed.mapValues { it.value / quotaTotal }
        } else {
            SourceWeightPolicy.effective(weights, available)
        }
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
                    legacyWeightedMenuSplit = legacyWeightedMenuSplit,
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
        // Each platform gets its OWN shuffled balanced split across ALL active
        // menu items. Variants are reused across platforms only after an
        // item's distinct variant pool is exhausted, so every platform still
        // sees every active menu item instead of "item A on YT, item B on X".
        val menuByItem = LinkedHashMap<String, MutableList<QueryMixPolicy.Query>>()
        for (query in menuQueries) {
            val itemKey = QueryHistoryCodec.normalizedKey(query.menuItem)
                .ifEmpty { "_" }
            val pool = menuByItem.getOrPut(itemKey) { ArrayList() }
            val textKey = QueryHistoryCodec.normalizedKey(query.text)
            if (textKey.isNotEmpty() && pool.none { QueryHistoryCodec.normalizedKey(it.text) == textKey }) {
                pool += query
            }
        }
        val menuItemOrderBase = menuByItem.keys.toList()
        val itemPools = menuByItem.mapValues { (_, list) -> list.shuffled(random) }
        val usedVariantKeysByItem = HashMap<String, HashSet<String>>()
        val reuseCursorByItem = HashMap<String, Int>()
        val assignedMenu = LinkedHashMap<String, List<QueryMixPolicy.Query>>()
        val menuShareFraction = if (ordered.isEmpty()) 0.0 else {
            menuQueries.size.toDouble() / ordered.size.toDouble()
        }
        for (source in sources) {
            val sliceCap = remaining[source] ?: 0
            if (sliceCap <= 0 || menuQueries.isEmpty()) {
                assignedMenu[source] = emptyList()
                continue
            }
            val proportional = (menuShareFraction * sliceCap).roundToInt()
            val desired = minOf(sliceCap, maxOf(menuItemOrderBase.size, proportional))
            val caps = IntArray(menuItemOrderBase.size) { index ->
                itemPools[menuItemOrderBase[index]]?.size ?: 0
            }
            val distinctMenuTotal = caps.sum()
            val counts = MenuBalancePolicy.balancedCountsCapped(
                count = menuItemOrderBase.size,
                budget = minOf(desired, distinctMenuTotal),
                caps = caps,
                random = random,
            )
            val itemOrder = MenuBalancePolicy.shuffledOrder(menuItemOrderBase.size, random)
            val selectedByItem = HashMap<String, MutableList<QueryMixPolicy.Query>>()
            for (itemIndex in itemOrder) {
                val itemKey = menuItemOrderBase[itemIndex]
                val want = counts.getOrElse(itemIndex) { 0 }
                if (want <= 0) continue
                val pool = itemPools[itemKey].orEmpty()
                if (pool.isEmpty()) continue
                val used = usedVariantKeysByItem.getOrPut(itemKey) { HashSet() }
                val picked = ArrayList<QueryMixPolicy.Query>(want)
                val pickedKeys = HashSet<String>()
                var attempts = 0
                while (picked.size < want && attempts < pool.size * 2 + want) {
                    attempts++
                    val candidate = pool.firstOrNull { query ->
                        val key = QueryHistoryCodec.normalizedKey(query.text)
                        key !in used && key !in pickedKeys
                    } ?: run {
                        val cursor = reuseCursorByItem[itemKey] ?: 0
                        val reused = pool[cursor % pool.size]
                        reuseCursorByItem[itemKey] = (cursor + 1) % pool.size
                        reused
                    }
                    val key = QueryHistoryCodec.normalizedKey(candidate.text)
                    if (key.isEmpty() || !pickedKeys.add(key)) continue
                    used += key
                    picked += candidate
                }
                if (picked.isNotEmpty()) {
                    selectedByItem[itemKey] = picked.shuffled(random).toMutableList()
                }
            }
            val groups = selectedByItem
            val orderedKeys = menuItemOrderBase.filter { it in groups }.shuffled(random)
            assignedMenu[source] = MenuBalancePolicy.interleave(groups, orderedKeys, sliceCap)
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
            val assigned = assignedMenu[source].orEmpty()
            val slice = ArrayList<QueryMixPolicy.Query>(count)
            for (query in assigned) if (slice.size < count) slice += query
            for (query in freeBySource[source].orEmpty()) if (slice.size < count) slice += query
            routes[source] = slice
        }
        val total = routes.values.sumOf { it.size }
        return Plan(routes, null, (ordered.size - total).coerceAtLeast(0))
    }
