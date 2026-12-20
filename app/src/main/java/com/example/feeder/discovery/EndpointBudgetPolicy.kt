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
    const val COOLDOWN_SLOW: Long = 3L * 60L * 60L * 1000L

    const val MAX_BACKOFF_MS: Long = 60L * 60L * 1000L

    /** Transient throttles (429) back off briefly, never for hours. */
    const val TRANSIENT_MAX_BACKOFF_MS: Long = 2L * 60L * 1000L
    const val MAX_FAILURES: Int = 6

    /**
     * Repeated low-yield (empty) results step up to this short pacing cap so a
     * dead surface is skipped for a cooldown without ever being disabled.
     */
    const val LOW_YIELD_COOLDOWN_CAP_MS: Long = 5L * 60L * 1000L

    /** Distinguishes why an endpoint answered so empty yield is not a failure. */
    enum class Outcome {
        SUCCESS,
        EMPTY,
        THROTTLE,
        NETWORK_ERROR,
        PARSE_ERROR,
    }

    // X is query-only: these are its search surfaces plus the FxTwitter
    // resolver (health-recorded separately, never used as a search surface).
    const val X_GOOGLE_NEWS = "google-news"
    const val X_BING_NEWS = "bing-news"
    const val X_BRAVE_SEARCH = "brave-search"
    const val X_DDG_SEARCH = "ddg-search"
    const val X_RESOLVER = "fxtwitter"
    const val TIKTOK_BING_VIDEOS = "bing-videos"
    val X_SEARCH_ENDPOINTS: List<String> = listOf(
        // Bing News is the reliable literal-URL surface (first choice on a
        // fresh install); Google News is the batched fallback because its
        // article fetches are heavier and rate-limited sooner.
        X_BING_NEWS,
        X_GOOGLE_NEWS,
        X_BRAVE_SEARCH,
        X_DDG_SEARCH,
    )

    data class Endpoint(
        val id: String,
        val source: String,
        val cooldownMs: Long = COOLDOWN_SEARCH,
        val lastUsedAt: Long = 0,
        val consecutiveFailures: Int = 0,
        /** Consecutive well-formed-but-empty runs; success resets this. */
        val consecutiveLowYield: Int = 0,
        val disabled: Boolean = false,
        /**
         * The configured cooldown. A cooldown grown by failures decays back
         * toward this value after successful uses; it is never reset by an
         * unrelated surface answering (Brave video/image returning 200 says
         * nothing about the web-search window).
         */
        val baseCooldownMs: Long = cooldownMs,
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
    fun choose(
        source: String,
        endpoints: List<Endpoint>,
        nowMs: Long,
        ignoreCooldown: Boolean = false,
    ): Decision {
        val usable = endpoints.filter { it.source == source && !it.disabled }
        if (usable.isEmpty()) {
            return Decision(null, -1, "No endpoint for $source")
        }
        if (ignoreCooldown) {
            // Refeed / manual generation swap: bypass cooldowns but still
            // spread load over the least-recently-used endpoint.
            return Decision(usable.minByOrNull { it.lastUsedAt }, 0, "Ready (cooldown bypassed)")
        }
        val ready = usable.filter { nowMs - it.lastUsedAt >= it.cooldownMs }
        if (ready.isNotEmpty()) {
            return Decision(ready.minByOrNull { it.lastUsedAt }, 0, "Ready")
        }
        val soonest = usable.minByOrNull { it.cooldownMs - (nowMs - it.lastUsedAt) }!!
        val wait = (soonest.cooldownMs - (nowMs - soonest.lastUsedAt)).coerceAtLeast(0)
        return Decision(null, wait, "All ${usable.size} endpoints cooling down")
    }

    /**
     * Health update that separates empty/low yield from real failures:
     * - SUCCESS decays backoff and clears failures
     * - EMPTY only marks usage/pacing (no health penalty)
     * - THROTTLE backs off briefly (never disables)
     * - NETWORK_ERROR / PARSE_ERROR back off up to the ceiling, never disable
     */
    fun recordOutcome(
        endpoint: Endpoint,
        outcome: Outcome,
        nowMs: Long,
    ): Endpoint = when (outcome) {
        Outcome.SUCCESS -> record(endpoint, success = true, nowMs = nowMs)
        Outcome.EMPTY -> {
            // Low yield is not a network failure, but repeated empty runs
            // should cool that surface down for a bounded while.
            val lowYield = endpoint.consecutiveLowYield + 1
            val base = endpoint.baseCooldownMs.coerceAtLeast(1_000L)
            val grown = (base shl (lowYield - 1).coerceIn(0, 10))
                .coerceAtMost(LOW_YIELD_COOLDOWN_CAP_MS)
            endpoint.copy(
                lastUsedAt = nowMs.coerceAtLeast(0),
                cooldownMs = maxOf(base, grown),
                consecutiveLowYield = lowYield,
            )
        }
        Outcome.THROTTLE -> record(endpoint, success = false, nowMs = nowMs, transient = true)
        Outcome.NETWORK_ERROR -> record(endpoint, success = false, nowMs = nowMs, transient = false)
        Outcome.PARSE_ERROR -> record(endpoint, success = false, nowMs = nowMs, transient = false)
    }

    /**
     * Records a use. A failure grows the cooldown (exponential, capped); a
     * success clears the failure count and halves a grown cooldown back toward
     * its configured base, so capacity returns only after successful windows.
     *
     * [transient] marks a semantic throttle (HTTP 429 / player error 2005): the
     * surface works, the service is gating. It still backs off, but it can
     * never reach the failure count that disables the endpoint - a throttle
     * must not permanently kill a working surface for the process lifetime.
     */
    fun record(
        endpoint: Endpoint,
        success: Boolean,
        nowMs: Long,
        transient: Boolean = false,
    ): Endpoint {
        val ceiling = if (transient) MAX_FAILURES - 1 else MAX_FAILURES
        val failures = if (success) {
            0
        } else {
            (endpoint.consecutiveFailures + 1).coerceAtMost(ceiling)
        }
        val grown = if (success) {
            maxOf(endpoint.baseCooldownMs.coerceAtLeast(1_000L), endpoint.cooldownMs / 2)
        } else {
            // Scale from the configured base, never from an already-grown
            // cooldown: compounding produced 60s -> 240s -> 32min.
            backoff(endpoint.baseCooldownMs, failures)
        }
        val capped = if (transient) grown.coerceAtMost(TRANSIENT_MAX_BACKOFF_MS) else grown
        return endpoint.copy(
            lastUsedAt = nowMs.coerceAtLeast(0),
            consecutiveFailures = failures,
            consecutiveLowYield = if (success) 0 else endpoint.consecutiveLowYield,
            cooldownMs = capped.coerceAtMost(MAX_BACKOFF_MS),
            // A working surface is never permanently disabled for the process:
            // failures cap the cooldown and success (or manual Refeed) brings
            // the endpoint back. Legacy persisted `disabled` is cleared here.
            disabled = false,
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
            Endpoint("invidious-4", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("invidious-5", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("piped-1", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("piped-2", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("piped-3", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("piped-4", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("piped-5", "YOUTUBE", COOLDOWN_SEARCH),
        ),
        "REDDIT" to listOf(
            Endpoint("arctic-shift", "REDDIT", COOLDOWN_SEARCH),
        ),
        "X" to listOf(
            // Query-driven only: each search engine is its own budget, and
            // FxTwitter validates the tweets they find (resolver budget is
            // tracked separately, not chosen as a search endpoint).
            Endpoint(X_BING_NEWS, "X", COOLDOWN_SEARCH),
            Endpoint(X_GOOGLE_NEWS, "X", COOLDOWN_SEARCH),
            Endpoint(X_BRAVE_SEARCH, "X", COOLDOWN_SEARCH),
            Endpoint(X_DDG_SEARCH, "X", COOLDOWN_SEARCH),
        ),
        "INSTAGRAM" to listOf(
            Endpoint("bing", "INSTAGRAM", COOLDOWN_SEARCH),
            Endpoint("ddg", "INSTAGRAM", COOLDOWN_SEARCH),
            Endpoint("brave", "INSTAGRAM", COOLDOWN_SEARCH),
        ),
        "TIKTOK" to listOf(
            // Creator embed polling (tiktok.com/embed/@handle): up to ten
            // recent videos per creator, zero search-engine requests. Listed
            // first so a populated snowball graph keeps polling creators.
            Endpoint("tiktok-embed-1", "TIKTOK", COOLDOWN_SEARCH),
            Endpoint("tiktok-embed-2", "TIKTOK", COOLDOWN_SEARCH),
            // Historical backfill from the Wayback CDX index: slow on purpose,
            // it is not a freshness source.
            Endpoint("tiktok-wayback", "TIKTOK", COOLDOWN_SLOW),
            Endpoint("tiktok-tag", "TIKTOK", COOLDOWN_SEARCH),
            Endpoint("tiktok-websearch", "TIKTOK", COOLDOWN_SEARCH),
            // Bing video search: its own query-only path (never touches Brave),
            // throttled on its own clock.
            Endpoint(TIKTOK_BING_VIDEOS, "TIKTOK", COOLDOWN_SEARCH),
        ),
    )
}
