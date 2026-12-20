package com.example.feeder.preference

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
        val active = sanitized.filterValues { it > 0.0 }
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

    private const val TIE_EPSILON = 1e-12
}
