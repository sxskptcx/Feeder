package com.example.feeder.discovery

import kotlin.math.max
import kotlin.random.Random

/**
 * Weighted sampling and combination rules for routed discovery queries.
 *
 * Pure JVM and deterministic for a supplied [Random]. Weights come from
 * [QueryMixPolicy.Query.weight]; a query with a larger share of the mix is
 * proportionally more likely to be sent by a platform fetcher.
 */
object QuerySamplingPolicy {

    private val WHITESPACE = Regex("\\s+")

    private fun normalize(text: String): String =
        text.replace(WHITESPACE, " ").trim().lowercase()

    /** Case-insensitive dedupe preserving the first spelling/order. */
    fun dedupe(queries: List<QueryMixPolicy.Query>): List<QueryMixPolicy.Query> =
        queries
            .filter { it.text.isNotBlank() }
            .distinctBy { normalize(it.text) }

    /** Weighted draw without replacement, preserving the full Query object. */
    fun sample(
        queries: List<QueryMixPolicy.Query>,
        count: Int,
        random: Random = Random.Default,
    ): List<QueryMixPolicy.Query> {
        if (count <= 0 || queries.isEmpty()) return emptyList()
        val pool = dedupe(queries).toMutableList()
        val out = ArrayList<QueryMixPolicy.Query>(minOf(count, pool.size))
        repeat(count) {
            if (pool.isEmpty()) return@repeat
            val index = weightedIndex(pool.map { itemWeight(it) }, random)
            out += pool.removeAt(index)
        }
        return out
    }

