package com.example.feeder.discovery.reddit

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** Response returned by the same-origin WebView fetch executor. */
data class ShredditHttpResponse(
    val status: Int = 0,
    val finalUrl: String = "",
    val body: String = "",
    val retryAfterSec: Long = 0L,
    val errorCode: String? = null,
)

/** Same-origin fetch adapter (Android: pooled offscreen Chromium WebView). */
interface ShredditWebExecutor {
    suspend fun fetch(url: String, accept: String, timeoutMs: Long): ShredditHttpResponse
}

/**
 * Authenticated Shreddit source executing same-origin fetch() inside a pooled
 * offscreen WebView (cookies never copied into OkHttp). Every URL, header and
 * selector lives in [ShredditProtocol].
 */
class ShredditWebViewSource(
    private val executor: ShredditWebExecutor,
    private val sessionConnected: () -> Boolean,
    private val allowNsfw: () -> Boolean = { false },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val jitterMs: LongRange = 250L..600L,
    private val logger: (String) -> Unit = {},
    private val maxSearchCandidates: Int = MAX_SEARCH_CANDIDATES,
) : RedditSubredditSource {

    override val mode: RedditSourceMode = RedditSourceMode.AUTHENTICATED_SHREDDIT

    private val pacingMutex = Mutex()
    /** Max 2 same-origin fetches in flight; request starts stay paced by jitter. */
    private val concurrency = Semaphore(2)

    @Volatile
    private var lastRequestAtMs: Long = 0L

    @Volatile
    private var cooldownUntilMs: Long = 0L

    override fun isAvailable(): Boolean =
        sessionConnected() && clockMs() >= cooldownUntilMs

    override suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult = search(
        subreddit = subreddit,
        query = query,
        sort = sort,
        timeWindow = timeWindow,
        limit = limit,
        afterCursor = afterCursor,
        excludedPostIds = emptySet(),
    )

    override suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
        excludedPostIds: Set<String>,
    ): RedditFetchResult {
        if (!sessionConnected()) {
            return RedditFetchResult(
                mode = mode,
                outcome = RedditFetchOutcome.UNAVAILABLE,
                errorCode = "NOT_CONNECTED",
            )
        }
        if (clockMs() < cooldownUntilMs) {
            return RedditFetchResult(
                mode = mode,
                outcome = RedditFetchOutcome.THROTTLED,
                errorCode = "COOLDOWN",
            )
        }
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || limit <= 0) {
            return RedditFetchResult(mode = mode, outcome = RedditFetchOutcome.EMPTY)
        }
        val routes = ShredditProtocol.searchRoutes(
            subreddit = subreddit,
            query = cleanQuery,
            sort = sort,
            timeWindow = timeWindow,
            limit = limit,
            afterCursor = afterCursor,
        )
        return performSearch(routes, subreddit, limit, excludedPostIds)
    }

    private suspend fun performSearch(
        routes: List<String>,
        subreddit: String,
        limit: Int,
        excludedPostIds: Set<String>,
    ): RedditFetchResult {
        val started = clockMs()
        var lastFailure = RedditFetchResult(
            mode = mode,
            outcome = RedditFetchOutcome.ERROR,
            errorCode = "NO_ROUTE",
        )
        for (route in routes) {
            val elapsed = (clockMs() - started).coerceAtLeast(0L)
            val remaining = SEARCH_BUDGET_MS - elapsed
            if (remaining < 1_200L) break
            val timeoutMs = minOf(PER_REQUEST_TIMEOUT_MS, remaining).coerceAtLeast(1_200L)
            val response = executePaced(route, timeoutMs)
            val routeLatency = (clockMs() - started).coerceAtLeast(0L)
            val errorCode = response.errorCode
            if (!errorCode.isNullOrBlank()) {
                lastFailure = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.ERROR,
                    errorCode = errorCode,
                    route = route,
                    latencyMs = routeLatency,
                )
                break
            }
            val status = response.status
            if (status == 429) {
                val backoff = maxOf(
                    MIN_429_COOLDOWN_MS,
                    (response.retryAfterSec.coerceAtLeast(0L) * 1_000L).coerceAtMost(MAX_429_COOLDOWN_MS),
                )
                cooldownUntilMs = clockMs() + backoff
                logger("mode=${mode.name} route=$route outcome=THROTTLED httpStatus=429 cooldownMs=$backoff")
                return RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.THROTTLED,
                    statusCode = 429,
                    errorCode = "HTTP_429",
                    route = route,
                    latencyMs = routeLatency,
                )
            }
            if (status == 401 || status == 403) {
                val outcome = ShredditProtocol.classifyResponse(status, response.finalUrl, response.body, 0)
                    ?: RedditFetchOutcome.EXPIRED
                return RedditFetchResult(
                    mode = mode,
                    outcome = outcome,
                    statusCode = status,
                    errorCode = "HTTP_$status",
                    route = route,
                    latencyMs = routeLatency,
                )
            }
            if (status in ROUTE_MISMATCH_STATUSES) {
                lastFailure = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.ERROR,
                    statusCode = status,
                    errorCode = "HTTP_$status",
                    route = route,
                    latencyMs = routeLatency,
                )
                continue
            }
            if (status !in 200..299) {
                lastFailure = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.ERROR,
                    statusCode = status,
                    errorCode = "HTTP_$status",
                    route = route,
                    latencyMs = routeLatency,
                )
                continue
            }
            if (!route.contains("/svc/shreddit")) {
                // Live-verified search HTML route: parse search SDUI units,
                // pre-filter obvious non-video / already-seen units, then
                // resolve only the best canonical post pages carrying <shreddit-post>.
                val rawHits = ShredditProtocol.parseSearchPage(
                    html = response.body,
                    subredditHint = subreddit,
                    limit = 20,
                )
                if (rawHits.isEmpty()) {
                    val direct = ShredditProtocol.parsePosts(
                        html = response.body,
                        subredditHint = subreddit,
                        allowNsfw = allowNsfw(),
                        limit = limit,
                    )
                    if (direct.items.isNotEmpty()) {
                        return RedditFetchResult(
                            items = direct.items,
                            mode = mode,
                            afterCursor = direct.afterCursor,
                            outcome = RedditFetchOutcome.SUCCESS,
                            statusCode = status,
                            route = route,
                            latencyMs = routeLatency,
                            totalPostsSeen = direct.totalPostTags,
                        )
                    }
                    val classification = ShredditProtocol.classifyResponse(
                        status = status,
                        finalUrl = response.finalUrl.ifBlank { route },
                        body = response.body,
                        postTagCount = direct.totalPostTags,
                    )
                    if (classification == RedditFetchOutcome.EMPTY) {
                        return RedditFetchResult(
                            mode = mode,
                            outcome = RedditFetchOutcome.EMPTY,
                            statusCode = status,
                            route = route,
                            latencyMs = routeLatency,
                        )
                    }
                    val outcome = classification ?: RedditFetchOutcome.CHALLENGED
                    val code = if (outcome == RedditFetchOutcome.CHALLENGED &&
                        !ShredditProtocol.hasChallengeMarker(response.body) &&
                        !ShredditProtocol.hasLoginMarker(response.body)
                    ) {
                        "APP_SHELL_EMPTY"
                    } else {
                        outcome.name
                    }
                    logger(
                        "mode=${mode.name} route=$route outcome=$outcome httpStatus=$status " +
                            "error=$code finalUrl=${response.finalUrl} searchUnits=0 bodyLen=${response.body.length}",
                    )
                    return RedditFetchResult(
                        mode = mode,
                        outcome = outcome,
                        statusCode = status,
                        errorCode = code,
                        route = route,
                        latencyMs = routeLatency,
                    )
                }
                val excludedLower = excludedPostIds
                    .mapTo(HashSet()) { it.trim().removePrefix("t3_").lowercase() }
                var prefilteredSeen = 0
                var prefilteredNonVideo = 0
                var prefilteredNsfw = 0
                val allowNsfwNow = allowNsfw()
                val filteredHits = rawHits.filter { hit ->
                    when {
                        hit.postId.lowercase() in excludedLower -> {
                            prefilteredSeen++
                            false
                        }
                        hit.nsfw && !allowNsfwNow -> {
                            prefilteredNsfw++
                            false
                        }
                        hit.isNonVideoHint -> {
                            prefilteredNonVideo++
                            false
                        }
                        else -> true
                    }
                }
                val hits = filteredHits.sortedWith(
                    compareByDescending<ShredditProtocol.ShredditSearchHit> { it.isVideoHint }
                        .thenByDescending { it.score },
                )
                if (hits.isEmpty()) {
                    val empty = RedditFetchResult(
                        mode = mode,
                        outcome = RedditFetchOutcome.EMPTY,
                        statusCode = status,
                        errorCode = "NO_VIDEO_POSTS",
                        route = route,
                        latencyMs = (clockMs() - started).coerceAtLeast(0L),
                        totalPostsSeen = rawHits.size,
                    )
                    logger(
                        "mode=${mode.name} route=$route outcome=EMPTY searchUnits=${rawHits.size} " +
                            "prefilteredNonVideo=$prefilteredNonVideo prefilteredSeen=$prefilteredSeen " +
                            "prefilteredNsfw=$prefilteredNsfw candidates=0 canonicalChecked=0 " +
                            "latencyMs=${empty.latencyMs}",
                    )
                    return empty
                }
                val resolved = ArrayList<FeedItem>()
                val seenUrls = HashSet<String>()
                val candidates = hits.take(maxSearchCandidates.coerceAtLeast(1))
                var canonicalChecked = 0
                var canonicalFetched = 0
                var canonicalCached = 0
                var lastCanonicalFailure: RedditFetchResult? = null
                var offset = 0
                while (offset < candidates.size && resolved.size < limit &&
                    clockMs() - started < SEARCH_BUDGET_MS - 1_200L
                ) {
                    val batch = candidates.drop(offset).take(CANONICAL_BATCH_SIZE)
                    offset += batch.size
                    val batchResults = coroutineScope {
                        batch.map { hit ->
                            async { fetchCanonicalCandidate(hit) }
                        }.awaitAll()
                    }
                    for (outcome in batchResults) {
                        canonicalChecked++
                        if (outcome.cached) canonicalCached++ else canonicalFetched++
                        if (outcome.fatal != null) return outcome.fatal
                        if (outcome.failure != null) lastCanonicalFailure = outcome.failure
                        val item = outcome.item ?: continue
                        if (seenUrls.add(item.pageUrl)) resolved += item
                        if (resolved.size >= limit) break
                    }
                }
                if (resolved.isNotEmpty()) {
                    logger(
                        "mode=${mode.name} route=$route outcome=SUCCESS searchUnits=${rawHits.size} " +
                            "prefilteredNonVideo=$prefilteredNonVideo prefilteredSeen=$prefilteredSeen " +
                            "prefilteredNsfw=$prefilteredNsfw candidates=${candidates.size} " +
                            "canonicalChecked=$canonicalChecked canonicalFetched=$canonicalFetched " +
                            "canonicalCached=$canonicalCached videos=${resolved.size} " +
                            "latencyMs=${(clockMs() - started).coerceAtLeast(0L)}",
                    )
                    return RedditFetchResult(
                        items = resolved,
                        mode = mode,
                        outcome = RedditFetchOutcome.SUCCESS,
                        statusCode = status,
                        route = route,
                        latencyMs = (clockMs() - started).coerceAtLeast(0L),
                        totalPostsSeen = rawHits.size,
                    )
                }
                val noVideo = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.EMPTY,
                    statusCode = status,
                    errorCode = lastCanonicalFailure?.errorCode ?: "NO_VIDEO_POSTS",
                    route = route,
                    latencyMs = (clockMs() - started).coerceAtLeast(0L),
                    totalPostsSeen = rawHits.size,
                )
                logger(
                    "mode=${mode.name} route=$route outcome=EMPTY searchUnits=${rawHits.size} " +
                        "prefilteredNonVideo=$prefilteredNonVideo prefilteredSeen=$prefilteredSeen " +
                        "prefilteredNsfw=$prefilteredNsfw candidates=${candidates.size} " +
                        "canonicalChecked=$canonicalChecked canonicalFetched=$canonicalFetched " +
                        "canonicalCached=$canonicalCached error=${noVideo.errorCode} " +
                        "latencyMs=${noVideo.latencyMs}",
                )
                return noVideo
            }
            // Legacy /svc/shreddit search route (live probe: returns full app
            // shell without <shreddit-post> elements). Parse strictly and try
            // the next route on app-shell markup.
            val parsed = ShredditProtocol.parsePosts(
                html = response.body,
                subredditHint = subreddit,
                allowNsfw = allowNsfw(),
                limit = limit,
            )
            if (parsed.totalPostTags == 0 && response.body.contains("<shreddit-app", ignoreCase = true)) {
                lastFailure = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.ERROR,
                    statusCode = status,
                    errorCode = "APP_SHELL_NO_POSTS",
                    route = route,
                    latencyMs = routeLatency,
                )
                continue
            }
            val classification = ShredditProtocol.classifyResponse(
                status,
                response.finalUrl.ifBlank { route },
                response.body,
                parsed.totalPostTags,
            )
            if (classification != null) {
                if (classification == RedditFetchOutcome.EMPTY) {
                    return RedditFetchResult(
                        mode = mode,
                        afterCursor = parsed.afterCursor,
                        outcome = RedditFetchOutcome.EMPTY,
                        statusCode = status,
                        route = route,
                        latencyMs = routeLatency,
                        totalPostsSeen = parsed.totalPostTags,
                    )
                }
                val code = if (classification == RedditFetchOutcome.CHALLENGED &&
                    !ShredditProtocol.hasChallengeMarker(response.body) &&
                    !ShredditProtocol.hasLoginMarker(response.body)
                ) {
                    "APP_SHELL_EMPTY"
                } else {
                    classification.name
                }
                return RedditFetchResult(
                    mode = mode,
                    outcome = classification,
                    statusCode = status,
                    errorCode = code,
                    route = route,
                    latencyMs = routeLatency,
                    totalPostsSeen = parsed.totalPostTags,
                )
            }
            if (parsed.items.isNotEmpty()) {
                return RedditFetchResult(
                    items = parsed.items,
                    mode = mode,
                    afterCursor = parsed.afterCursor,
                    outcome = RedditFetchOutcome.SUCCESS,
                    statusCode = status,
                    route = route,
                    latencyMs = routeLatency,
                    totalPostsSeen = parsed.totalPostTags,
                )
            }
            return RedditFetchResult(
                mode = mode,
                afterCursor = parsed.afterCursor,
                outcome = RedditFetchOutcome.EMPTY,
                statusCode = status,
                errorCode = "NO_VIDEO_POSTS",
                route = route,
                latencyMs = routeLatency,
                totalPostsSeen = parsed.totalPostTags,
            )
        }
        return lastFailure.copy(latencyMs = (clockMs() - started).coerceAtLeast(0L))
    }

    override suspend fun browse(
        subreddit: String,
        sort: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult {
        if (!sessionConnected()) {
            return RedditFetchResult(
                mode = mode,
                outcome = RedditFetchOutcome.UNAVAILABLE,
                errorCode = "NOT_CONNECTED",
            )
        }
        if (clockMs() < cooldownUntilMs) {
            return RedditFetchResult(
                mode = mode,
                outcome = RedditFetchOutcome.THROTTLED,
                errorCode = "COOLDOWN",
            )
        }
        if (limit <= 0) return RedditFetchResult(mode = mode, outcome = RedditFetchOutcome.EMPTY)
        val routes = ShredditProtocol.browseRoutes(
            subreddit = subreddit,
            sort = sort,
            limit = limit,
            afterCursor = afterCursor,
        )
        return perform(routes, subreddit, limit)
    }

    private data class CanonicalOutcome(
        val item: FeedItem? = null,
        val failure: RedditFetchResult? = null,
        val fatal: RedditFetchResult? = null,
        val cached: Boolean = false,
    )

    private data class CanonicalCacheEntry(
        val item: FeedItem?,
        val expiresAtMs: Long,
    )

    private val canonicalCache = ConcurrentHashMap<String, CanonicalCacheEntry>()
    private val canonicalLocks = ConcurrentHashMap<String, Mutex>()

    /** Test/diagnostic helper: canonical post cache size. */
    internal fun canonicalCacheSize(): Int = canonicalCache.size

    private suspend fun fetchCanonicalCandidate(
        hit: ShredditProtocol.ShredditSearchHit,
    ): CanonicalOutcome {
        if (hit.nsfw && !allowNsfw()) return CanonicalOutcome()
        val key = hit.postId.trim().lowercase().ifEmpty { hit.pageUrl }
        canonicalCache[key]?.let { cached ->
            if (clockMs() < cached.expiresAtMs) {
                return CanonicalOutcome(item = cached.item?.copy(), cached = true)
            }
            canonicalCache.remove(key)
        }
        val lock = canonicalLocks.computeIfAbsent(key) { Mutex() }
        return lock.withLock {
            canonicalCache[key]?.let { cached ->
                if (clockMs() < cached.expiresAtMs) {
                    return@withLock CanonicalOutcome(item = cached.item?.copy(), cached = true)
                }
                canonicalCache.remove(key)
            }
            val outcome = fetchCanonicalOnce(hit)
            if (outcome.fatal == null && outcome.failure == null) {
                val now = clockMs()
                if (canonicalCache.size >= MAX_CANONICAL_CACHE_ENTRIES) {
                    canonicalCache.entries.removeIf { now >= it.value.expiresAtMs }
                    if (canonicalCache.size >= MAX_CANONICAL_CACHE_ENTRIES) canonicalCache.clear()
                }
                val ttl = if (outcome.item != null) {
                    CANONICAL_POSITIVE_CACHE_TTL_MS
                } else {
                    CANONICAL_NEGATIVE_CACHE_TTL_MS
                }
                canonicalCache[key] = CanonicalCacheEntry(outcome.item, now + ttl)
            }
            outcome
        }
    }

    private suspend fun fetchCanonicalOnce(
        hit: ShredditProtocol.ShredditSearchHit,
    ): CanonicalOutcome {
        val resp = executePaced(hit.pageUrl, CANONICAL_TIMEOUT_MS)
        val err = resp.errorCode
        if (!err.isNullOrBlank()) {
            return CanonicalOutcome(
                failure = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.ERROR,
                    errorCode = err,
                    route = hit.pageUrl,
                ),
            )
        }
        if (resp.status == 429) {
            val backoff = maxOf(
                MIN_429_COOLDOWN_MS,
                (resp.retryAfterSec.coerceAtLeast(0L) * 1_000L).coerceAtMost(MAX_429_COOLDOWN_MS),
            )
            cooldownUntilMs = clockMs() + backoff
            return CanonicalOutcome(
                fatal = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.THROTTLED,
                    statusCode = 429,
                    errorCode = "HTTP_429",
                    route = hit.pageUrl,
                ),
            )
        }
        if (resp.status == 401 || resp.status == 403) {
            val outcome = ShredditProtocol.classifyResponse(resp.status, resp.finalUrl, resp.body, 0)
                ?: RedditFetchOutcome.EXPIRED
            return CanonicalOutcome(
                fatal = RedditFetchResult(
                    mode = mode,
                    outcome = outcome,
                    statusCode = resp.status,
                    errorCode = "HTTP_${resp.status}",
                    route = hit.pageUrl,
                ),
            )
        }
        if (resp.status !in 200..299) {
            return CanonicalOutcome(
                failure = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.ERROR,
                    statusCode = resp.status,
                    errorCode = "HTTP_${resp.status}",
                    route = hit.pageUrl,
                ),
            )
        }
        val parsed = ShredditProtocol.parsePosts(
            html = resp.body,
            subredditHint = hit.subreddit,
            allowNsfw = allowNsfw(),
            limit = 4,
        )
        val match = parsed.items.firstOrNull {
            it.pageUrl.contains("/comments/${hit.postId}/", ignoreCase = true)
        } ?: parsed.items.firstOrNull() ?: return CanonicalOutcome()
        val enriched = match.copy(
            title = match.title.takeIf { it.isNotBlank() && it != "(Reddit video)" } ?: hit.title,
            creator = match.creator.takeIf { it.isNotBlank() && it != "u/unknown" }
                ?: "u/${hit.author.ifBlank { "unknown" }}",
            isNsfw = match.isNsfw || hit.nsfw,
        )
        return CanonicalOutcome(item = enriched)
    }

    private suspend fun perform(
        routes: List<String>,
        subreddit: String,
        limit: Int,
    ): RedditFetchResult {
        val started = clockMs()
        var lastFailure = RedditFetchResult(
            mode = mode,
            outcome = RedditFetchOutcome.ERROR,
            errorCode = "NO_ROUTE",
            latencyMs = 0L,
        )
        for (route in routes) {
            val elapsed = (clockMs() - started).coerceAtLeast(0L)
            val remaining = BUDGET_MS - elapsed
            if (remaining < 1_200L) break
            val timeoutMs = minOf(PER_REQUEST_TIMEOUT_MS, remaining).coerceAtLeast(1_200L)
            val response = executePaced(route, timeoutMs)
            val routeLatency = (clockMs() - started).coerceAtLeast(0L)
            val errorCode = response.errorCode
            if (!errorCode.isNullOrBlank()) {
                val outcome = if (errorCode == "TIMEOUT") RedditFetchOutcome.ERROR else {
                    RedditFetchOutcome.ERROR
                }
                lastFailure = RedditFetchResult(
                    mode = mode,
                    outcome = outcome,
                    errorCode = errorCode,
                    route = route,
                    latencyMs = routeLatency,
                )
                logger("mode=${mode.name} route=$route outcome=$outcome error=$errorCode")
                break
            }
            val status = response.status
            if (status == 429) {
                val backoff = maxOf(
                    MIN_429_COOLDOWN_MS,
                    (response.retryAfterSec.coerceAtLeast(0L) * 1_000L).coerceAtMost(MAX_429_COOLDOWN_MS),
                )
                cooldownUntilMs = clockMs() + backoff
                logger(
                    "mode=${mode.name} route=$route outcome=THROTTLED httpStatus=429 " +
                        "cooldownMs=$backoff retryAfter=${response.retryAfterSec}s",
                )
                return RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.THROTTLED,
                    statusCode = 429,
                    errorCode = "HTTP_429",
                    route = route,
                    latencyMs = routeLatency,
                )
            }
            if (status == 401 || status == 403) {
                val outcome = ShredditProtocol.classifyResponse(status, response.finalUrl, response.body, 0)
                    ?: RedditFetchOutcome.EXPIRED
                val code = "HTTP_$status"
                logger(
                    "mode=${mode.name} route=$route outcome=$outcome httpStatus=$status " +
                        "finalUrl=${response.finalUrl}",
                )
                return RedditFetchResult(
                    mode = mode,
                    outcome = outcome,
                    statusCode = status,
                    errorCode = code,
                    route = route,
                    latencyMs = routeLatency,
                )
            }
            if (status in ROUTE_MISMATCH_STATUSES) {
                // Partial/HTML route differs: try the next pinned route.
                lastFailure = RedditFetchResult(
                    mode = mode,
                    outcome = RedditFetchOutcome.ERROR,
                    statusCode = status,
                    errorCode = "HTTP_$status",
                    route = route,
                    latencyMs = routeLatency,
                )
                logger("mode=${mode.name} route=$route outcome=ROUTE_MISMATCH httpStatus=$status")
                continue
            }
            if (status !in 200..299) {
                val outcome = when (status) {
                    0 -> RedditFetchOutcome.ERROR
                    else -> RedditFetchOutcome.ERROR
                }
                logger("mode=${mode.name} route=$route outcome=$outcome httpStatus=$status")
                lastFailure = RedditFetchResult(
                    mode = mode,
                    outcome = outcome,
                    statusCode = status,
                    errorCode = "HTTP_$status",
                    route = route,
                    latencyMs = routeLatency,
                )
                continue
            }
            val parsed = ShredditProtocol.parsePosts(
                html = response.body,
                subredditHint = subreddit,
                allowNsfw = allowNsfw(),
                limit = limit,
            )
            val classification = ShredditProtocol.classifyResponse(
                status = status,
                finalUrl = response.finalUrl.ifBlank { route },
                body = response.body,
                postTagCount = parsed.totalPostTags,
            )
            if (classification != null) {
                if (classification == RedditFetchOutcome.EMPTY) {
                    logger(
                        "mode=${mode.name} route=$route outcome=EMPTY posts=0 " +
                            "latencyMs=$routeLatency",
                    )
                    return RedditFetchResult(
                        items = emptyList(),
                        mode = mode,
                        afterCursor = parsed.afterCursor,
                        outcome = RedditFetchOutcome.EMPTY,
                        statusCode = status,
                        route = route,
                        latencyMs = routeLatency,
                        totalPostsSeen = parsed.totalPostTags,
                    )
                }
                logger(
                    "mode=${mode.name} route=$route outcome=$classification httpStatus=$status " +
                        "finalUrl=${response.finalUrl} posts=${parsed.totalPostTags} " +
                        "bodyLen=${response.body.length}",
                )
                return RedditFetchResult(
                    mode = mode,
                    outcome = classification,
                    statusCode = status,
                    errorCode = classification.name,
                    route = route,
                    latencyMs = routeLatency,
                    totalPostsSeen = parsed.totalPostTags,
                )
            }
            // post tags > 0: either video items, or legitimately all non-video/NSFW.
            if (parsed.items.isNotEmpty()) {
                logger(
                    "mode=${mode.name} route=$route outcome=SUCCESS posts=${parsed.totalPostTags} " +
                        "videos=${parsed.items.size} skippedNonVideo=${parsed.nonVideoSkipped} " +
                        "skippedNsfw=${parsed.nsfwSkipped} after=${parsed.afterCursor ?: "-"} " +
                        "latencyMs=$routeLatency",
                )
                return RedditFetchResult(
                    items = parsed.items,
                    mode = mode,
                    afterCursor = parsed.afterCursor,
                    outcome = RedditFetchOutcome.SUCCESS,
                    statusCode = status,
                    route = route,
                    latencyMs = routeLatency,
                    totalPostsSeen = parsed.totalPostTags,
                )
            }
            logger(
                "mode=${mode.name} route=$route outcome=EMPTY_NO_VIDEO posts=${parsed.totalPostTags} " +
                    "skippedNonVideo=${parsed.nonVideoSkipped} skippedNsfw=${parsed.nsfwSkipped} " +
                    "latencyMs=$routeLatency",
            )
            return RedditFetchResult(
                items = emptyList(),
                mode = mode,
                afterCursor = parsed.afterCursor,
                outcome = RedditFetchOutcome.EMPTY,
                statusCode = status,
                errorCode = "NO_VIDEO_POSTS",
                route = route,
                latencyMs = routeLatency,
                totalPostsSeen = parsed.totalPostTags,
            )
        }
        return lastFailure.copy(
            latencyMs = (clockMs() - started).coerceAtLeast(0L),
        )
    }

    private suspend fun executePaced(route: String, timeoutMs: Long): ShredditHttpResponse {
        // Pace request starts with short jitter while allowing at most 2
        // same-origin fetches in flight (never hammers the user's IP).
        pacingMutex.withLock {
            val now = clockMs()
            val sinceLast = now - lastRequestAtMs
            val minGap = jitterMs.first.coerceAtLeast(0L)
            val jitter = if (jitterMs.last > jitterMs.first) {
                Random.nextLong(jitterMs.first, jitterMs.last)
            } else {
                jitterMs.first
            }
            if (lastRequestAtMs > 0L && sinceLast < jitter) {
                delay((jitter - sinceLast).coerceAtLeast(0L))
            }
            lastRequestAtMs = clockMs()
        }
        return concurrency.withPermit {
            val response = try {
                withTimeoutOrNull(timeoutMs + 500L) {
                    executor.fetch(route, ShredditProtocol.FETCH_ACCEPT, timeoutMs)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ShredditHttpResponse(errorCode = error.javaClass.simpleName)
            }
            response ?: ShredditHttpResponse(errorCode = "TIMEOUT")
        }
    }

    companion object {
        private const val PER_REQUEST_TIMEOUT_MS = 7_500L
        private const val BUDGET_MS = 11_000L
        private const val SEARCH_BUDGET_MS = 6_000L
        private const val CANONICAL_TIMEOUT_MS = 4_000L
        private const val MAX_SEARCH_CANDIDATES = 3
        private const val CANONICAL_BATCH_SIZE = 3
        private const val MAX_CANONICAL_CACHE_ENTRIES = 300
        private const val CANONICAL_POSITIVE_CACHE_TTL_MS = 60_000L
        private const val CANONICAL_NEGATIVE_CACHE_TTL_MS = 5L * 60L * 1_000L
        private const val MIN_429_COOLDOWN_MS = 30_000L
        private const val MAX_429_COOLDOWN_MS = 5L * 60L * 1_000L
        private val ROUTE_MISMATCH_STATUSES = setOf(400, 404, 405, 410, 422, 501)
    }
}
