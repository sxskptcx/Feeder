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
    private val jitterMs: LongRange = 600L..1_200L,
    private val logger: (String) -> Unit = {},
    private val maxSearchCandidates: Int = MAX_SEARCH_CANDIDATES,
) : RedditSubredditSource {

    override val mode: RedditSourceMode = RedditSourceMode.AUTHENTICATED_SHREDDIT

    private val pacingMutex = Mutex()
    /** One same-origin fetch at a time; request starts stay paced by jitter. */
    private val concurrency = Semaphore(1)

    @Volatile
    private var lastRequestAtMs: Long = 0L

    @Volatile
    private var cooldownUntilMs: Long = 0L

    override fun isAvailable(): Boolean =
        sessionConnected() && clockMs() >= cooldownUntilMs

    /** Clears a stale 429 cooldown after a fresh manual login. */
    fun clearCooldown() {
        cooldownUntilMs = 0L
    }

    private data class Classified(
        val outcome: RedditFetchOutcome,
        val authFailure: Boolean,
        val errorCode: String,
    )

    private fun classifyHttpFailure(status: Int, finalUrl: String, body: String): Classified {
        if (status == 401) return Classified(RedditFetchOutcome.EXPIRED, true, "HTTP_401")
        if (status == 403) {
            val challenge = ShredditProtocol.hasChallengeMarker(body)
            val login = ShredditProtocol.isLoginOrRegisterUrl(finalUrl) ||
                ShredditProtocol.hasLoginMarker(body)
            return when {
                login -> Classified(RedditFetchOutcome.EXPIRED, true, "HTTP_403_LOGIN")
                challenge -> Classified(RedditFetchOutcome.CHALLENGED, true, "HTTP_403_CHALLENGE")
                else -> Classified(RedditFetchOutcome.ERROR, false, "HTTP_403_TARGET")
            }
        }
        return Classified(RedditFetchOutcome.ERROR, false, "HTTP_$status")
    }

    private fun classifyBody(
        status: Int,
        finalUrl: String,
        body: String,
        postTagCount: Int,
    ): Classified? {
        if (status !in 200..299) return null
        if (ShredditProtocol.isLoginOrRegisterUrl(finalUrl)) {
            return Classified(RedditFetchOutcome.EXPIRED, true, "LOGIN_REDIRECT")
        }
        if (postTagCount > 0) return null
        if (ShredditProtocol.hasLoginMarker(body)) {
            return Classified(RedditFetchOutcome.EXPIRED, true, "LOGIN_MARKER")
        }
        // HTTP 200 full app-shell HTML with no <shreddit-post> elements is a
        // per-target markup/NSFW/route anomaly, not proof that the global
        // Reddit login is challenged. Generic shell JS contains words like
        // "captcha", so checking challenge markers first used to poison the
        // whole session on a single subreddit (e.g. r/LSD partial route).
        if (body.contains("<shreddit-app", ignoreCase = true) || body.length >= 120_000) {
            return Classified(RedditFetchOutcome.ERROR, false, "APP_SHELL_NO_POSTS")
        }
        if (ShredditProtocol.hasChallengeMarker(body)) {
            return Classified(RedditFetchOutcome.CHALLENGED, true, "CHALLENGE_MARKER")
        }
        if (ShredditProtocol.hasValidEmptyState(body)) {
            return Classified(RedditFetchOutcome.EMPTY, false, "EMPTY_STATE")
        }
        // Modern Shreddit app-shell / markup change without auth markers:
        // per-target failure, never global session poisoning.
        return Classified(RedditFetchOutcome.ERROR, false, "APP_SHELL_EMPTY")
    }

    // Reddit post search is intentionally disabled/removed. Only subreddit
    // browse (hot/new/top time windows) is supported.
    override suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult = RedditFetchResult(
        mode = mode,
        outcome = RedditFetchOutcome.UNAVAILABLE,
        errorCode = "POST_SEARCH_REMOVED",
    )

    override suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
        excludedPostIds: Set<String>,
    ): RedditFetchResult = search(subreddit, query, sort, timeWindow, limit, afterCursor)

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

    /** Browse with explicit sort + time window (top?t=week/month/year). */
    suspend fun browseWindow(
        subreddit: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String? = null,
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
            timeWindow = timeWindow,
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
            val classified = classifyHttpFailure(resp.status, resp.finalUrl, resp.body)
            val result = RedditFetchResult(
                mode = mode,
                outcome = classified.outcome,
                statusCode = resp.status,
                errorCode = classified.errorCode,
                route = hit.pageUrl,
                authFailure = classified.authFailure,
            )
            return if (classified.authFailure) {
                CanonicalOutcome(fatal = result)
            } else {
                CanonicalOutcome(failure = result)
            }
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
        } ?: parsed.items.firstOrNull() ?: run {
            val classified = classifyBody(
                status = resp.status,
                finalUrl = resp.finalUrl.ifBlank { hit.pageUrl },
                body = resp.body,
                postTagCount = parsed.totalPostTags,
            )
            return when {
                classified == null -> CanonicalOutcome()
                classified.outcome == RedditFetchOutcome.EXPIRED ||
                    classified.outcome == RedditFetchOutcome.CHALLENGED -> CanonicalOutcome(
                    fatal = RedditFetchResult(
                        mode = mode,
                        outcome = classified.outcome,
                        statusCode = resp.status,
                        errorCode = classified.errorCode,
                        route = hit.pageUrl,
                        authFailure = classified.authFailure,
                    ),
                )
                classified.outcome == RedditFetchOutcome.ERROR -> CanonicalOutcome(
                    failure = RedditFetchResult(
                        mode = mode,
                        outcome = RedditFetchOutcome.ERROR,
                        statusCode = resp.status,
                        errorCode = classified.errorCode,
                        route = hit.pageUrl,
                    ),
                )
                else -> CanonicalOutcome()
            }
        }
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
                val classified = classifyHttpFailure(status, response.finalUrl, response.body)
                logger(
                    "mode=${mode.name} route=$route outcome=${classified.outcome.name} " +
                        "httpStatus=$status error=${classified.errorCode} " +
                        "authFailure=${classified.authFailure} finalUrl=${response.finalUrl}",
                )
                return RedditFetchResult(
                    mode = mode,
                    outcome = classified.outcome,
                    statusCode = status,
                    errorCode = classified.errorCode,
                    route = route,
                    latencyMs = routeLatency,
                    authFailure = classified.authFailure,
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
            val classified = classifyBody(
                status = status,
                finalUrl = response.finalUrl.ifBlank { route },
                body = response.body,
                postTagCount = parsed.totalPostTags,
            )
            if (classified != null) {
                if (classified.outcome == RedditFetchOutcome.EMPTY) {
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
                    "mode=${mode.name} route=$route outcome=${classified.outcome.name} " +
                        "httpStatus=$status error=${classified.errorCode} " +
                        "authFailure=${classified.authFailure} finalUrl=${response.finalUrl} " +
                        "posts=${parsed.totalPostTags} bodyLen=${response.body.length}",
                )
                if (classified.errorCode == "APP_SHELL_NO_POSTS" && route != routes.last()) {
                    lastFailure = RedditFetchResult(
                        mode = mode,
                        outcome = RedditFetchOutcome.ERROR,
                        statusCode = status,
                        errorCode = classified.errorCode,
                        route = route,
                        latencyMs = routeLatency,
                    )
                    continue
                }
                return RedditFetchResult(
                    mode = mode,
                    outcome = classified.outcome,
                    statusCode = status,
                    errorCode = classified.errorCode,
                    route = route,
                    latencyMs = routeLatency,
                    totalPostsSeen = parsed.totalPostTags,
                    authFailure = classified.authFailure,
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
        private const val MAX_SEARCH_CANDIDATES = 5
        private const val CANONICAL_BATCH_SIZE = 3
        private const val MAX_CANONICAL_CACHE_ENTRIES = 300
        private const val CANONICAL_POSITIVE_CACHE_TTL_MS = 60_000L
        private const val CANONICAL_NEGATIVE_CACHE_TTL_MS = 5L * 60L * 1_000L
        private const val MIN_429_COOLDOWN_MS = 30_000L
        private const val MAX_429_COOLDOWN_MS = 5L * 60L * 1_000L
        private val ROUTE_MISMATCH_STATUSES = setOf(400, 404, 405, 410, 422, 501)
    }
}
