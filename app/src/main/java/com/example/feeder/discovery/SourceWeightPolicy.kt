package com.example.feeder.discovery

/**
 * Per-platform DISCOVERY SOURCE TOGGLES (not sliders).
 *
 * The 1.0.0 per-platform slider shares were retired: discovery now uses the
 * fixed 100-slot quota table in [SourceFetchPlanPolicy.FIXED_QUOTAS]
 * (YouTube 31 / Reddit 30 / X 13 / Instagram 13 / TikTok 13). A source is
 * either enabled (1.0) or muted (0.0). Legacy fractional prefs saved by 1.0.0
 * are interpreted safely: any finite value > 0 means enabled, <= 0 means
 * muted, and missing/empty/all-zero falls back to all five enabled.
 *
 * [withMenuPreference] adds a bounded preference boost for served-order /
 * routing weights only; it never changes the fixed quota table.
 *
 * Pure JVM: stored as doubles in user_settings.json, consumed by the worker.
 */
object SourceWeightPolicy {

    /** The five platforms in a stable display order. */
    val SOURCES: List<String> = listOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK")

    /** Legacy equal split (kept for explicit tools/tests). */
    val EQUAL: Map<String, Double> = SOURCES.associateWith { 1.0 / SOURCES.size }

    /** Default: every source enabled. Quotas come from FIXED_QUOTAS. */
    val BALANCED: Map<String, Double> = SOURCES.associateWith { 1.0 }

    /** Clamps/drops unknown sources and normalizes to enabled(1)/muted(0). */
    fun sanitize(raw: Map<String, Double>): Map<String, Double> {
        if (raw.isEmpty()) return BALANCED
        val cleaned = LinkedHashMap<String, Double>()
        for (source in SOURCES) {
            val value = raw[source] ?: 0.0
            cleaned[source] = if (value.isFinite() && value > 0.0) 1.0 else 0.0
        }
        if (cleaned.values.sum() <= 0.0) return BALANCED
        return cleaned
    }

    /**
     * Bounded menu-match preference for served-order / routing weighting.
     * Disabled sources stay 0; results are normalized to sum 1.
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

    /** The one source the user pinned to enabled, or null. */
    fun strictSource(raw: Map<String, Double>): String? {
        val weights = sanitize(raw)
        val active = weights.filterValues { it > 0.0 }
        return active.entries.singleOrNull()?.takeIf { it.value >= 0.999 }?.key
    }

    /** Sources with a non-zero weight (for cooldown gating). */
    fun activeSources(raw: Map<String, Double>): Set<String> =
        sanitize(raw).filterValues { it > 0.0 }.keys
}
