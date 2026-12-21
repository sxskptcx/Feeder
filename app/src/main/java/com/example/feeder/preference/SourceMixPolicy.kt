package com.example.feeder.preference

import com.example.feeder.discovery.PoolQuotaPolicy
import com.example.feeder.discovery.SourceFetchPlanPolicy
import com.example.feeder.discovery.SourceWeightPolicy

/**
 * Slice 8 - weighted cross-source served-order mixing.
 *
 * Source weights already drive discovery slot allocation; this policy makes the
 * served feed order honor them too. Items keep their per-source curated order
 * (score / format pacing) and are interleaved with smooth weighted round-robin:
 *
 *  - equal weights produce a balanced round-robin (~equal shares over 20 pages);
 *  - weighted sources get proportional shares, redistributing when a source
 *    runs out of candidates;
 *  - strict single-source (100%) returns only that source;
 *  - zero-weight / disabled sources are never served.
 *
 * Pure JVM, deterministic, no hidden engagement inputs.
 */
object SourceMixPolicy {

    fun <T> mix(
        items: List<T>,
        weights: Map<String, Double>,
        sourceOf: (T) -> String,
    ): List<T> {
        if (items.size <= 1) return items
        val sanitized = SourceWeightPolicy.sanitize(weights)
        val active = blendWeights(weights)
        if (active.isEmpty()) return items

        val strict = SourceWeightPolicy.strictSource(sanitized)
        if (strict != null || active.size == 1) {
            val only = strict ?: active.keys.single()
            return items.filter { sourceOf(it).uppercase() == only }
        }

        val queues = LinkedHashMap<String, ArrayDeque<T>>()
        for (item in items) {
            val source = sourceOf(item).uppercase()
            if ((active[source] ?: 0.0) <= 0.0) continue
            queues.getOrPut(source) { ArrayDeque() }.addLast(item)
        }
        if (queues.isEmpty()) return emptyList()
        if (queues.size == 1) return queues.values.first().toList()

        val sources = active.keys.filter { queues.containsKey(it) }
        val current = sources.associateWith { 0.0 }.toMutableMap()
        val remainingWeight = sources.associateWith { active.getValue(it) }.toMutableMap()
        val result = ArrayList<T>(queues.values.sumOf { it.size })

        while (true) {
            val totalWeight = sources.sumOf { remainingWeight.getValue(it) }
            if (totalWeight <= 0.0) break
            var chosen: String? = null
            var best = Double.NEGATIVE_INFINITY
            for (source in sources) {
                val weight = remainingWeight.getValue(source)
                if (weight <= 0.0) continue
                val next = current.getValue(source) + weight
                current[source] = next
                if (next > best + TIE_EPSILON) {
                    best = next
                    chosen = source
                }
            }
            val pick = chosen ?: break
            current[pick] = current.getValue(pick) - totalWeight
            val queue = queues.getValue(pick)
            result += queue.removeFirst()
            if (queue.isEmpty()) {
                // Exhausted sources leave the schedule; the rest renormalize.
                remainingWeight[pick] = 0.0
            }
        }
        // Defensive: every item was above; this is only reachable on empty queues.
        for (source in sources) {
            val queue = queues.getValue(source)
            while (queue.isNotEmpty()) result += queue.removeFirst()
        }
        return result
    }

    /**
     * Picks the next [count] items for one resolver batch while carrying a
     * persistent weighted schedule across batches.
     *
     * The old resolver called [mix] from scratch for every 3-item batch and
     * always took the prefix — with five active platforms the first three
     * slots were always the same three sources, so low-weight Instagram and
     * TikTok queues never got picked until those three drained. This keeps
     * [scheduledCounts] per source (incremented for every picked item,
     * including attempts that later quarantine) and chooses the source with
     * the largest weighted deficit so every active platform gets its fair turn
     * immediately. Per-source curated order is preserved.
     */
    fun <T> pickBatch(
        items: List<T>,
        weights: Map<String, Double>,
        sourceOf: (T) -> String,
        scheduledCounts: Map<String, Int>,
        count: Int,
    ): List<T> {
        if (items.isEmpty() || count <= 0) return emptyList()
        val sanitized = SourceWeightPolicy.sanitize(weights)
        val active = blendWeights(weights)
        if (active.isEmpty()) return emptyList()
        val queues = LinkedHashMap<String, ArrayDeque<T>>()
        for (item in items) {
            val source = sourceOf(item).uppercase()
            if ((active[source] ?: 0.0) <= 0.0) continue
            queues.getOrPut(source) { ArrayDeque() }.addLast(item)
        }
        if (queues.isEmpty()) return emptyList()

        val strict = SourceWeightPolicy.strictSource(sanitized)
        if (strict != null || active.size == 1) {
            val only = strict ?: active.keys.single()
            val queue = queues[only] ?: return emptyList()
            return queue.take(count)
        }

        val counts = queues.keys.associateWith { source ->
            (scheduledCounts[source] ?: scheduledCounts[source.lowercase()] ?: 0)
                .coerceAtLeast(0)
        }.toMutableMap()
        val available = queues.keys.toMutableList()
        val result = ArrayList<T>(count)
        while (result.size < count && available.isNotEmpty()) {
            val totalWeight = available.sumOf { active.getValue(it) }
            if (totalWeight <= 0.0) break
            val totalCount = available.sumOf { counts.getValue(it) }
            var bestSource: String? = null
            var bestScore = Double.NEGATIVE_INFINITY
            for (source in available) {
                val share = active.getValue(source) / totalWeight
                val score = share * (totalCount + 1) - counts.getValue(source)
                if (score > bestScore + TIE_EPSILON) {
                    bestScore = score
                    bestSource = source
                }
            }
            val pick = bestSource ?: break
            val queue = queues.getValue(pick)
            result += queue.removeFirst()
            counts[pick] = counts.getValue(pick) + 1
            if (queue.isEmpty()) available.remove(pick)
        }
        return result
    }

    /**
     * Served-order mix weights:
     *  - binary on/off toggles (the default) follow the fixed 100-slot quota
     *    table (YouTube 31 / Reddit 30 / X 13 / Instagram 13 / TikTok 13);
     *  - explicit fractional weights (legacy tools or menu-match preference)
     *    are preserved proportionally.
     */
    private fun blendWeights(raw: Map<String, Double>): Map<String, Double> {
        val sanitized = SourceWeightPolicy.sanitize(raw)
        val knownPlatforms = raw.keys.all { it in SourceFetchPlanPolicy.FIXED_QUOTAS }
        val hasFraction = raw.values.any { it.isFinite() && it > 0.0 && it < 1.0 } &&
            raw.values.all { it.isFinite() && it >= 0.0 }
        if (knownPlatforms && hasFraction) {
            val clean = raw.mapValues { (_, value) ->
                if (value.isFinite() && value > 0.0) value else 0.0
            }.filterValues { it > 0.0 }
            if (clean.isNotEmpty()) return clean
        }
        val targets = PoolQuotaPolicy.targets(sanitized)
        val positive = targets.filterValues { it > 0 }
        if (positive.isNotEmpty()) return positive.mapValues { it.value.toDouble() }
        return sanitized.filterValues { it > 0.0 }
    }

    private const val TIE_EPSILON = 1e-12
}
