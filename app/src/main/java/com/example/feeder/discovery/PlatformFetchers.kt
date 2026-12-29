package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import kotlin.random.Random

/** Result of one query-only X discovery run, including real endpoint health. */
data class XFetchOutcome(
    val items: List<FeedItem> = emptyList(),
    val endpointOutcomes: Map<String, Boolean> = emptyMap(),
    val resolverAttempted: Boolean = false,
    val resolverSuccess: Boolean? = null,
    val resolverThrottled: Boolean = false,
    val endpointStates: Map<String, EndpointBudgetPolicy.Outcome> = emptyMap(),
    val surfaceItems: Map<String, Int> = emptyMap(),
)

private suspend fun paceIfNeeded(
    produced: Int,
    quota: Int,
    baseMs: Long,
    jitterMs: Long = baseMs,
    deadlineAtMs: Long? = null,
) {
    if (!RequestPacingPolicy.shouldPace(produced, quota, deadlineAtMs)) return
    val wait = RequestPacingPolicy.jitteredDelayMs(baseMs, jitterMs, Random)
    if (wait > 0L) delay(wait)
}

/**
 * Strictly QUERY-ONLY platform fetchers for background discovery (zero login,
 * zero API keys, zero channel/profile/subreddit browsing).
 *
 * Live-verified surfaces (connected test device):
 *  - YouTube:   direct keyless InnerTube WEB `POST /youtubei/v1/search` (+ continuations)
 *               with live Piped/Invidious fallbacks.
 *  - Reddit:    delegated to RedditDiscoveryFetchers (unique-subreddit
 *               random-query slots, authenticated Shreddit WebView primary when connected,
 *               official embed fallback and scoped search-engine fallback).
 *  - X:         Bing News `site:x.com <q> video` (paginated) + Yahoo Video backup,
 *               every found tweet validated via FxTwitter (vxTwitter fallback on error).
 *  - Instagram: Yahoo Video `instagram reels <q>` + Bing Videos `instagram reel <q>`
 *               (/reel/ ranked ahead of /p/; no cross-refeed stale backlog).
 *  - TikTok:    TikTok `/embed/tag/<slug>` + Yahoo Video `tiktok <q>` (paginated).
 */
object PlatformFetchers {
    private const val TAG = "PlatformFetchers"
    private const val INNERTUBE_CLIENT_VERSION = "2.20250101.00.00"

    /**
     * Round-robin interleaves per-query candidate lists so multi-item menus
     * distribute pool slots proportionally across ALL queried topics instead
     * of letting query #1 fill 100% of the quota.
     */
    /**
     * Round-robin interleaves per-query buckets while guaranteeing that two
     * adjacent Reddit items never share a subreddit and two NSFW Reddit items
     * are never placed back-to-back (unless only one eligible subreddit is
     * left in the entire batch).
     */
    internal fun interleaveBuckets(
        buckets: List<List<FeedItem>>,
        limit: Int,
    ): List<FeedItem> {
        if (limit <= 0 || buckets.isEmpty()) return emptyList()
        val queues = buckets
            .map { bucket -> ArrayDeque(bucket.filter { it.pageUrl.isNotBlank() }) }
            .filter { it.isNotEmpty() }
        if (queues.isEmpty()) return emptyList()
        val out = ArrayList<FeedItem>(minOf(limit, 128))
        val seenUrls = HashSet<String>()
        var lastBucket = -1
        while (out.size < limit) {
            var picked = false
            // First pass: honor subreddit/NSFW adjacency constraints.
            for (offset in 1..queues.size) {
                val index = (lastBucket + offset).mod(queues.size)
                val queue = queues[index]
                val scanLimit = queue.size
                var scanned = 0
                while (scanned < scanLimit && queue.isNotEmpty()) {
                    scanned++
                    val item = queue.removeFirst()
                    if (item.pageUrl in seenUrls) continue
                    if (violatesInterleaveAdjacency(item, out.lastOrNull())) {
                        queue.addLast(item)
                        continue
                    }
                    seenUrls += item.pageUrl
                    out += item
                    lastBucket = index
                    picked = true
                    break
                }
                if (picked) break
            }
            if (picked) continue
            // Only one eligible subreddit/seed remains: honestly take the best
            // remaining item rather than livelocking.
            var fallbackPick: Pair<Int, FeedItem>? = null
            for (index in queues.indices) {
                val queue = queues[index]
                while (queue.isNotEmpty()) {
                    val item = queue.removeFirst()
                    if (item.pageUrl in seenUrls) continue
                    fallbackPick = index to item
                    break
                }
                if (fallbackPick != null) break
            }
            val chosen = fallbackPick ?: break
            seenUrls += chosen.second.pageUrl
            out += chosen.second
            lastBucket = chosen.first
        }
        return out
    }

    private fun violatesInterleaveAdjacency(item: FeedItem, previous: FeedItem?): Boolean {
        if (previous == null) return false
        if (!item.source.equals("REDDIT", ignoreCase = true)) return false
        if (!previous.source.equals("REDDIT", ignoreCase = true)) return false
        val sub = SubredditDeckPolicy.subredditNameOf(item.pageUrl).lowercase()
        val prevSub = SubredditDeckPolicy.subredditNameOf(previous.pageUrl).lowercase()
        if (sub.isNotEmpty() && sub == prevSub) return true
        if (RedditNsfwPolicy.isNsfw(item) && RedditNsfwPolicy.isNsfw(previous)) return true
        return false
    }

    /** Optional persistent negative cache of known non-video X tweet IDs. */
    fun initNonVideoCache(context: android.content.Context) {
        XNonVideoCache.init(context)
    }

    /** Loads the bundled subreddit index + deck store (no network, no login). */
    fun initSubredditMatcher(context: android.content.Context) {
        val app = context.applicationContext
        RedditDiscoveryFetchers.init(app)
        CreatorFetcher.init(app)
    }

    // ------------------------------------------------------------------
    // YouTube — direct keyless InnerTube WEB primary, Piped/Invidious backup
    // ------------------------------------------------------------------

