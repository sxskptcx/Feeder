package com.example.feeder.discovery

/**
 * Phase 3.5b - the user's per-platform discovery weights.
 *
 * Empty means the balanced default [BALANCED]: YouTube 25%, Reddit 25%, X 25%,
 * and the remaining 25% split evenly between Instagram and TikTok (12.5% each).
 * A weight of 0 removes a platform from discovery; a single 100% platform is
 * strict mode (the feed may then show a loading state rather than mixing in
 * unrequested sources).
 *
 * [withMenuPreference] adds a bounded preference boost for the platform whose
 * fetched videos match the user's menu best, so "balanced" never means
 * ignoring that one platform is actually serving the requested topics.
 *
 * Pure JVM: stored as doubles in user_settings.json, consumed by the worker.
 */
object SourceWeightPolicy {

    /** The five platforms in a stable display order. */
    val SOURCES: List<String> = listOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK")

    /** Legacy equal split (kept for explicit tests/tools). */
    val EQUAL: Map<String, Double> = SOURCES.associateWith { 1.0 / SOURCES.size }

    /**
     * Default balanced split: YT/RD/X 25% each, rest split Instagram/TikTok.
     * The core three carry the reliable surfaces; IG/TikTok stay real shares
     * without holding the whole feed hostage.
     */
    val BALANCED: Map<String, Double> = linkedMapOf(
        "YOUTUBE" to 0.25,
        "REDDIT" to 0.25,
        "X" to 0.25,
        "INSTAGRAM" to 0.125,
        "TIKTOK" to 0.125,
    )

    /** Clamps, drops unknown sources and fills missing ones with 0. */
    fun sanitize(raw: Map<String, Double>): Map<String, Double> {
        if (raw.isEmpty()) return BALANCED
        val cleaned = LinkedHashMap<String, Double>()
        for (source in SOURCES) {
            val value = raw[source] ?: 0.0
            cleaned[source] = if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0
        }
        if (cleaned.values.sum() <= 0.0) return BALANCED
        return cleaned
    }

    /**
     * Bounded menu-match preference for served-order / prefetch ordering.
     *
     * Base weights stay balanced, but a source whose fetched candidates match
     * the current menu best gets a smooth boost: effectiveWeight = base *
     * (1 + maxBoost * matchScore). Scores are 0..1 from explicit title/creator
     * menu matching only (never watchtime/engagement). Zero-weight sources
     * stay zero and strict 100% stays strict. Results are normalized to sum 1.
     */
    fun withMenuPreference(
        raw: Map<String, Double>,
        menuMatchScores: Map<String, Double>,
        maxBoost: Double = 0.75,
    ): Map<String, Double> {
        val base = sanitize(raw)
        if (menuMatchScores.isEmpty()) return base
        val boost = if (maxBoost.isFinite()) maxBoost.coerceIn(0.0, 2.0) else 0.75
        val adjusted = LinkedHashMap<String, Double>()
        for (source in SOURCES) {
            val weight = base[source] ?: 0.0
            if (weight <= 0.0) {
                adjusted[source] = 0.0
                continue
            }
            val rawScore = menuMatchScores[source] ?: menuMatchScores[source.lowercase()] ?: 0.0
            val score = if (rawScore.isFinite()) rawScore.coerceIn(0.0, 1.0) else 0.0
            adjusted[source] = weight * (1.0 + boost * score)
        }
        val total = adjusted.values.sum()
        if (total <= 0.0) return base
        return adjusted.mapValues { (_, value) -> value / total }
    }

    /** Normalized shares over the sources that are actually available. */
    fun effective(
        raw: Map<String, Double>,
        available: Set<String>,
    ): Map<String, Double> {
        val allowed = SOURCES.filter { it in available }
        if (allowed.isEmpty()) return BALANCED
        val weights = sanitize(raw)
        val total = allowed.sumOf { weights[it] ?: 0.0 }
        if (total <= 0.0) {
            val share = 1.0 / allowed.size
            return allowed.associateWith { share }
        }
        return allowed.associateWith { (weights[it] ?: 0.0) / total }
    }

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
