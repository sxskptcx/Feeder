package com.example.feeder.discovery.reddit

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Transport mode of a Reddit subreddit source. */
enum class RedditSourceMode {
    AUTHENTICATED_SHREDDIT,
    EMBED,
    SEARCH_ENGINE,
}

/** Typed outcome of one Reddit source attempt. */
enum class RedditFetchOutcome {
    SUCCESS,
    EMPTY,
    EXPIRED,
    CHALLENGED,
    THROTTLED,
    ERROR,
    UNAVAILABLE,
}

/**
 * Typed result returned by every [RedditSubredditSource]. `EMPTY` is only
 * returned for a verified empty feed; walls/challenges are typed failures so
 * the fallback chain activates immediately.
 */
data class RedditFetchResult(
    val items: List<FeedItem> = emptyList(),
    val mode: RedditSourceMode,
    val afterCursor: String? = null,
    val outcome: RedditFetchOutcome = RedditFetchOutcome.EMPTY,
    val statusCode: Int? = null,
    val errorCode: String? = null,
    val route: String = "",
    val latencyMs: Long = 0L,
    val totalPostsSeen: Int = 0,
    val attempts: List<String> = emptyList(),
    /**
     * True only when the response is affirmative evidence that the global
     * Reddit session is invalid (401/login redirect/explicit challenge), not a
     * single-subreddit 403 or Shreddit markup/shell change.
     */
    val authFailure: Boolean = false,
) {
    val hasItems: Boolean get() = items.isNotEmpty()
}

/** Pluggable Reddit discovery transport. */
interface RedditSubredditSource {
    val mode: RedditSourceMode
    fun isAvailable(): Boolean

    suspend fun browse(
        subreddit: String,
        sort: String,
        limit: Int,
        afterCursor: String? = null,
    ): RedditFetchResult

    suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String? = null,
    ): RedditFetchResult

    /**
     * Extended search carrying post ids already seen/played by the caller.
     * Sources that resolve canonical post pages use it to skip already-seen
     * results before spending a request; simpler sources ignore it.
     */
    suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
        excludedPostIds: Set<String>,
    ): RedditFetchResult = search(subreddit, query, sort, timeWindow, limit, afterCursor)
}

/** Session-health callbacks invoked by the chain when Shreddit responds. */
data class RedditSessionCallbacks(
    val onHealthy: suspend () -> Unit = {},
    val onFailure: suspend (RedditFetchOutcome, String?) -> Unit = { _, _ -> },
    val onThrottle: suspend (String?) -> Unit = {},
)

/**
 * Ordered provider chain:
 *  - browse: Shreddit (when connected) -> Embed
 *  - search: disabled (Reddit post search removed); always UNAVAILABLE
 *
 * Logged-out sessions skip Shreddit entirely.
 */
