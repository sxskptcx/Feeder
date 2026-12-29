package com.example.feeder.discovery

/**
 * Per-endpoint cooldown, health, and exponential backoff budgets.
 *
 * This is the SINGLE source of truth for active discovery endpoints across
 * all five query-only platforms (live-verified on a connected test device).
 * Pure JVM and deterministic.
 */
object EndpointBudgetPolicy {

    const val COOLDOWN_SEARCH: Long = 30_000L
    const val COOLDOWN_ACCOUNT: Long = 15L * 60L * 1000L
    const val COOLDOWN_SLOW: Long = 3L * 60L * 60L * 1000L

    const val MAX_BACKOFF_MS: Long = 30L * 60L * 1000L
    const val TRANSIENT_MAX_BACKOFF_MS: Long = 2L * 60L * 1000L
    const val MAX_FAILURES: Int = 6
    const val LOW_YIELD_COOLDOWN_CAP_MS: Long = 3L * 60L * 1000L

    enum class Outcome {
        SUCCESS,
        EMPTY,
        THROTTLE,
        NETWORK_ERROR,
        HTTP_ERROR,
        PARSE_ERROR,
    }

    /**
     * Outcome for a thrown request error: HTTP status failures map to
     * HTTP_ERROR (logged with the exact status, e.g. HTTP_500); NETWORK_ERROR
     * is reserved strictly for transport/DNS/timeout exceptions.
     */
    fun classifyError(error: Throwable): Outcome = when {
        error.isHttpThrottle() -> Outcome.THROTTLE
        error is HttpStatusException -> Outcome.HTTP_ERROR
        error is kotlinx.serialization.SerializationException -> Outcome.PARSE_ERROR
        error.isHttpTimeout() || error is java.io.IOException -> Outcome.NETWORK_ERROR
        else -> Outcome.PARSE_ERROR
    }

    /** Human log label: HTTP_<code> for status failures, else enum name. */
    fun outcomeLabel(error: Throwable?): String {
        val status = (error as? HttpStatusException)?.status
        if (status != null) return "HTTP_$status"
        val outcome = error?.let { classifyError(it) } ?: return "-"
        return outcome.name
    }

    // YouTube endpoints (InnerTube primary, Piped/Invidious backups)
    const val YT_INNERTUBE = "innertube"

    // Reddit endpoints: bundled subreddit index + Arctic Shift is primary.
    const val REDDIT_ARCTIC_SHIFT = "arctic-shift"
    /** Official keyless subreddit/post embed fallback while Arctic Shift is down. */
    const val REDDIT_EMBED = "reddit-embed"
    const val REDDIT_PULLPUSH = "pullpush"
    const val REDDIT_YAHOO_VIDEO = "yahoo-reddit"

    // X query-only endpoints + separate resolver health key
    const val X_BING_NEWS = "bing-news"
    const val X_YAHOO_VIDEO = "yahoo-x"
    const val X_RESOLVER = "fxtwitter"
    val X_SEARCH_ENDPOINTS: List<String> = listOf(
        X_BING_NEWS,
        X_YAHOO_VIDEO,
    )

    // Instagram query-only endpoints
    const val IG_YAHOO_VIDEO = "yahoo-instagram"
    const val IG_BING_VIDEOS = "bing-instagram"

    // TikTok query-only endpoints
    const val TIKTOK_TAG = "tiktok-tag"
    const val TIKTOK_YAHOO_VIDEO = "yahoo-tiktok"

    data class Endpoint(
        val id: String,
        val source: String,
        val cooldownMs: Long = COOLDOWN_SEARCH,
        val lastUsedAt: Long = 0,
        val consecutiveFailures: Int = 0,
        val consecutiveLowYield: Int = 0,
        val disabled: Boolean = false,
        val baseCooldownMs: Long = cooldownMs,
    ) {
        val isReady: Boolean get() = !disabled
    }

    data class Decision(
        val endpoint: Endpoint?,
        val waitMs: Long,
        val reason: String,
    )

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

