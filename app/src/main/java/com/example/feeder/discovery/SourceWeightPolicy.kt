package com.example.feeder.discovery

/**
 * Phase 3.5b - the user's per-platform discovery weights.
 *
 * Empty means equal (20% each). A weight of 0 removes a platform from
 * discovery; a single 100% platform is strict mode (the feed may then show a
 * loading state rather than mixing in unrequested sources).
 *
 * Pure JVM: stored as doubles in user_settings.json, consumed by the worker.
 */
object SourceWeightPolicy {

    /** The five platforms in a stable display order. */
    val SOURCES: List<String> = listOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK")

    val EQUAL: Map<String, Double> = SOURCES.associateWith { 1.0 / SOURCES.size }

    /** Clamps, drops unknown sources and fills missing ones with 0. */
    fun sanitize(raw: Map<String, Double>): Map<String, Double> {
        if (raw.isEmpty()) return EQUAL
        val cleaned = LinkedHashMap<String, Double>()
        for (source in SOURCES) {
            val value = raw[source] ?: 0.0
            cleaned[source] = if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0
        }
        if (cleaned.values.sum() <= 0.0) return EQUAL
        return cleaned
    }

    /** Normalized shares over the sources that are actually available. */
    fun effective(
        raw: Map<String, Double>,
        available: Set<String>,
    ): Map<String, Double> {
        val allowed = SOURCES.filter { it in available }
        if (allowed.isEmpty()) return EQUAL
        val weights = sanitize(raw)
        val total = allowed.sumOf { weights[it] ?: 0.0 }
        if (total <= 0.0) {
            val share = 1.0 / allowed.size
            return allowed.associateWith { share }
        }
        return allowed.associateWith { (weights[it] ?: 0.0) / total }
    }

    /** Integer weights for [DiscoveryPolicy.allocateSlots] (0..100). */
    fun toIntWeights(raw: Map<String, Double>): Map<String, Int> =
        sanitize(raw).mapValues { (_, value) -> (value * 100).toInt().coerceAtLeast(0) }

    /** The one source the user pinned to 100%, or null. */
    fun strictSource(raw: Map<String, Double>): String? {
        val weights = sanitize(raw)
        val active = weights.filterValues { it > 0.0 }
        return active.entries.singleOrNull()?.takeIf { it.value >= 0.999 }?.key
    }

    /** Sources with a non-zero weight (for cooldown gating). */
    fun activeSources(raw: Map<String, Double>): Set<String> =
        sanitize(raw).filterValues { it > 0.0 }.keys
}