class RedditSourceChain(
    private val shreddit: RedditSubredditSource? = null,
    private val embed: RedditSubredditSource? = null,
    private val searchEngine: RedditSubredditSource? = null,
    private val callbacks: RedditSessionCallbacks = RedditSessionCallbacks(),
    private val logger: (String) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val timeoutMs: Long = 12_000L,
    /** Concrete reason logged when Shreddit was intentionally skipped. */
    private val skippedShredditReason: String = "shreddit_unavailable_or_skipped",
) {
    private suspend fun <T> bounded(deadlineAtMs: Long?, block: suspend () -> T): T? {
        val remaining = if (deadlineAtMs == null) timeoutMs else {
            minOf(timeoutMs, deadlineAtMs - clockMs())
        }
        if (remaining <= 150L) return null
        return withTimeoutOrNull(remaining) { block() }
    }

    private suspend fun runSource(
        source: RedditSubredditSource,
        deadlineAtMs: Long?,
        attempts: MutableList<String>,
        call: suspend (RedditSubredditSource) -> RedditFetchResult,
    ): RedditFetchResult? {
        if (!source.isAvailable()) {
            attempts += "${source.mode}:skip_unavailable"
            logger("mode=${source.mode.name} skipped=unavailable")
            return null
        }
        attempts += "${source.mode}:try"
        val started = clockMs()
        val result = try {
            bounded(deadlineAtMs) { call(source) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            RedditFetchResult(
                mode = source.mode,
                outcome = RedditFetchOutcome.ERROR,
                errorCode = error.javaClass.simpleName,
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
            )
        }
        val effective = result ?: RedditFetchResult(
            mode = source.mode,
            outcome = RedditFetchOutcome.ERROR,
            errorCode = "TIMEOUT",
            latencyMs = (clockMs() - started).coerceAtLeast(0L),
        )
        val withLatency = if (effective.latencyMs > 0L) effective else {
            effective.copy(latencyMs = (clockMs() - started).coerceAtLeast(0L))
        }
        attempts += "${source.mode}:${withLatency.outcome.name}" +
            (withLatency.errorCode?.takeIf { it.isNotBlank() }?.let { "($it)" } ?: "")
        val sourceLabel = if (source.mode == RedditSourceMode.AUTHENTICATED_SHREDDIT) {
            "shreddit_auth"
        } else {
            "embed_fallback"
        }
        logger(
            "activeSource=$sourceLabel mode=${source.mode.name} outcome=${withLatency.outcome.name} " +
                "status=${withLatency.statusCode ?: "-"} error=${withLatency.errorCode ?: "-"} " +
                "authFailure=${withLatency.authFailure} " +
                "route=${withLatency.route.ifBlank { "-" }} posts=${withLatency.totalPostsSeen} " +
                "items=${withLatency.items.size} latencyMs=${withLatency.latencyMs}",
        )
        if (source.mode == RedditSourceMode.AUTHENTICATED_SHREDDIT) {
            when (withLatency.outcome) {
                RedditFetchOutcome.SUCCESS, RedditFetchOutcome.EMPTY -> {
                    runCatching { callbacks.onHealthy() }
                }
                RedditFetchOutcome.EXPIRED, RedditFetchOutcome.CHALLENGED -> {
                    // Only explicit auth evidence is reported. A single
                    // subreddit 403, 429, redirect/empty app shell, or markup
                    // change must not poison the global session; the store
                    // additionally requires consecutive signals before
                    // flipping CONNECTED to CHALLENGED/EXPIRED.
                    if (withLatency.authFailure) {
                        runCatching { callbacks.onFailure(withLatency.outcome, withLatency.errorCode) }
                    }
                }
                RedditFetchOutcome.THROTTLED -> {
                    runCatching { callbacks.onThrottle(withLatency.errorCode) }
                }
                else -> Unit
            }
        }
        return withLatency
    }


    suspend fun browse(
        subreddit: String,
        sort: String = "hot",
        limit: Int = 25,
        afterCursor: String? = null,
        deadlineAtMs: Long? = null,
        cutoffEpochMs: Long = 0L,
    ): RedditFetchResult {
        val attempts = ArrayList<String>()
        val chain = buildList {
            shreddit?.let { add(it) }
            embed?.let { add(it) }
        }
        return runChain(
            chain = chain,
            attempts = attempts,
            deadlineAtMs = deadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
            call = { source -> source.browse(subreddit, sort, limit, afterCursor) },
        )
    }

    /**
     * Reddit post search is removed for now (both Shreddit search and external
     * web-post-search fallbacks). Always returns UNAVAILABLE with zero network.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun search(
        subreddit: String,
        query: String,
        sort: String = "relevance",
        timeWindow: String = "year",
        limit: Int = 25,
        afterCursor: String? = null,
        deadlineAtMs: Long? = null,
        cutoffEpochMs: Long = 0L,
        excludedPostIds: Set<String> = emptySet(),
    ): RedditFetchResult = RedditFetchResult(
        mode = RedditSourceMode.EMBED,
        outcome = RedditFetchOutcome.UNAVAILABLE,
        errorCode = "POST_SEARCH_REMOVED",
        route = "post_search_removed",
    )

    private suspend fun runChain(
        chain: List<RedditSubredditSource>,
        attempts: MutableList<String>,
        deadlineAtMs: Long?,
        cutoffEpochMs: Long,
        call: suspend (RedditSubredditSource) -> RedditFetchResult,
    ): RedditFetchResult {
        if (chain.isEmpty()) {
            return RedditFetchResult(
                mode = RedditSourceMode.EMBED,
                outcome = RedditFetchOutcome.UNAVAILABLE,
                errorCode = "NO_SOURCES",
                attempts = attempts.toList(),
            )
        }
        var last: RedditFetchResult? = null
        var bestFailure: RedditFetchResult? = null
        var fallbackReason: String? = null
        if (chain.none { it.mode == RedditSourceMode.AUTHENTICATED_SHREDDIT && it.isAvailable() }) {
            fallbackReason = if (chain.any { it.mode == RedditSourceMode.AUTHENTICATED_SHREDDIT }) {
                "shreddit_unavailable_or_cooldown"
            } else {
                skippedShredditReason
            }
        }
        for (source in chain) {
            if (deadlineAtMs != null && clockMs() >= deadlineAtMs - 150L) {
                attempts += "${source.mode}:skip_deadline"
                if (fallbackReason == null) fallbackReason = "deadline"
                break
            }
            val result = runSource(source, deadlineAtMs, attempts, call) ?: continue
            last = result
            if (result.hasItems && result.outcome != RedditFetchOutcome.THROTTLED) {
                val selected = result.copy(mode = source.mode, attempts = attempts.toList())
                if (source.mode != RedditSourceMode.AUTHENTICATED_SHREDDIT) {
                    val reason = fallbackReason ?: "shreddit_returned_no_items"
                    logger(
                        "activeSource=embed_fallback mode=${source.mode.name} " +
                            "fallbackReason=$reason items=${result.items.size}",
                    )
                } else {
                    logger("activeSource=shreddit_auth mode=${source.mode.name} items=${result.items.size}")
                }
                return selected
            }
            if (source.mode == RedditSourceMode.AUTHENTICATED_SHREDDIT) {
                fallbackReason = "shreddit_${result.outcome.name.lowercase()}_" +
                    (result.errorCode?.takeIf { it.isNotBlank() } ?: "no_error_code")
            } else if (fallbackReason == null) {
                fallbackReason = "shreddit_not_attempted"
            }
            if (result.outcome != RedditFetchOutcome.EMPTY &&
                result.outcome != RedditFetchOutcome.UNAVAILABLE
            ) {
                bestFailure = result
            }
        }
        val chosen = bestFailure ?: last ?: RedditFetchResult(
            mode = RedditSourceMode.EMBED,
            outcome = RedditFetchOutcome.UNAVAILABLE,
            errorCode = "NO_ATTEMPT",
        )
        logger(
            "activeSource=embed_fallback mode=${chosen.mode.name} " +
                "fallbackReason=${fallbackReason ?: "no_source_returned_items"} " +
                "outcome=${chosen.outcome.name}",
        )
        return chosen.copy(items = emptyList(), attempts = attempts.toList())
    }
}