    fun recordOutcome(
        endpoint: Endpoint,
        outcome: Outcome,
        nowMs: Long,
    ): Endpoint = when (outcome) {
        // A successful request — even a partial/low-yield one — must NOT put a
        // search cooldown on the surface. Partial-deficit top-ups (e.g. X
        // reaching 8/13 and needing another round for 5 more) are gated by
        // fetch budgets/request caps, not by a 30s search cooldown.
        Outcome.SUCCESS -> endpoint.copy(
            lastUsedAt = nowMs.coerceAtLeast(0),
            cooldownMs = 0L,
            consecutiveFailures = 0,
            consecutiveLowYield = 0,
            disabled = false,
        )
        // Search returned fewer hits than target / nothing in this pass:
        // track low yield for reporting, but keep the endpoint immediately
        // eligible for a top-up with a fresh query slice.
        Outcome.EMPTY -> {
            val lowYield = endpoint.consecutiveLowYield + 1
            endpoint.copy(
                lastUsedAt = nowMs.coerceAtLeast(0),
                cooldownMs = 0L,
                consecutiveFailures = 0,
                consecutiveLowYield = lowYield,
                disabled = false,
            )
        }
        // Only real transport failures (HTTP 429 throttle or server/network
        // outage) start a cooldown/backoff.
        Outcome.THROTTLE -> record(endpoint, success = false, nowMs = nowMs, transient = true)
        Outcome.NETWORK_ERROR -> record(endpoint, success = false, nowMs = nowMs, transient = false)
        Outcome.HTTP_ERROR -> record(endpoint, success = false, nowMs = nowMs, transient = false)
        Outcome.PARSE_ERROR -> record(endpoint, success = false, nowMs = nowMs, transient = false)
    }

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
            backoff(endpoint.baseCooldownMs, failures)
        }
        val capped = if (transient) grown.coerceAtMost(TRANSIENT_MAX_BACKOFF_MS) else grown
        return endpoint.copy(
            lastUsedAt = nowMs.coerceAtLeast(0),
            consecutiveFailures = failures,
            consecutiveLowYield = if (success) 0 else endpoint.consecutiveLowYield,
            cooldownMs = capped.coerceAtMost(MAX_BACKOFF_MS),
            disabled = false,
        )
    }

    fun backoff(baseMs: Long, failures: Int): Long {
        val base = baseMs.coerceIn(1_000L, MAX_BACKOFF_MS)
        if (failures <= 0) return base
        var value = base
        repeat(failures.coerceAtMost(16)) {
            value = if (value > MAX_BACKOFF_MS / 2) MAX_BACKOFF_MS else value * 2
        }
        return value.coerceAtMost(MAX_BACKOFF_MS)
    }

    fun readyCount(source: String, endpoints: List<Endpoint>, nowMs: Long): Int =
        endpoints.count {
            it.source == source && !it.disabled && nowMs - it.lastUsedAt >= it.cooldownMs
        }

    val DEFAULT_POOLS: Map<String, List<Endpoint>> = mapOf(
        "YOUTUBE" to listOf(
            Endpoint(YT_INNERTUBE, "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("piped-1", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("piped-2", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("invidious-1", "YOUTUBE", COOLDOWN_SEARCH),
            Endpoint("invidious-2", "YOUTUBE", COOLDOWN_SEARCH),
        ),
        "REDDIT" to listOf(
            Endpoint(REDDIT_ARCTIC_SHIFT, "REDDIT", COOLDOWN_SEARCH),
            Endpoint(REDDIT_EMBED, "REDDIT", COOLDOWN_SEARCH),
            Endpoint(REDDIT_YAHOO_VIDEO, "REDDIT", COOLDOWN_SEARCH),
            Endpoint(REDDIT_PULLPUSH, "REDDIT", COOLDOWN_SEARCH),
        ),
        "X" to listOf(
            Endpoint(X_BING_NEWS, "X", COOLDOWN_SEARCH),
            Endpoint(X_YAHOO_VIDEO, "X", COOLDOWN_SEARCH),
        ),
        "INSTAGRAM" to listOf(
            Endpoint(IG_YAHOO_VIDEO, "INSTAGRAM", COOLDOWN_SEARCH),
            Endpoint(IG_BING_VIDEOS, "INSTAGRAM", COOLDOWN_SEARCH),
        ),
        "TIKTOK" to listOf(
            Endpoint(TIKTOK_TAG, "TIKTOK", COOLDOWN_SEARCH),
            Endpoint(TIKTOK_YAHOO_VIDEO, "TIKTOK", COOLDOWN_SEARCH),
        ),
    )
}