    suspend fun fetchYouTube(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        popularityMix: Double = 0.5,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val popularity = if (popularityMix.isFinite()) popularityMix.coerceIn(0.0, 1.0) else 0.5
        return try {
            val effective = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
            val searchTerms = effective.map { it.text.trim() }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .take(10)
            if (searchTerms.isEmpty()) {
                Log.i(TAG, "YouTube skipped: query-only discovery needs queries")
                return emptyList()
            }
            telemetry.queriesSent(searchTerms)
            val duration = plan?.params?.get("duration") ?: "any"
            val uploadDate = plan?.params?.get("uploadDate")
            val cutoffEpochMs = plan?.cutoffEpochMs ?: 0L
            val sort = plan?.params?.get("sort") ?: SourceFetchPlanPolicy.sortFor(popularity)
            val hl = plan?.params?.get("hl") ?: "en"
            val gl = plan?.params?.get("gl") ?: "US"
            val byQuery = LinkedHashMap<String, MutableList<FeedItem>>()
            val continuations = linkedMapOf<String, String>()
            val concurrency = FetchBudgetPolicy.concurrencyFor("YOUTUBE")
            var innerTubeOk = false
            var innerTubeError = false
            var innerTubeThrottled = false

            // Pass 1: InnerTube WEB page 1 across ALL planned queries so every
            // active menu topic gets fair representation (round-robin merged).
            for (chunk in searchTerms.chunked(concurrency)) {
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                val chunkResults = coroutineScope {
                    chunk.map { query ->
                        async {
                            val budget = remainingBudgetMs(deadlineAtMs, 6_500L)
                            if (budget <= 0L) return@async Triple(query, emptyList<FeedItem>(), null as String?)
                            withTimeoutOrNull(budget) {
                                val direct = fetchYoutubeInnerTube(
                                    query = query,
                                    continuation = null,
                                    duration = duration,
                                    uploadDate = uploadDate,
                                    hl = hl,
                                    gl = gl,
                                    deadlineAtMs = deadlineAtMs,
                                )
                                if (direct.items.isNotEmpty()) {
                                    innerTubeOk = true
                                    Triple(query, tagDiscoveryQuery(direct.items, query), direct.continuationToken)
                                } else {
                                    if (direct.throttled) innerTubeThrottled = true
                                    if (direct.error) innerTubeError = true
                                    val backup = fetchYoutubeBackup(
                                        query = query,
                                        duration = duration,
                                        sort = sort,
                                        hl = hl,
                                        gl = gl,
                                        preferredEndpointIds = endpointIds,
                                        deadlineAtMs = deadlineAtMs,
                                        telemetry = telemetry,
                                    )
                                    Triple(query, tagDiscoveryQuery(backup, query), null)
                                }
                            } ?: Triple(query, emptyList(), null)
                        }
                    }.awaitAll()
                }
                for ((query, items, token) in chunkResults) {
                    if (!token.isNullOrBlank()) continuations[query] = token
                    if (items.isNotEmpty()) {
                        byQuery.getOrPut(query) { ArrayList() } += items
                    }
                }
            }

            // Pass 2: InnerTube continuations if total unique items < limit.
            val pass1Unique = byQuery.values.flatten().distinctBy { it.pageUrl }.size
            if (pass1Unique < limit && continuations.isNotEmpty() &&
                (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)
            ) {
                for (chunk in continuations.entries.toList().chunked(concurrency)) {
                    if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                    val page2 = coroutineScope {
                        chunk.map { (query, token) ->
                            async {
                                val budget = remainingBudgetMs(deadlineAtMs, 5_500L)
                                if (budget <= 0L) return@async query to emptyList<FeedItem>()
                                query to (
                                    withTimeoutOrNull(budget) {
                                        val next = fetchYoutubeInnerTube(
                                            query = query,
                                            continuation = token,
                                            duration = duration,
                                            uploadDate = uploadDate,
                                            hl = hl,
                                            gl = gl,
                                            deadlineAtMs = deadlineAtMs,
                                        )
                                        tagDiscoveryQuery(next.items, query)
                                    } ?: emptyList()
                                    )
                            }
                        }.awaitAll()
                    }
                    for ((query, items) in page2) {
                        if (items.isNotEmpty()) {
                            byQuery.getOrPut(query) { ArrayList() } += items
                        }
                    }
                }
            }

            telemetry.endpointOutcome(
                EndpointBudgetPolicy.YT_INNERTUBE,
                when {
                    innerTubeOk -> EndpointBudgetPolicy.Outcome.SUCCESS
                    innerTubeThrottled -> EndpointBudgetPolicy.Outcome.THROTTLE
                    innerTubeError -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                    else -> EndpointBudgetPolicy.Outcome.EMPTY
                },
            )

            val perQuerySorted = byQuery.values.map { list ->
                when {
                    popularity >= 0.65 -> list.sortedWith(
                        compareByDescending<FeedItem> { it.viewCount }.thenBy { it.pageUrl },
                    )
                    popularity <= 0.35 -> list.sortedWith(
                        compareBy<FeedItem> { if (it.viewCount <= 0L) Long.MAX_VALUE else it.viewCount }
                            .thenBy { it.pageUrl },
                    )
                    else -> list.shuffled(Random)
                }
            }
            val interleaved = interleaveBuckets(perQuerySorted, limit)
            val windowed = TimeWindowPolicy.filterByCutoff(interleaved, cutoffEpochMs)
            if (cutoffEpochMs > 0L) {
                Log.i(
                    TAG,
                    "YouTube time window cutoff=$cutoffEpochMs kept=${windowed.kept.size} " +
                        "droppedOlder=${windowed.droppedOlder} unknownAge=${windowed.unknownAge}",
                )
            }
            windowed.kept.also {
                Log.i(
                    TAG,
                    "YouTube discovered ${it.size} candidates (asked $limit, " +
                        "innertube=${if (innerTubeOk) "ok" else "fallback"}, " +
                        "uploadDate=${uploadDate ?: "-"}, " +
                        "hl=$hl gl=$gl, queries=${searchTerms.joinToString(" | ")})",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
            else telemetry.error(e.message ?: "YouTube discovery failed")
            Log.w(TAG, "YouTube discovery failed", e)
            emptyList()
        }
    }

    private data class InnerTubeAttempt(
        val items: List<FeedItem> = emptyList(),
        val continuationToken: String? = null,
        val throttled: Boolean = false,
        val error: Boolean = false,
    )

    private suspend fun fetchYoutubeInnerTube(
        query: String,
        continuation: String?,
        duration: String,
        uploadDate: String?,
        hl: String,
        gl: String,
        deadlineAtMs: Long?,
    ): InnerTubeAttempt {
        val timeouts = if (deadlineAtMs != null) {
            FetchBudgetPolicy.requestTimeouts(3_500, 6_500, deadlineAtMs, System.currentTimeMillis())
        } else {
            3_500 to 6_500
        }
        if (timeouts.second <= 0) return InnerTubeAttempt()
        val payload = JSONObject().apply {
            put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "WEB")
                        .put("clientVersion", INNERTUBE_CLIENT_VERSION)
                        .put("hl", hl.ifBlank { "en" })
                        .put("gl", gl.ifBlank { "US" }),
                ),
            )
            if (!continuation.isNullOrBlank()) {
                put("continuation", continuation)
            } else {
                put("query", query)
                if (!uploadDate.isNullOrBlank()) {
                    // Live-probed InnerTube upload-date filter (Today/Week/
                    // Month/Year). Client-side timestamp filtering still runs.
                    put("params", uploadDate)
                } else when (duration) {
                    "short" -> put("params", "EgQQARgB") // videos < 4 min
                    "long" -> put("params", "EgIQAQ==")  // videos only
                    // "any": omit params so both videoRenderer and shortsLockupViewModel return
                }
            }
        }.toString()
        return try {
            val body = httpPostJson(
                url = DiscoverySources.YOUTUBE_INNERTUBE_SEARCH_URL,
                jsonBody = payload,
                connectTimeoutMs = timeouts.first,
                readTimeoutMs = timeouts.second,
                userAgent = DESKTOP_SEARCH_UA,
            )
            val parsed = parseYouTubeInnerTubeSearch(body)
            InnerTubeAttempt(
                items = parsed.items,
                continuationToken = parsed.continuationToken,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "YouTube InnerTube q=\"$query\" failed (${e.message})")
            InnerTubeAttempt(throttled = e.isHttpThrottle(), error = !e.isHttpThrottle())
        }
    }

    private suspend fun fetchYoutubeBackup(
        query: String,
        duration: String,
        sort: String,
        hl: String?,
        gl: String?,
        preferredEndpointIds: List<String>,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): List<FeedItem> {
        val pipedTargets = buildList {
            val used = HashSet<String>()
            for (id in preferredEndpointIds) {
                DiscoverySources.pipedBaseFor(id)?.let { base ->
                    if (used.add(base)) add(HedgedTarget(id, "$base/search?q=${query.encodeQuery()}&filter=videos"))
                }
            }
            DiscoverySources.PIPED_BASES.forEachIndexed { index, base ->
                if (used.add(base)) {
                    add(HedgedTarget("piped-${index + 1}", "$base/search?q=${query.encodeQuery()}&filter=videos"))
                }
            }
        }
        val invQuery = buildString {
            append("q=").append(query.encodeQuery())
            append("&type=video")
            if (duration == "short" || duration == "long" || duration == "medium") {
                append("&duration=").append(duration)
            }
            append("&sort=").append(sort)
            append("&page=1")
            if (!hl.isNullOrBlank()) append("&hl=").append(hl)
            append("&region=").append(gl?.ifBlank { "US" } ?: "US")
        }
        val invidiousTargets = buildList {
            val used = HashSet<String>()
            for (id in preferredEndpointIds) {
                DiscoverySources.invidiousBaseFor(id)?.let { base ->
                    if (used.add(base)) add(HedgedTarget(id, "$base/api/v1/search?$invQuery"))
                }
            }
            DiscoverySources.INVIDIOUS_BASES.forEachIndexed { index, base ->
                if (used.add(base)) {
                    add(HedgedTarget("invidious-${index + 1}", "$base/api/v1/search?$invQuery"))
                }
            }
        }
        val winner = coroutineScope {
            val piped = async {
                hedgedFetch(
                    targets = pipedTargets,
                    accept = "application/json",
                    connectTimeoutMs = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
                    readTimeoutMs = FetchBudgetPolicy.READ_TIMEOUT_MS,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                    hedgeDelayMs = 800L,
                    parse = ::parsePipedSearch,
                )
            }
            val invidious = async {
                hedgedFetch(
                    targets = invidiousTargets,
                    accept = "application/json",
                    connectTimeoutMs = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
                    readTimeoutMs = FetchBudgetPolicy.READ_TIMEOUT_MS,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                    hedgeDelayMs = 1_000L,
                    parse = ::parseInvidiousVideoArray,
                )
            }
            val pending = mutableListOf<Deferred<Pair<String, List<FeedItem>>?>>(piped, invidious)
            var first: Pair<String, List<FeedItem>>? = null
            while (pending.isNotEmpty() && first == null) {
                val (result, done) = select<Pair<Pair<String, List<FeedItem>>?, Deferred<Pair<String, List<FeedItem>>?>>> {
                    pending.forEach { d -> d.onAwait { it to d } }
                }
                pending.remove(done)
                if (!result?.second.isNullOrEmpty()) first = result
            }
            pending.forEach { it.cancel() }
            first
        }
        return winner?.second.orEmpty()
    }

    // ------------------------------------------------------------------
    // Hedged fetch helper (shared by YouTube backup & Instagram)
    // ------------------------------------------------------------------

    private data class HedgedAttempt<T>(
        val endpointId: String,
        val values: List<T>? = null,
        val error: Throwable? = null,
    )

    private data class HedgedTarget(
        val endpointId: String,
        val url: String,
        val userAgent: String = DISCOVERY_UA,
    )

    private fun classifyHttpOutcome(error: Throwable): EndpointBudgetPolicy.Outcome = when {
        error.isHttpThrottle() -> EndpointBudgetPolicy.Outcome.THROTTLE
        error is kotlinx.serialization.SerializationException -> EndpointBudgetPolicy.Outcome.PARSE_ERROR
        error.isHttpTimeout() || error is java.io.IOException -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
        else -> EndpointBudgetPolicy.Outcome.PARSE_ERROR
    }

    private suspend fun <T> hedgedFetch(
        targets: List<HedgedTarget>,
        accept: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        hedgeDelayMs: Long = 1_200L,
        parse: (String) -> List<T>,
    ): Pair<String, List<T>>? {
        if (targets.isEmpty()) return null
        return coroutineScope {
            val jobs = targets.mapIndexed { index, target ->
                async {
                    if (index > 0 && hedgeDelayMs > 0L) delay(hedgeDelayMs * index)
                    val timeouts = if (deadlineAtMs != null) {
                        FetchBudgetPolicy.requestTimeouts(
                            connectTimeoutMs,
                            readTimeoutMs,
                            deadlineAtMs,
                            System.currentTimeMillis(),
                        )
                    } else {
                        connectTimeoutMs to readTimeoutMs
                    }
                    if (timeouts.second <= 0) {
                        return@async HedgedAttempt(target.endpointId, error = java.net.SocketTimeoutException("deadline"))
                    }
                    try {
                        val body = httpGetString(
                            url = target.url,
                            accept = accept,
                            connectTimeoutMs = timeouts.first,
                            readTimeoutMs = timeouts.second,
                            userAgent = target.userAgent,
                        )
                        HedgedAttempt(target.endpointId, values = parse(body))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        HedgedAttempt(target.endpointId, error = error)
                    }
                }
            }.toMutableList()

            var winner: Pair<String, List<T>>? = null
            while (jobs.isNotEmpty() && winner == null) {
                val (attempt, finished) = select<Pair<HedgedAttempt<T>, Deferred<HedgedAttempt<T>>>> {
                    jobs.forEach { d -> d.onAwait { it to d } }
                }
                jobs.remove(finished)
                val vals = attempt.values
                if (!vals.isNullOrEmpty()) {
                    telemetry.endpointOutcome(attempt.endpointId, EndpointBudgetPolicy.Outcome.SUCCESS)
                    winner = attempt.endpointId to vals
                } else if (attempt.error != null) {
                    val outcome = classifyHttpOutcome(attempt.error)
                    telemetry.endpointOutcome(attempt.endpointId, outcome)
                    if (outcome == EndpointBudgetPolicy.Outcome.THROTTLE) {
                        telemetry.throttled(attempt.error.message.orEmpty())
                    }
                } else {
                    telemetry.endpointOutcome(attempt.endpointId, EndpointBudgetPolicy.Outcome.EMPTY)
                }
            }
            jobs.forEach { it.cancel() }
            winner
        }
    }

    // ------------------------------------------------------------------
    // Reddit — delegated to RedditDiscoveryFetchers (unique-sub random
    // queries + query-capable global backup + unified uniqueness gate).
    // ------------------------------------------------------------------

    suspend fun fetchReddit(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
        hideRedditNsfw: Boolean = true,
        round: Int = 0,
        excludedSubreddits: Set<String> = emptySet(),
        attemptedQueries: Set<String> = emptySet(),
        excludedUrls: Set<String> = emptySet(),
    ): List<FeedItem> = fetchRedditDetailed(
        limit = limit,
        queries = queries,
        telemetry = telemetry,
        plan = plan,
        endpointIds = endpointIds,
        deadlineAtMs = deadlineAtMs,
        hideRedditNsfw = hideRedditNsfw,
        round = round,
        excludedSubreddits = excludedSubreddits,
        attemptedQueries = attemptedQueries,
        excludedUrls = excludedUrls,
    ).items

    suspend fun fetchRedditDetailed(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
        hideRedditNsfw: Boolean = true,
        round: Int = 0,
        excludedSubreddits: Set<String> = emptySet(),
        attemptedQueries: Set<String> = emptySet(),
        excludedUrls: Set<String> = emptySet(),
    ): RedditFetchResult = RedditDiscoveryFetchers.fetchRedditDetailed(
        limit = limit,
        queries = queries,
        telemetry = telemetry,
        plan = plan,
        endpointIds = endpointIds,
        deadlineAtMs = deadlineAtMs,
        hideRedditNsfw = hideRedditNsfw,
        round = round,
        excludedSubreddits = excludedSubreddits,
        attemptedQueries = attemptedQueries,
        excludedUrls = excludedUrls,
    )

    // ------------------------------------------------------------------
    // X — strictly QUERY-ONLY: Bing News primary + Yahoo Video backup,
    // every candidate validated through FxTwitter (video tweets only).
    // ------------------------------------------------------------------

    suspend fun fetchX(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        primaryEndpoint: String? = null,
        readyEndpoints: Set<String>? = null,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
        excludedUrls: Set<String> = emptySet(),
        yieldScores: Map<String, Double> = emptyMap(),
    ): XFetchOutcome {
        if (limit <= 0) return XFetchOutcome()
        val planned = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
        if (planned.isEmpty()) return XFetchOutcome()
        val searchable = XDiscoveryPolicy.queryVariants(
            planned.map { it.text.trim() }.filter { isSearchableQuery(it) },
        )
        if (searchable.isEmpty()) return XFetchOutcome()
        telemetry.queriesSent(searchable)
        val ready = readyEndpoints ?: EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet()
        val order = XDiscoveryPolicy.engineOrder(primaryEndpoint, ready, yieldScores)
            .ifEmpty { EndpointBudgetPolicy.X_SEARCH_ENDPOINTS }

        val mkt = plan?.params?.get("mkt") ?: "en-US"
        val cc = plan?.params?.get("gl") ?: "US"
        val vl = plan?.params?.get("vl").orEmpty()
        val cutoffEpochMs = plan?.cutoffEpochMs ?: 0L
        val run = XDiscoveryRun(
            limit = limit,
            queries = searchable,
            telemetry = telemetry,
            deadlineAtMs = deadlineAtMs,
            excludedUrls = excludedUrls,
            mkt = mkt,
            cc = cc,
            vl = vl,
        )
        coroutineScope {
            val jobs = order.mapIndexed { index, engineId ->
                async {
                    // Launch both Yahoo Video (higher video hit rate!) and Bing News
                    // immediately with minimal stagger so FxTwitter pipeline stays saturated.
                    if (index > 0) delay(50L * index)
                    if (run.done || run.resolveImpossible) return@async
                    try {
                        when (engineId) {
                            EndpointBudgetPolicy.X_BING_NEWS -> run.discoverViaBing()
                            EndpointBudgetPolicy.X_YAHOO_VIDEO -> run.discoverViaYahoo()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(X_TAG, "X $engineId surface failed (${error.message})")
                    }
                }
            }
            if (deadlineAtMs != null) {
                val remaining = (deadlineAtMs - System.currentTimeMillis()).coerceAtLeast(1L)
                withTimeoutOrNull(remaining) { jobs.awaitAll() }
                jobs.forEach { it.cancel() }
            } else {
                jobs.awaitAll()
            }
        }
        XNonVideoCache.flush()
        val outcomes = LinkedHashMap<String, Boolean>()
        val states = LinkedHashMap<String, EndpointBudgetPolicy.Outcome>()
        val producedBySurface = run.surfaceItems
        for (engineId in order) {
            val state = run.outcomes[engineId] ?: if ((producedBySurface[engineId] ?: 0) > 0) {
                EndpointBudgetPolicy.Outcome.SUCCESS
            } else {
                EndpointBudgetPolicy.Outcome.EMPTY
            }
            states[engineId] = state
            outcomes[engineId] = state == EndpointBudgetPolicy.Outcome.SUCCESS
        }
        val byQuery = run.items.values.groupBy { it.discoveryQuery.lowercase() }.values.map { it.shuffled(Random) }
        val windowed = TimeWindowPolicy.filterByCutoff(
            interleaveBuckets(byQuery, limit),
            cutoffEpochMs,
        )
        val items = windowed.kept
        if (cutoffEpochMs > 0L) {
            Log.i(
                TAG,
                "X time window cutoff=$cutoffEpochMs kept=${items.size} " +
                    "droppedOlder=${windowed.droppedOlder} unknownAge=${windowed.unknownAge}",
            )
        }
        if (run.resolverThrottled) telemetry.throttled("FxTwitter HTTP 429")
        Log.i(
            TAG,
            "X discovered ${items.size} candidates (asked $limit, " +
                "engines=${states.entries.joinToString(",") { "${it.key}=${it.value}" }}, " +
                "queries=${searchable.joinToString(" | ")}, " +
                "fx=${run.resolverRequests} req/${run.resolverOk} ok/negSkip=${run.negativeCacheSkips})",
        )
        return XFetchOutcome(
            items = items,
            endpointOutcomes = outcomes,
            resolverAttempted = run.resolverRequests > 0,
            resolverSuccess = if (run.resolverRequests == 0) null else (!run.resolverThrottled && run.resolverOk > 0),
            resolverThrottled = run.resolverThrottled,
            endpointStates = states,
            surfaceItems = run.surfaceItems,
        )
    }

    // ------------------------------------------------------------------
    // Instagram — strictly QUERY-ONLY: Yahoo Video (`instagram reels <q>`)
    // primary + Bing Videos (`instagram reel <q>`) backup. No profile
    // browsing, no stale cross-Refeed backlog.
    // ------------------------------------------------------------------

    suspend fun fetchInstagram(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            val effective = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
            val searchTerms = effective.map { it.text.trim() }
                .filter { isSearchableQuery(it) }
                .distinctBy { it.lowercase() }
                .take(6)
            if (searchTerms.isEmpty()) {
                Log.i(TAG, "Instagram skipped: query-only discovery needs queries")
                return emptyList()
            }
            telemetry.queriesSent(searchTerms)
            val mkt = plan?.params?.get("mkt") ?: "en-US"
            val cc = plan?.params?.get("gl") ?: "US"
            val vl = plan?.params?.get("vl").orEmpty()
            val byQuery = LinkedHashMap<String, MutableList<FeedItem>>()
            val concurrency = FetchBudgetPolicy.concurrencyFor("INSTAGRAM")
            for (chunk in searchTerms.chunked(concurrency)) {
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                val chunkResults = coroutineScope {
                    chunk.map { query ->
                        async {
                            val budget = remainingBudgetMs(deadlineAtMs, 5_500L)
                            if (budget <= 0L) return@async query to emptyList<FeedItem>()
                            query to (
                                withTimeoutOrNull(budget) {
                                    fetchInstagramQuery(query, limit, mkt, cc, vl, deadlineAtMs, telemetry)
                                } ?: emptyList()
                                )
                        }
                    }.awaitAll()
                }
                for ((query, items) in chunkResults) {
                    if (items.isNotEmpty()) {
                        // Prefer /reel/ URLs strictly ahead of /p/ URLs within each query bucket.
                        val ordered = items.sortedWith(
                            compareBy<FeedItem> { if (it.pageUrl.contains("/reel/")) 0 else 1 }
                                .thenBy { it.pageUrl },
                        )
                        byQuery.getOrPut(query) { ArrayList() } += ordered
                    }
                }
            }
            interleaveBuckets(byQuery.values.toList(), limit).also {
                val reelCount = it.count { item -> item.pageUrl.contains("/reel/") }
                Log.i(
                    TAG,
                    "Instagram discovered ${it.size} candidates ($reelCount /reel/, " +
                        "${it.size - reelCount} /p/; asked $limit, " +
                        "queries=${searchTerms.joinToString(" | ")})",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
            else telemetry.error(e.message ?: "Instagram discovery failed")
            Log.w(TAG, "Instagram discovery failed", e)
            emptyList()
        }
    }

    private suspend fun fetchInstagramQuery(
        query: String,
        limit: Int,
        mkt: String,
        cc: String,
        vl: String,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): List<FeedItem> {
        val termLimit = minOf(limit, 24)
        val vlParam = if (vl.isNotBlank()) "&vl=$vl" else ""
        // Fetch Yahoo Video (which surfaces /reel/ + /p/) AND Bing Videos
        // concurrently and merge so fast Bing /p/-only hits never cancel Yahoo!
        val (yahooItems, bingItems) = coroutineScope {
            val yahoo = async {
                val timeouts = if (deadlineAtMs != null) {
                    FetchBudgetPolicy.requestTimeouts(3_000, 4_500, deadlineAtMs, System.currentTimeMillis())
                } else {
                    3_000 to 4_500
                }
                if (timeouts.second <= 0) return@async emptyList<FeedItem>()
                try {
                    // Prefer explicit "/reel/" search variants ahead of generic
                    // reels queries that mostly return /p/ posts.
                    val tried = linkedMapOf<String, FeedItem>()
                    for (variant in listOf("instagram reel $query", "instagram reels $query")) {
                        if (timeouts.second <= 0) break
                        val html = httpGetString(
                            url = "https://video.search.yahoo.com/search/video?p=" +
                                variant.encodeQuery() + vlParam,
                            accept = "text/html",
                            connectTimeoutMs = timeouts.first,
                            readTimeoutMs = timeouts.second,
                            userAgent = DESKTOP_SEARCH_UA,
                        )
                        val parsed = parseInstagramLinks(html, termLimit * 2, includePosts = true)
                        for (item in parsed) tried.putIfAbsent(item.pageUrl, item)
                        if (tried.keys.any { it.contains("/reel/") }) break
                    }
                    val parsed = tried.values.toList()
                    telemetry.endpointOutcome(
                        EndpointBudgetPolicy.IG_YAHOO_VIDEO,
                        if (parsed.isNotEmpty()) EndpointBudgetPolicy.Outcome.SUCCESS else EndpointBudgetPolicy.Outcome.EMPTY,
                    )
                    parsed
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    telemetry.endpointOutcome(EndpointBudgetPolicy.IG_YAHOO_VIDEO, classifyHttpOutcome(e))
                    emptyList()
                }
            }
            val bing = async {
                val timeouts = if (deadlineAtMs != null) {
                    FetchBudgetPolicy.requestTimeouts(3_000, 4_500, deadlineAtMs, System.currentTimeMillis())
                } else {
                    3_000 to 4_500
                }
                if (timeouts.second <= 0) return@async emptyList<FeedItem>()
                try {
                    val html = httpGetString(
                        url = "https://www.bing.com/videos/search?q=" +
                            ("instagram reel $query").encodeQuery() +
                            "&first=1&setlang=$mkt&cc=$cc&mkt=$mkt",
                        accept = "text/html",
                        connectTimeoutMs = timeouts.first,
                        readTimeoutMs = timeouts.second,
                        userAgent = DESKTOP_SEARCH_UA,
                    )
                    val parsed = parseInstagramLinks(html, termLimit, includePosts = true)
                    telemetry.endpointOutcome(
                        EndpointBudgetPolicy.IG_BING_VIDEOS,
                        if (parsed.isNotEmpty()) EndpointBudgetPolicy.Outcome.SUCCESS else EndpointBudgetPolicy.Outcome.EMPTY,
                    )
                    parsed
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    telemetry.endpointOutcome(EndpointBudgetPolicy.IG_BING_VIDEOS, classifyHttpOutcome(e))
                    emptyList()
                }
            }
            yahoo.await() to bing.await()
        }
        val collected = linkedMapOf<String, FeedItem>()
        for (item in tagDiscoveryQuery(yahooItems + bingItems, query)) {
            if (collected.size >= termLimit) break
            val canonical = canonicalInstagramUrl(item.pageUrl) ?: continue
            collected.putIfAbsent(canonical, item.copy(pageUrl = canonical))
        }
        return collected.values.toList()
    }

    // ------------------------------------------------------------------
    // TikTok — strictly QUERY-ONLY: TikTok `/embed/tag/<slug>` + Yahoo Video
    // `tiktok <q>` (paginated). Zero creator profiles, zero dead Brave 429
    // or empty Bing Videos.
    // ------------------------------------------------------------------

    suspend fun fetchTikTok(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val effective = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
        val searchTerms = effective.map { it.text.trim() }
            .filter { isSearchableQuery(it) }
            .distinctBy { it.lowercase() }
            .take(6)
        if (searchTerms.isEmpty()) {
            Log.i(TAG, "TikTok skipped: query-only discovery needs queries")
            return emptyList()
        }
        telemetry.queriesSent(searchTerms)
        val vl = plan?.params?.get("vl").orEmpty()

        // Run TikTok tag embeds AND Yahoo Video concurrently for fast, high-yield discovery.
        val (tagItems, yahooItems) = coroutineScope {
            val tagDeferred = async {
                fetchTikTokTagEmbed(
                    tags = searchTerms.take(5),
                    limit = limit,
                    telemetry = telemetry,
                    deadlineAtMs = deadlineAtMs,
                )
            }
            val yahooDeferred = async {
                fetchTikTokYahooVideo(
                    queries = searchTerms.take(5),
                    limit = limit,
                    vl = vl,
                    telemetry = telemetry,
                    deadlineAtMs = deadlineAtMs,
                )
            }
            tagDeferred.await() to yahooDeferred.await()
        }
        // Interleave fairly across queries AND surfaces.
        val buckets = (tagItems + yahooItems)
            .groupBy { it.discoveryQuery.lowercase() }
            .values
            .map { it.shuffled(Random) }
        return interleaveBuckets(buckets, limit).also {
            Log.i(
                TAG,
                "TikTok discovered ${it.size} candidates (tag=${tagItems.size}, " +
                    "yahoo=${yahooItems.size}, asked $limit, " +
                    "queries=${searchTerms.joinToString(" | ")})",
            )
        }
    }

    /** Public TikTok `/embed/tag/<slug>` query surface (~10 unique videos/tag). */
    suspend fun fetchTikTokTagEmbed(
        tags: List<String>,
        limit: Int,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        val tagPairs = tags.asSequence()
            .map { raw -> raw to raw.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "") }
            .filter { it.second.length >= 2 }
            .distinctBy { it.second }
            .take(4)
            .toList()
        if (limit <= 0 || tagPairs.isEmpty()) return emptyList()
        val all = LinkedHashMap<String, FeedItem>()
        var produced = false
        var throttled = false
        var hadError = false
        coroutineScope {
            tagPairs.chunked(2).forEach { chunk ->
                if (all.size >= limit) return@forEach
                chunk.map { (rawQuery, slug) ->
                    async {
                        if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) return@async
                        val timeouts = if (deadlineAtMs != null) {
                            FetchBudgetPolicy.requestTimeouts(3_500, 6_000, deadlineAtMs, System.currentTimeMillis())
                        } else {
                            3_500 to 6_000
                        }
                        if (timeouts.second <= 0) return@async
                        try {
                            val html = httpGetString(
                                url = "https://www.tiktok.com/embed/tag/$slug",
                                accept = "text/html",
                                connectTimeoutMs = timeouts.first,
                                readTimeoutMs = timeouts.second,
                            )
                            val urls = extractTikTokUrls(html)
                            if (urls.isNotEmpty()) produced = true
                            synchronized(all) {
                                for (url in urls.shuffled(Random)) {
                                    if (all.size >= limit) break
                                    all.putIfAbsent(url, tagDiscoveryQuery(listOf(tiktokItem(url)), rawQuery).first())
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            if (e.isHttpThrottle()) {
                                throttled = true
                                telemetry.throttled(e.message.orEmpty())
                            } else {
                                hadError = true
                                Log.w(TAG, "TikTok tag embed #$slug failed (${e.message})")
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        telemetry.endpointOutcome(
            EndpointBudgetPolicy.TIKTOK_TAG,
            when {
                produced -> EndpointBudgetPolicy.Outcome.SUCCESS
                throttled -> EndpointBudgetPolicy.Outcome.THROTTLE
                hadError -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                else -> EndpointBudgetPolicy.Outcome.EMPTY
            },
        )
        return all.values.take(limit)
    }

    /** Live-verified Yahoo Video TikTok keyword search (~7-8 unique videos/page). */
    private suspend fun fetchTikTokYahooVideo(
        queries: List<String>,
        limit: Int,
        vl: String = "",
        telemetry: DiscoveryTelemetrySink,
        deadlineAtMs: Long?,
    ): List<FeedItem> {
        if (limit <= 0 || queries.isEmpty()) return emptyList()
        val vlParam = if (vl.isNotBlank()) "&vl=$vl" else ""
        val all = LinkedHashMap<String, FeedItem>()
        var produced = false
        var throttled = false
        var hadError = false
        coroutineScope {
            queries.chunked(3).forEach { chunk ->
                if (all.size >= limit) return@forEach
                chunk.map { query ->
                    async {
                        for (offset in listOf(1, 61)) {
                            if (all.size >= limit) break
                            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                            val timeouts = if (deadlineAtMs != null) {
                                FetchBudgetPolicy.requestTimeouts(3_000, 5_000, deadlineAtMs, System.currentTimeMillis())
                            } else {
                                3_000 to 5_000
                            }
                            if (timeouts.second <= 0) break
                            try {
                                val html = httpGetString(
                                    url = "https://video.search.yahoo.com/search/video?p=" +
                                        ("tiktok $query").encodeQuery() + "&b=$offset$vlParam",
                                    accept = "text/html",
                                    connectTimeoutMs = timeouts.first,
                                    readTimeoutMs = timeouts.second,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                val urls = extractTikTokUrls(html)
                                if (urls.isEmpty()) break
                                produced = true
                                synchronized(all) {
                                    for (url in urls.shuffled(Random)) {
                                        if (all.size >= limit) break
                                        all.putIfAbsent(url, tagDiscoveryQuery(listOf(tiktokItem(url)), query).first())
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                if (e.isHttpThrottle()) {
                                    throttled = true
                                    telemetry.throttled(e.message.orEmpty())
                                    break
                                }
                                hadError = true
                                Log.w(TAG, "TikTok Yahoo Video \"$query\" b=$offset failed (${e.message})")
                                break
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        telemetry.endpointOutcome(
            EndpointBudgetPolicy.TIKTOK_YAHOO_VIDEO,
            when {
                produced -> EndpointBudgetPolicy.Outcome.SUCCESS
                throttled -> EndpointBudgetPolicy.Outcome.THROTTLE
                hadError -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                else -> EndpointBudgetPolicy.Outcome.EMPTY
            },
        )
        return all.values.take(limit)
    }

    private fun remainingBudgetMs(deadlineAtMs: Long?, capMs: Long): Long =
        deadlineAtMs?.let { (it - System.currentTimeMillis()).coerceIn(0L, capMs) } ?: capMs

    private fun tiktokItem(url: String): FeedItem {
        val handle = Regex("@([A-Za-z0-9_.-]+)").find(url)?.groupValues?.get(1).orEmpty()
        return FeedItem(
            id = 0L,
            pageUrl = url,
            source = "TIKTOK",
            title = if (handle.isEmpty()) "TikTok video" else "TikTok by @$handle",
            creator = if (handle.isEmpty()) "" else "@$handle",
            durationSec = 0,
        )
    }
}

// ----------------------------------------------------------------------
// X discovery run: query-only Bing News + Yahoo Video -> FxTwitter validation
// ----------------------------------------------------------------------

private const val X_TAG = "PlatformFetchers"
private const val X_RESOLVER_UA = "Feeder/0.1.0 (+https://github.com/feeder)"
private const val X_FX_GLOBAL_CONCURRENCY = 10
private const val X_RESOLVE_CONNECT_TIMEOUT_MS = 2_500
private const val X_RESOLVE_READ_TIMEOUT_MS = 4_500

/**
 * Bounded negative cache of X status IDs confirmed to contain NO video (text/photo
 * tweets or 404/410), so repeated discovery rounds and background fills never
 * waste FxTwitter calls re-checking them. Backed optionally by SharedPreferences.
 */
private object XNonVideoCache {
    private const val PREFS_NAME = "x_non_video_cache"
    private const val KEY_IDS = "ids_csv"
    private const val MAX_ENTRIES = 1_200
    private const val TTL_MS = 24L * 60L * 60L * 1000L
    private const val PERSIST_BATCH = 25

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val pendingInserts = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var prefs: android.content.SharedPreferences? = null
    @Volatile
    private var initialized = false

    fun init(context: android.content.Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs = sp
            val now = System.currentTimeMillis()
            val raw = sp.getString(KEY_IDS, "").orEmpty()
            var droppedExpired = false
            if (raw.isNotBlank()) {
                for (token in raw.split(',')) {
                    val sep = token.indexOf(':')
                    if (sep <= 0) continue
                    val id = token.substring(0, sep)
                    val ts = token.substring(sep + 1).toLongOrNull() ?: continue
                    if (now - ts < TTL_MS) {
                        entries[id] = ts
                    } else {
                        droppedExpired = true
                    }
                }
            }
            initialized = true
            // Prune expired entries once on init so stale IDs do not linger
            // on disk until a later hit rewrites the whole CSV.
            if (droppedExpired) persist()
        }
    }

    fun statusId(tweetUrl: String): String? =
        Regex("""/status/(\d{5,25})""").find(tweetUrl)?.groupValues?.get(1)

    fun contains(tweetUrl: String, now: Long = System.currentTimeMillis()): Boolean {
        val id = statusId(tweetUrl) ?: return false
        val ts = entries[id] ?: return false
        if (now - ts >= TTL_MS) {
            entries.remove(id)
            return false
        }
        return true
    }

    fun markNonVideo(tweetUrl: String, now: Long = System.currentTimeMillis()) {
        val id = statusId(tweetUrl) ?: return
        entries[id] = now
        if (entries.size > MAX_ENTRIES) {
            val oldest = entries.entries.sortedBy { it.value }.take(entries.size - MAX_ENTRIES + 100)
            for (e in oldest) entries.remove(e.key)
            // Eviction is rare; persist promptly so the disk cap stays honest.
            pendingInserts.set(0)
            persist()
            return
        }
        // Batch writes: rewriting the ~25 KB CSV on every non-video tweet
        // caused serialization bursts during discovery.
        if (pendingInserts.incrementAndGet() >= PERSIST_BATCH) {
            pendingInserts.set(0)
            persist()
        }
    }

    /** Flush batched inserts at the end of a resolve run. */
    fun flush() {
        if (pendingInserts.getAndSet(0) > 0) persist()
    }

    private fun persist() {
        val sp = prefs ?: return
        val serialized = entries.entries
            .sortedByDescending { it.value }
            .take(MAX_ENTRIES)
            .joinToString(",") { "${it.key}:${it.value}" }
        sp.edit().putString(KEY_IDS, serialized).apply()
    }
}

private class XDiscoveryRun(
    val limit: Int,
    val queries: List<String>,
    val telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
    val deadlineAtMs: Long? = null,
    val excludedUrls: Set<String> = emptySet(),
    val mkt: String = "en-US",
    val cc: String = "US",
    val vl: String = "",
) {
    val items = java.util.concurrent.ConcurrentHashMap<String, FeedItem>()
    private val attemptedTweetUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val maxResolves = XDiscoveryPolicy.fxResolveBudget(limit)

    private val resolverRequestsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverOkCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverErrorsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val negativeCacheSkipsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverThrottledFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var nextFxAllowedAt: Long = 0L
    private val surfaceCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    val outcomes = java.util.concurrent.ConcurrentHashMap<String, EndpointBudgetPolicy.Outcome>()
    private val fxSemaphore = kotlinx.coroutines.sync.Semaphore(X_FX_GLOBAL_CONCURRENCY)

    val resolverRequests: Int get() = resolverRequestsCount.get()
    val resolverOk: Int get() = resolverOkCount.get()
    val resolverErrors: Int get() = resolverErrorsCount.get()
    val negativeCacheSkips: Int get() = negativeCacheSkipsCount.get()
    val resolverThrottled: Boolean get() = resolverThrottledFlag.get()
    val surfaceItems: Map<String, Int> get() = surfaceCounts.mapValues { it.value.get() }
    private val surfaceResolveSpend =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    val done: Boolean get() = items.size >= limit
    val deadlineReached: Boolean
        get() = deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs
    val resolveImpossible: Boolean
        get() = resolverThrottled ||
            resolverRequests >= maxResolves ||
            deadlineReached ||
            (resolverRequests >= 6 && resolverOk == 0 && resolverErrors >= 6)

    private fun finishSurface(
        surfaceId: String,
        throttled: Boolean,
        hadError: Boolean,
    ): Boolean {
        val produced = surfaceCounts[surfaceId]?.get() ?: 0
        val outcome = when {
            produced > 0 -> EndpointBudgetPolicy.Outcome.SUCCESS
            throttled -> EndpointBudgetPolicy.Outcome.THROTTLE
            hadError -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        outcomes[surfaceId] = outcome
        return outcome == EndpointBudgetPolicy.Outcome.SUCCESS
    }

    private data class FxResult(
        val item: FeedItem? = null,
        val ok: Boolean = false,
        val throttled: Boolean = false,
        val error: Boolean = false,
        val retryAfterSec: Long = 0L,
    )

    private fun isThrottle(error: Throwable): Boolean =
        (error as? HttpStatusException)?.status == 429 ||
            error.message?.contains("HTTP 429") == true

    suspend fun resolve(
        urls: List<String>,
        viaQuery: String? = null,
        surface: String = EndpointBudgetPolicy.X_BING_NEWS,
    ): Int {
        val fresh = urls.asSequence()
            .mapNotNull { extractTweetUrls(it).firstOrNull() ?: it.takeIf { u -> u.startsWith("https://x.com/") } }
            .distinct()
            .filter { url ->
                if (url in excludedUrls) return@filter false
                if (XNonVideoCache.contains(url)) {
                    negativeCacheSkipsCount.incrementAndGet()
                    return@filter false
                }
                attemptedTweetUrls.add(url)
            }
            .toList()
        if (fresh.isEmpty()) return 0
        val allocated = synchronized(this) {
            val budget = (maxResolves - resolverRequestsCount.get()).coerceAtLeast(0)
            // Reserve half the resolver budget for each search surface so one
            // surface (e.g. Bing News) can never starve the higher-yield Yahoo
            // Video surface of FxTwitter lookups.
            val surfaces = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.size.coerceAtLeast(1)
            val perSurfaceCap = (maxResolves / surfaces).coerceAtLeast(1)
            val spend = surfaceResolveSpend.getOrPut(surface) {
                java.util.concurrent.atomic.AtomicInteger(0)
            }
            val surfaceBudget = (perSurfaceCap - spend.get()).coerceAtLeast(0)
            val take = minOf(fresh.size, budget, surfaceBudget)
            if (take > 0) {
                resolverRequestsCount.addAndGet(take)
                spend.addAndGet(take)
            }
            fresh.take(take)
        }
        if (allocated.isEmpty()) return 0
        val added = java.util.concurrent.atomic.AtomicInteger(0)
        coroutineScope {
            allocated.map { url ->
                async {
                    fxSemaphore.withPermit {
                        if (done || resolveImpossible) return@withPermit
                        val result = resolveOne(url)
                        when {
                            result.throttled -> {
                                resolverThrottledFlag.set(true)
                                resolverErrorsCount.incrementAndGet()
                                if (result.retryAfterSec > 0) {
                                    Log.w(X_TAG, "FxTwitter Retry-After=${result.retryAfterSec}s")
                                }
                            }
                            result.error -> resolverErrorsCount.incrementAndGet()
                            result.ok -> {
                                resolverOkCount.incrementAndGet()
                                if (result.item == null) {
                                    XNonVideoCache.markNonVideo(url)
                                }
                            }
                        }
                        result.item?.let { item ->
                            val tagged = tagDiscoveryQuery(listOf(item), viaQuery).first()
                            if (items.putIfAbsent(tagged.pageUrl, tagged) == null) {
                                surfaceCounts.getOrPut(surface) {
                                    java.util.concurrent.atomic.AtomicInteger(0)
                                }.incrementAndGet()
                                added.incrementAndGet()
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        return added.get()
    }

    private suspend fun resolveOne(tweetUrl: String): FxResult {
        var retriedAfterThrottle = false
        while (true) {
            val waitMs = (nextFxAllowedAt - System.currentTimeMillis()).coerceAtLeast(0L)
            if (waitMs > 0L) delay(waitMs.coerceAtMost(2_000L))
            try {
                val body = httpGetString(
                    url = XDiscoveryPolicy.fxTwitterV2StatusUrl(tweetUrl),
                    accept = "application/json",
                    connectTimeoutMs = X_RESOLVE_CONNECT_TIMEOUT_MS,
                    readTimeoutMs = X_RESOLVE_READ_TIMEOUT_MS,
                    userAgent = X_RESOLVER_UA,
                )
                val item = parseFxTwitterPost(body, tweetUrl)
                return FxResult(item = item, ok = true)
            } catch (e: HttpStatusException) {
                if (e.status == 429) {
                    val delayMs = if (e.retryAfterSec > 0L) {
                        (e.retryAfterSec * 1000L).coerceAtMost(2_000L)
                    } else {
                        1_000L
                    }
                    nextFxAllowedAt = maxOf(
                        nextFxAllowedAt,
                        System.currentTimeMillis() + delayMs,
                    )
                    Log.w(
                        X_TAG,
                        "FxTwitter rate-limited (HTTP 429, retryAfter=${e.retryAfterSec}s, " +
                            "wait=${delayMs}ms, retry=${!retriedAfterThrottle})",
                    )
                    if (!retriedAfterThrottle) {
                        retriedAfterThrottle = true
                        delay(delayMs)
                        continue
                    }
                    return FxResult(throttled = true, retryAfterSec = e.retryAfterSec)
                }
                return when (e.status) {
                    // Deleted/tombstoned statuses are safe to negative-cache.
                    404, 410 -> FxResult(ok = true)
                    // 401/403 can be transient (rate wall / protected tweet):
                    // never poison the negative cache for them.
                    401, 403 -> FxResult(error = true)
                    else -> tryVxFallback(tweetUrl)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return tryVxFallback(tweetUrl)
            }
        }
    }

    private suspend fun tryVxFallback(tweetUrl: String): FxResult = try {
        val body = httpGetString(
            url = XDiscoveryPolicy.vxTwitterApiUrl(tweetUrl),
            accept = "application/json",
            connectTimeoutMs = 2_500,
            readTimeoutMs = 4_000,
            userAgent = X_RESOLVER_UA,
        )
        val item = parseVxTwitterPost(body, tweetUrl)
        FxResult(item = item, ok = true)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        FxResult(error = true)
    }

    suspend fun discoverViaBing(): Boolean {
        val bingQueries = queries.take(XDiscoveryPolicy.BING_MAX_QUERIES)
        val seenUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val pagesOk = java.util.concurrent.atomic.AtomicInteger(0)
        val urlsFound = java.util.concurrent.atomic.AtomicInteger(0)
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val throttled = java.util.concurrent.atomic.AtomicBoolean(false)
        val resolveJobs = java.util.Collections.synchronizedList(ArrayList<Deferred<Int>>())

        coroutineScope {
            bingQueries.chunked(4).forEach { chunk ->
                if (done || resolveImpossible || deadlineReached || throttled.get()) return@coroutineScope
                chunk.map { query ->
                    async {
                        for (page in 0 until XDiscoveryPolicy.BING_MAX_PAGES) {
                            if (done || resolveImpossible || deadlineReached || throttled.get()) break
                            val first = XDiscoveryPolicy.BING_PAGE_FIRSTS[page]
                            try {
                                val html = httpGetString(
                                    url = XDiscoveryPolicy.bingNewsUrl(query, first, mkt = mkt, cc = cc),
                                    accept = "text/html",
                                    connectTimeoutMs = 3_000,
                                    readTimeoutMs = 4_500,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                pagesOk.incrementAndGet()
                                val urls = extractTweetUrls(html)
                                if (urls.isEmpty()) break
                                val fresh = urls.filter { seenUrls.add(it) }
                                if (fresh.isEmpty()) break
                                urlsFound.addAndGet(fresh.size)
                                resolveJobs += async {
                                    resolve(fresh, query, EndpointBudgetPolicy.X_BING_NEWS)
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                if (isThrottle(e)) {
                                    throttled.set(true)
                                    telemetry.throttled("Bing News HTTP 429")
                                    break
                                }
                                errors.incrementAndGet()
                                Log.w(X_TAG, "X bing news \"$query\" first=$first failed (${e.message})")
                                break
                            }
                        }
                    }
                }.awaitAll()
            }
            resolveJobs.toList().awaitAll()
        }
        Log.d(
            X_TAG,
            "X bing news: queries=${bingQueries.size} pagesOk=${pagesOk.get()} urls=${urlsFound.get()} " +
                "errors=${errors.get()} videos=${items.size}",
        )
        return finishSurface(
            EndpointBudgetPolicy.X_BING_NEWS,
            throttled = throttled.get(),
            hadError = errors.get() > 0,
        )
    }

    suspend fun discoverViaYahoo(): Boolean {
        val yahooQueries = queries.take(XDiscoveryPolicy.YAHOO_MAX_QUERIES)
        val seenUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val throttled = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val pagesOk = java.util.concurrent.atomic.AtomicInteger(0)
        val urlsFound = java.util.concurrent.atomic.AtomicInteger(0)
        val resolveJobs = java.util.Collections.synchronizedList(ArrayList<Deferred<Int>>())

        coroutineScope {
            yahooQueries.chunked(3).forEach { chunk ->
                if (done || resolveImpossible || deadlineReached || throttled.get()) return@coroutineScope
                chunk.map { query ->
                    async {
                        for (offset in XDiscoveryPolicy.YAHOO_PAGE_OFFSETS) {
                            if (done || resolveImpossible || deadlineReached || throttled.get()) break
                            try {
                                val html = httpGetString(
                                    url = XDiscoveryPolicy.yahooVideoUrl(query, offset = offset, vl = vl),
                                    accept = "text/html",
                                    connectTimeoutMs = 2_500,
                                    readTimeoutMs = 4_500,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                pagesOk.incrementAndGet()
                                val fresh = extractTweetUrls(html).filter { seenUrls.add(it) }
                                // Do not break on an empty page: Yahoo sometimes
                                // returns 0 at b=1 then 30-60 at b=31/61.
                                if (fresh.isEmpty()) continue
                                urlsFound.addAndGet(fresh.size)
                                resolveJobs += async {
                                    resolve(fresh, query, EndpointBudgetPolicy.X_YAHOO_VIDEO)
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                if (isThrottle(e)) {
                                    throttled.set(true)
                                    break
                                }
                                errors.incrementAndGet()
                                Log.w(X_TAG, "X yahoo video \"$query\" b=$offset failed (${e.message})")
                                break
                            }
                        }
                    }
                }.awaitAll()
            }
            resolveJobs.toList().awaitAll()
        }
        Log.d(
            X_TAG,
            "X yahoo video: queries=${yahooQueries.size} pagesOk=${pagesOk.get()} " +
                "urls=${urlsFound.get()} errors=${errors.get()} videos=${items.size}",
        )
        return finishSurface(
            EndpointBudgetPolicy.X_YAHOO_VIDEO,
            throttled = throttled.get(),
            hadError = errors.get() > 0,
        )
    }
}
