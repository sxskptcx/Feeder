package com.example.feeder.discovery

import kotlin.math.floor

/**
 * Pure-JVM quota contract for the discovery pool.
 *
 * The pool target is [TOTAL] unplayed candidates distributed across the
 * ENABLED sources using the fixed single-source-of-truth quota table
 * [SourceFetchPlanPolicy.FIXED_QUOTAS]:
 *
 *     YouTube 31 (lead), Reddit 30 (lead), X 13, Instagram 13, TikTok 13 = 100
 *
 * When a user mutes a source (weight 0), its slots are redistributed across
 * the remaining enabled sources proportionally to their fixed base quotas via
 * largest-remainder allocation. A single enabled source owns all 100 slots.
 * Arbitrary non-platform weight maps (tests/tools) still use weighted
 * largest-remainder allocation.
 */
object PoolQuotaPolicy {

    const val TOTAL: Int = 100

    /** Refill should start below this total, even before every source is short. */
    const val LOW_WATER_MARK: Int = 90

    val FIXED_TARGETS: Map<String, Int> get() = SourceFetchPlanPolicy.FIXED_QUOTAS

    /**
     * Largest-remainder targets for [total] slots across [weights].
     *
     * For the five platform sources, the magnitude of a positive weight is
     * ignored (it is an on/off toggle); allocation follows FIXED_QUOTAS among
     * enabled sources. Sources with 0 / non-finite / negative weights get 0.
     */
    fun targets(
        weights: Map<String, Double>,
        total: Int = TOTAL,
    ): Map<String, Int> {
        val result = LinkedHashMap<String, Int>()
        weights.keys.forEach { result[it] = 0 }
        if (total <= 0 || weights.isEmpty()) return result
        val clean = weights.mapValues { (_, w) ->
            if (w.isFinite() && w > 0.0) w else 0.0
        }
        val active = clean.filterValues { it > 0.0 }
        if (active.isEmpty()) return result

        val knownPlatforms = weights.keys.all { it in FIXED_TARGETS }
        val base: Map<String, Double> = if (knownPlatforms) {
            active.mapValues { (source, _) -> FIXED_TARGETS[source]!!.toDouble() }
        } else {
            active
        }
        if (active.size == 1) {
            result[active.keys.first()] = total
            return result
        }
        val totalWeight = base.values.sum()
        if (totalWeight <= 0.0) return result

        val fractions = LinkedHashMap<String, Double>()
        var allocated = 0
        for ((source, weight) in base) {
            val exact = total.toDouble() * weight / totalWeight
            val floorValue = floor(exact).toInt().coerceAtLeast(0)
            result[source] = floorValue
            fractions[source] = exact - floorValue
            allocated += floorValue
        }
        var remainder = total - allocated
        if (remainder > 0) {
            val order = base.keys.sortedWith(
                compareByDescending<String> { fractions[it] ?: 0.0 }.thenBy { it },
            )
            var index = 0
            while (remainder > 0 && order.isNotEmpty()) {
                val source = order[index % order.size]
                result[source] = (result[source] ?: 0) + 1
                remainder--
                index++
            }
        }
        return result
    }

    /**
     * Exact positive slots still missing for each source. Sources at or above
     * their target return 0 (never negative). Inactive sources always return 0.
     */
    fun deficits(
        currentCounts: Map<String, Int>,
        weights: Map<String, Double>,
        total: Int = TOTAL,
    ): Map<String, Int> {
        val targets = targets(weights, total)
        val result = LinkedHashMap<String, Int>()
        for (source in targets.keys) {
            val target = targets.getValue(source)
            val have = (currentCounts[source] ?: 0).coerceAtLeast(0)
            result[source] = (target - have).coerceAtLeast(0)
        }
        return result
    }

    /** Total active unplayed candidates counted toward the quota. */
    fun activeCount(
        currentCounts: Map<String, Int>,
        weights: Map<String, Double>,
    ): Int = weights.entries.sumOf { (source, weight) ->
        if (weight.isFinite() && weight > 0.0) {
            (currentCounts[source] ?: 0).coerceAtLeast(0)
        } else {
            0
        }
    }

    /**
     * True when every active source has at least its quota target. Over-target
     * sources do not mask a source that is below quota. Zero-weight sources are
     * ignored (their target is 0).
     */
    fun isBalanced(
        currentCounts: Map<String, Int>,
        weights: Map<String, Double>,
        total: Int = TOTAL,
    ): Boolean = deficits(currentCounts, weights, total).values.all { it <= 0 }

    /**
     * Refill trigger: any active source below its quota, or total active
     * unplayed below the low-water mark (~90).
     */
    fun needsRefill(
        currentCounts: Map<String, Int>,
        weights: Map<String, Double>,
        total: Int = TOTAL,
    ): Boolean {
        if (!weights.values.any { it.isFinite() && it > 0.0 }) return false
        if (activeCount(currentCounts, weights) < LOW_WATER_MARK) return true
        return !isBalanced(currentCounts, weights, total)
    }

    /**
     * Caps [counts] to the targets and reports how many slots each source can
     * still accept. Used before staging/inserting to prevent overfill.
     */
    fun remainingSlots(
        currentCounts: Map<String, Int>,
        weights: Map<String, Double>,
        total: Int = TOTAL,
    ): Map<String, Int> = deficits(currentCounts, weights, total)
}
