package com.example.feeder.discovery

import kotlin.random.Random

/**
 * Pure shuffled-balanced distribution helpers shared by the query mix,
 * per-platform routing and per-menu-item staging.
 *
 * Every helper uses a caller-supplied [Random] so production gets fresh
 * randomness each cycle while unit tests stay deterministic.
 */
internal object MenuBalancePolicy {

    /** Shuffle order of [count] items. */
    fun shuffledOrder(count: Int, random: Random): List<Int> =
        (0 until count).shuffled(random)

    /**
     * Deal [budget] slots over [count] items using shuffled balanced
     * round-robin: every item gets floor(budget / count), and the remainder
     * goes to distinct randomly chosen items. The returned counts differ by at
     * most one.
     */
    fun balancedCounts(count: Int, budget: Int, random: Random): IntArray {
        val out = IntArray(count)
        if (count <= 0 || budget <= 0) return out
        val base = budget / count
        val remainder = budget % count
        for (index in 0 until count) out[index] = base
        if (remainder > 0) {
            val order = shuffledOrder(count, random)
            for (index in 0 until remainder) out[order[index]]++
        }
        return out
    }

    /**
     * Like [balancedCounts], but never assigns more than each item's capacity.
     * Slots a capped item cannot take are redistributed to healthy items in
     * shuffled round-robin order.
     */
    fun balancedCountsCapped(
        count: Int,
        budget: Int,
        caps: IntArray,
        random: Random,
    ): IntArray {
        val out = IntArray(count)
        if (count <= 0 || budget <= 0) return out
        val safeCaps = IntArray(count) { index ->
            caps.getOrElse(index) { 0 }.coerceAtLeast(0)
        }
        val target = minOf(budget, safeCaps.sum())
        if (target <= 0) return out
        val base = target / count
        val remainder = target % count
        for (index in 0 until count) out[index] = minOf(base, safeCaps[index])
        val order = shuffledOrder(count, random)
        for (index in 0 until remainder) {
            val slot = order[index]
            if (out[slot] < safeCaps[slot]) out[slot]++
        }
        var left = target - out.sum()
        var guard = 0
        val maxPasses = count * (target + 1) * 2
        while (left > 0 && guard < maxPasses) {
            var progressed = false
            for (slot in order) {
                if (left > 0 && out[slot] < safeCaps[slot]) {
                    out[slot]++
                    left--
                    progressed = true
                }
            }
            guard++
            if (!progressed) break
        }
        return out
    }

    /**
     * Round-robin interleave buckets following [order] so no item's queries
     * are clustered ahead of another item's. Keeps each bucket's internal order.
     */
    fun <T> interleave(
        groups: Map<String, List<T>>,
        order: List<String>,
        limit: Int = Int.MAX_VALUE,
    ): List<T> {
        if (limit <= 0 || groups.isEmpty()) return emptyList()
        val queues = order.mapNotNull { key ->
            groups[key]?.takeIf { it.isNotEmpty() }?.toMutableList()
        }.toMutableList()
        if (queues.isEmpty()) return emptyList()
        val out = ArrayList<T>(minOf(limit, 256))
        while (out.size < limit) {
            var progressed = false
            for (queue in queues) {
                if (out.size >= limit) break
                if (queue.isNotEmpty()) {
                    out += queue.removeAt(0)
                    progressed = true
                }
            }
            if (!progressed) break
        }
        return out
    }

    fun normalizedKey(label: String): String = label.trim().lowercase()
}