    /**
     * Reason-aware stratified sample: allocates the requested count across
     * reasons proportionally to each reason's share of the mix (largest
     * remainder), then draws weighted without replacement inside each reason.
     * With a mix whose menu share is 50% by count, a 10-query sample therefore
     * contains 5 menu queries and 5 free queries. Duplicate texts are never
     * returned.
     */
    fun sampleStratified(
        queries: List<QueryMixPolicy.Query>,
        count: Int,
        random: Random = Random.Default,
        prefer: ((QueryMixPolicy.Query) -> Boolean)? = null,
        /** Preserve the old weighted item split for the pure benchmark baseline. */
        legacyWeightedMenuSplit: Boolean = false,
    ): List<QueryMixPolicy.Query> {
        if (count <= 0 || queries.isEmpty()) return emptyList()
        val pool = dedupe(queries)
        if (pool.size <= count) return sample(pool, count, random)

        val groups = LinkedHashMap<String, MutableList<QueryMixPolicy.Query>>()
        for (query in pool) {
            groups.getOrPut(query.reason) { ArrayList() } += query
        }
        val groupWeight = groups.mapValues { (_, list) ->
            list.sumOf { itemWeight(it) }
        }
        val totalWeight = groupWeight.values.sum()
        val quotaByReason = LinkedHashMap<String, Int>()
        if (totalWeight <= 0.0) {
            // Fall back to count-based allocation.
            val total = pool.size
            var allocated = 0
            for ((reason, list) in groups) {
                val exact = count.toDouble() * list.size / total
                val value = exact.toInt().coerceAtLeast(0)
                quotaByReason[reason] = value
                allocated += value
            }
            distributeRemainder(
                quotaByReason,
                count - allocated,
                groups.keys.sortedWith(compareByDescending<String> { groups.getValue(it).size }.thenBy { it }),
            )
        } else {
            var allocated = 0
            val fractions = LinkedHashMap<String, Double>()
            for ((reason, weight) in groupWeight) {
                val exact = count.toDouble() * weight / totalWeight
                val value = exact.toInt().coerceAtLeast(0)
                    .coerceAtMost(groups.getValue(reason).size)
                quotaByReason[reason] = value
                fractions[reason] = exact - exact.toInt()
                allocated += value
            }
            var remainder = count - allocated
            val order = groups.keys.sortedWith(
                compareByDescending<String> { fractions[it] ?: 0.0 }.thenBy { it },
            )
            var index = 0
            var guard = 0
            while (remainder > 0 && order.isNotEmpty() && guard < order.size * (count + 1)) {
                val reason = order[index % order.size]
                val current = quotaByReason[reason] ?: 0
                if (current < groups.getValue(reason).size) {
                    quotaByReason[reason] = current + 1
                    remainder--
                }
                index++
                guard++
            }
        }

        fun pick(
            list: List<QueryMixPolicy.Query>,
            wanted: Int,
        ): List<QueryMixPolicy.Query> {
            if (wanted <= 0 || list.isEmpty()) return emptyList()
            if (prefer == null) return sample(list, wanted, random)
            val preferred = list.filter(prefer)
            val rest = list.filterNot(prefer)
            val takePreferred = minOf(wanted, preferred.size)
            val first = sample(preferred, takePreferred, random)
            if (first.size >= wanted) return first
            return first + sample(rest, wanted - first.size, random)
        }

        val out = ArrayList<QueryMixPolicy.Query>(count)
        val used = HashSet<String>()
        for ((reason, list) in groups) {
            val wanted = quotaByReason[reason] ?: 0
            if (wanted <= 0) continue
            if (reason == QueryMixPolicy.REASON_MENU && list.any { it.menuItem.isNotBlank() }) {
                val byItem = LinkedHashMap<String, MutableList<QueryMixPolicy.Query>>()
                if (legacyWeightedMenuSplit) {
                    for (query in list) {
                        val key = query.menuItem.ifBlank { "_" }
                        byItem.getOrPut(key) { ArrayList() } += query
                    }
                    val itemWeights = byItem.mapValues { (_, items) ->
                        items.first().itemWeight.let { w ->
                            if (w.isFinite() && w > 0.0) w else items.sumOf { validWeight(it.weight) }
                        }
                    }
                    val split = allocateCounts(
                        total = wanted,
                        weights = itemWeights,
                        caps = byItem.mapValues { it.value.size },
                    )
                    for ((itemKey, items) in byItem) {
                        val itemWanted = split[itemKey] ?: 0
                        if (itemWanted <= 0) continue
                        for (query in sample(items, itemWanted, random)) {
                            if (used.add(normalize(query.text))) out += query
                        }
                    }
                } else {
                    // Split the menu reason share across menu items with shuffled
                    // balanced round-robin (equal within ±1, random remainder
                    // recipients, interleaved sequence across items).
                    for (query in list) {
                        val key = query.menuItem.trim().lowercase().ifEmpty { "_" }
                        byItem.getOrPut(key) { ArrayList() } += query
                    }
                    val itemKeys = byItem.keys.toList()
                    val caps = IntArray(itemKeys.size) { index ->
                        byItem.getValue(itemKeys[index]).size
                    }
                    val split = MenuBalancePolicy.balancedCountsCapped(
                        count = itemKeys.size,
                        budget = wanted,
                        caps = caps,
                        random = random,
                    )
                    val selectedByItem = HashMap<String, List<QueryMixPolicy.Query>>()
                    for ((index, itemKey) in itemKeys.withIndex()) {
                        val itemWanted = split.getOrElse(index) { 0 }
                        if (itemWanted <= 0) continue
                        selectedByItem[itemKey] = pick(
                            byItem.getValue(itemKey),
                            itemWanted,
                        )
                    }
                    val order = MenuBalancePolicy.shuffledOrder(itemKeys.size, random)
                        .map { itemKeys[it] }
                        .filter { it in selectedByItem }
                    for (query in MenuBalancePolicy.interleave(selectedByItem, order, wanted)) {
                        if (used.add(normalize(query.text))) out += query
                    }
                }
            } else {
                for (query in pick(list, wanted)) {
                    if (used.add(normalize(query.text))) out += query
                }
            }
        }
        // Fill any rounding/shortfall slots from the remaining pool.
        if (out.size < count) {
            val leftover = pool.filter { normalize(it.text) !in used }
            val extra = pick(leftover, count - out.size)
            for (query in extra) {
                if (used.add(normalize(query.text))) out += query
            }
        }
        return out.take(count)
    }

