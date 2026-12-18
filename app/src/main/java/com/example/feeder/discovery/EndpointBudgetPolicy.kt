package com.example.feeder.discovery

import kotlin.math.min

/**
 * Phase 3.5j - per-ENDPOINT budgets instead of one cooldown per platform.
 *
 * The old system had a single "YouTube: 5 min" clock, so adding Invidious
 * instances or a yt-dlp fallback never increased throughput. Each endpoint now
 * has its own cooldown, health and exponential backoff; a platform is pollable
 * while ANY of its endpoints is ready. More good endpoints = more capacity,
 * without hammering any single service (the thing that gets an IP banned).
 *
 * Pure JVM and deterministic.
 */
object EndpointBudgetPolicy {

    /** Base cooldowns per endpoint kind (milliseconds). */
    const val COOLDOWN_SEARCH: Long = 30_000L
    const val COOLDOWN_ACCOUNT: Long = 15L * 60L * 1000L
    const val COOLDOWN_CREATOR: Long = 60L * 60L * 1000L
    const val COOLDOWN_SLOW: Long = 3L * 60L * 60L * 1000L

    const val MAX_BACKOFF_MS: Long = 60L * 60L * 1000L
    const val MAX_FAILURES: Int = 6

    data class Endpoint(
        val id: String,
        val source: String,
        val cooldownMs: Long = COOLDOWN_SEARCH,
        val lastUsedAt: Long = 0,
        val consecutiveFailures: Int = 0,
        val disabled: Boolean = false,
    ) {
        val isReady: Boolean get() = !disabled
    }

    data class Decision(
        /** The endpoint to use, or null when the platform must wait. */
        val endpoint: Endpoint?,
        /** Milliseconds until the soonest endpoint is ready (0 when ready). */
        val waitMs: Long,
        val reason: String,
    )

    /** The least-recently-used ready endpoint, or the soonest wait. */
    fun choose(source: String, endpoints: List<Endpoint>, nowMs: Long): Decision {
        val usable = endpoints.filter { it.source == source && !it.disabled }
        if (usable.isEmpty()) {
            return Decision(null, -1, "No endpoint for $source")
        }
        val ready = usable.filter { nowMs - it.lastUsedAt >= it.cooldownMs }
        if (ready.isNotEmpty()) {
            return Decision(ready.minByOrNull { it.lastUsedAt }, 0, "Ready")
        }
        val soonest = usable.minByOrNull { it.cooldownMs - (nowMs - it.lastUsedAt) }!!
        val wait = (soonest.cooldownMs - (nowMs - soonest.lastUsedAt)).coerceAtLeast(0)
        return Decision(null, wait, "All ${usable.size} endpoints cooling down")
    }

    /** Records a use; failures grow the cooldown (exponential, capped). */
    fun record(
        endpoint: Endpoint,
        success: Boolean,
        nowMs: Long,
    ): Endpoint {
        val failures = if (success) 0 else (endpoint.consecutiveFailures + 1).coerceAtMost(MAX_FAILURES)
        return endpoint.copy(
            lastUsedAt = nowMs.coerceAtLeast(0),
            consecutiveFailures = failures,
            cooldownMs = if (success) {
                endpoint.cooldownMs
            } else {
                backoff(endpoint.cooldownMs, failures)
            },
            disabled = failures >= MAX_FAILURES,
        )
    }

    /** base * 2^failures, capped and overflow-safe; a failure never shortens it. */
    fun backoff(baseMs: Long, failures: Int): Long {
        val base = baseMs.coerceIn(1_000L, MAX_BACKOFF_MS)
        if (failures <= 0) return base
        var value = base
        repeat(failures.coerceAtMost(16)) {
            value = if (value > MAX_BACKOFF_MS / 2) MAX_BACKOFF_MS else value * 2
        }
        return value.coerceAtMost(MAX_BACKOFF_MS)
    }

    /** Aggregate capacity: how many endpoints of one source are ready now. */
    fun readyCount(source: String, endpoints: List<Endpoint>, nowMs: Long): Int =
        endpoints.count {
            it.source == source && !it.disabled && nowMs - it.lastUsedAt >= it.cooldownMs
        }

    /**
     * The endpoint pools the app knows about. More entries here is the only
     * honest way to raise throughput; each one is throttled on its own.
     */
    val DEFAULT_POOLS: Map<String, List<Endpoint>> = mapOf(
        "YOUTUBE" to listOf(
            Endpoint("invidious-1", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("invidious-2", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("invidious-3", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("ytdlp-search", "YOUTUBE", COOLDOWN_SLOW),
        ),
        "REDDIT" to listOf(
            Endpoint("arctic-shift", "REDDIT", COOLDOWN_SEARCH),
            Endpoint("rxddit", "REDDIT", COOLDOWN_SEARCH),
        ),
        "X" to listOf(
            Endpoint("syndication-1", "X", COOLDOWN_ACCOUNT),
            Endpoint("syndication-2", "X", COOLDOWN_ACCOUNT),
            Endpoint("fxtwitter", "X", COOLDOWN_SEARCH),
        ),
        "INSTAGRAM" to listOf(
            Endpoint("bing", "INSTAGRAM", COOLDOWN_SEARCH),
            Endpoint("ddg", "INSTAGRAM", COOLDOWN_SEARCH),
            Endpoint("ytdlp-reel", "INSTAGRAM", COOLDOWN_SLOW),
        ),
        "TIKTOK" to listOf(
            Endpoint("tiktok-creator-1", "TIKTOK", COOLDOWN_CREATOR),
            Endpoint("tiktok-creator-2", "TIKTOK", COOLDOWN_CREATOR),
            Endpoint("tiktok-tag", "TIKTOK", COOLDOWN_SEARCH),
            Endpoint("tiktok-websearch", "TIKTOK", COOLDOWN_SEARCH),
        ),
    )
}