    private fun allocateCounts(
        total: Int,
        weights: Map<String, Double>,
        caps: Map<String, Int>,
    ): Map<String, Int> {
        val result = LinkedHashMap<String, Int>()
        weights.keys.forEach { result[it] = 0 }
        if (total <= 0 || weights.isEmpty()) return result
        val clean = weights.mapValues { (_, w) -> if (w.isFinite() && w > 0.0) w else 0.0 }
        val sum = clean.values.sum()
        if (sum <= 0.0) {
            val order = caps.keys.sortedWith(compareByDescending<String> { caps[it] ?: 0 }.thenBy { it })
            distributeCapped(result, total, order, caps)
            return result
        }
        val fractions = LinkedHashMap<String, Double>()
        var allocated = 0
        for ((key, weight) in clean) {
            val exact = total.toDouble() * weight / sum
            val value = exact.toInt().coerceAtLeast(0).coerceAtMost(caps[key] ?: Int.MAX_VALUE)
            result[key] = value
            fractions[key] = exact - exact.toInt()
            allocated += value
        }
        var remaining = total - allocated
        val order = clean.keys.sortedWith(
            compareByDescending<String> { fractions[it] ?: 0.0 }.thenBy { it },
        )
        var index = 0
        var guard = 0
        while (remaining > 0 && order.isNotEmpty() && guard < order.size * (total + 1)) {
            val key = order[index % order.size]
            val cap = caps[key] ?: Int.MAX_VALUE
            if ((result[key] ?: 0) < cap) {
                result[key] = (result[key] ?: 0) + 1
                remaining--
            }
            index++
            guard++
        }
        return result
    }

    private fun distributeCapped(
        result: MutableMap<String, Int>,
        total: Int,
        order: List<String>,
        caps: Map<String, Int>,
    ) {
        var left = total
        var index = 0
        var guard = 0
        while (left > 0 && order.isNotEmpty() && guard < order.size * (total + 1)) {
            val key = order[index % order.size]
            val cap = caps[key] ?: Int.MAX_VALUE
            if ((result[key] ?: 0) < cap) {
                result[key] = (result[key] ?: 0) + 1
                left--
            }
            index++
            guard++
        }
    }

    private fun distributeRemainder(
        quotas: MutableMap<String, Int>,
        remainder: Int,
        order: List<String>,
    ) {
        var left = remainder
        var index = 0
        while (left > 0 && order.isNotEmpty()) {
            val key = order[index % order.size]
            quotas[key] = (quotas[key] ?: 0) + 1
            left--
            index++
        }
    }

    /**
     * Interleaves tags and routed queries so neither side can truncate the
     * other away (the Instagram regression). Duplicates are removed
     * case-insensitively while preserving the first spelling.
     */
    fun interleave(tags: List<String>, queries: List<String>): List<String> {
        val out = LinkedHashMap<String, String>()
        fun add(raw: String) {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return
            out.putIfAbsent(cleaned.lowercase(), cleaned)
        }
        val slots = max(tags.size, queries.size)
        for (index in 0 until slots) {
            if (index < tags.size) add(tags[index])
            if (index < queries.size) add(queries[index])
        }
        return out.values.toList()
    }

    /** Count of sampled queries per reason, useful for relevance assertions. */
    fun reasonCounts(queries: List<QueryMixPolicy.Query>): Map<String, Int> =
        queries.groupingBy { it.reason }.eachCount()

    private fun itemWeight(query: QueryMixPolicy.Query): Double {
        // Query.weight already encodes the menu item Frequency split from the
        // mix; weighting by itemWeight again would double-count it.
        val share = query.weight
        if (share.isFinite() && share > 0.0) return validWeight(share)
        return validWeight(query.itemWeight)
    }

    private fun validWeight(weight: Double): Double =
        if (weight.isFinite() && weight > 0.0) weight else 0.0

    private fun weightedIndex(weights: List<Double>, random: Random): Int {
        if (weights.isEmpty()) return 0
        val total = weights.sumOf { it.coerceAtLeast(0.0) }
        if (total <= 0.0) return random.nextInt(weights.size)
        var draw = random.nextDouble() * total
        for (index in weights.indices) {
            draw -= weights[index].coerceAtLeast(0.0)
            if (draw <= 0.0) return index
        }
        return weights.lastIndex
    }
}
