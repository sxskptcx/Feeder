package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
        XResolutionCacheStore.init(context)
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
        val startedAt = System.currentTimeMillis()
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
        val excludedStatusIds = excludedUrls.asSequence()
            .mapNotNull { XResolverPolicy.statusId(it) }
            .toSet()
        val run = XDiscoveryRun(
            limit = limit,
            queries = searchable,
            telemetry = telemetry,
            deadlineAtMs = deadlineAtMs,
            excludedUrls = excludedUrls,
            excludedStatusIds = excludedStatusIds,
            mkt = mkt,
            cc = cc,
            vl = vl,
            startedAtMs = startedAt,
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
        XResolutionCacheStore.flush()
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
        val phaseTelemetry = run.phaseTelemetry(System.currentTimeMillis() - startedAt)
        Log.i(TAG, phaseTelemetry.format())
        val onlySearchThrottled = run.resolverThrottled ||
            (states.isNotEmpty() && states.values.all { it == EndpointBudgetPolicy.Outcome.THROTTLE })
        if (run.resolverThrottled) {
            telemetry.throttled("FxTwitter HTTP 429")
        } else if (onlySearchThrottled) {
            telemetry.throttled("X search surfaces throttled")
        }
        Log.i(
            TAG,
            "X discovered ${items.size} candidates (asked $limit, " +
                "engines=${states.entries.joinToString(",") { "${it.key}=${it.value}" }}, " +
                "queries=${searchable.joinToString(" | ")}, " +
                "fx=${run.resolverRequests} req/${run.resolverOk} ok/negSkip=${phaseTelemetry.cachedNeg})",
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
private const val X_FX_GLOBAL_CONCURRENCY = 6
private const val X_RESOLVE_CONNECT_TIMEOUT_MS = 2_500
private const val X_RESOLVE_READ_TIMEOUT_MS = 4_500
private const val X_VX_CONNECT_TIMEOUT_MS = 2_000
private const val X_VX_READ_TIMEOUT_MS = 3_000

/**
 * In-memory positive/negative X status cache plus batched persistence for
 * definitive negative IDs (non-video / 404 / 401 private / unsupported).
 * Positive entries are short-to-medium TTL memory-only video cards.
 */
private object XResolutionCacheStore {
    private const val PREFS_NAME = "x_non_video_cache"
    private const val KEY_IDS = "ids_csv"
    private const val PERSIST_BATCH = 25

    val cache = XStatusResolutionCache()
    private val pendingInserts = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var prefs: android.content.SharedPreferences? = null
    @Volatile
    private var initialized = false

    fun init(context: android.content.Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val sp = context.applicationContext
                .getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs = sp
            val now = System.currentTimeMillis()
            val raw = sp.getString(KEY_IDS, "").orEmpty()
            var changed = false
            if (raw.isNotBlank()) {
                for (token in raw.split(',')) {
                    val parts = token.split(':')
                    if (parts.size >= 3) {
                        val id = parts[0]
                        val kind = runCatching {
                            XStatusResolutionCache.NegativeKind.valueOf(parts[1])
                        }.getOrDefault(XStatusResolutionCache.NegativeKind.NON_VIDEO)
                        val ts = parts[2].toLongOrNull() ?: continue
                        if (now - ts < XStatusResolutionCache.NEGATIVE_TTL_MS) {
                            cache.restoreNegative(id, kind, ts, now)
                        } else {
                            changed = true
                        }
                    } else if (parts.size == 2) {
                        // Legacy format from the old 24h non-video cache: id:ts
                        val id = parts[0]
                        val ts = parts[1].toLongOrNull() ?: continue
                        if (now - ts < XStatusResolutionCache.NEGATIVE_TTL_MS) {
                            cache.restoreNegative(
                                id,
                                XStatusResolutionCache.NegativeKind.NON_VIDEO,
                                ts,
                                now,
                            )
                        } else {
                            changed = true
                        }
                    }
                }
            }
            initialized = true
            if (changed) persist()
        }
    }

    fun markNegative(statusId: String, kind: XStatusResolutionCache.NegativeKind) {
        cache.putNegative(statusId, kind, System.currentTimeMillis())
        if (pendingInserts.incrementAndGet() >= PERSIST_BATCH) {
            pendingInserts.set(0)
            persist()
        }
    }

    /** Flush batched negative inserts at the end of a resolve run. */
    fun flush() {
        if (pendingInserts.getAndSet(0) > 0) persist()
    }

    private fun persist() {
        val sp = prefs ?: return
        val now = System.currentTimeMillis()
        val serialized = cache.negativeSnapshot(now)
            .joinToString(",") { "${it.statusId}:${it.kind.name}:${it.timestampMs}" }
        sp.edit().putString(KEY_IDS, serialized).apply()
    }
}

private class XDiscoveryRun(
    val limit: Int,
    val queries: List<String>,
    val telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
    val deadlineAtMs: Long? = null,
    val excludedUrls: Set<String> = emptySet(),
    val excludedStatusIds: Set<String> = emptySet(),
    val mkt: String = "en-US",
    val cc: String = "US",
    val vl: String = "",
    startedAtMs: Long = System.currentTimeMillis(),
) {
    private val searchDeadlineAtMs: Long = minOf(
        deadlineAtMs ?: Long.MAX_VALUE,
        startedAtMs + XDiscoveryPolicy.SEARCH_WINDOW_MS,
    )

    val items = java.util.concurrent.ConcurrentHashMap<String, FeedItem>()
    private val seenStatusIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val maxResolves = XDiscoveryPolicy.fxResolveBudget(limit)

    private val urlsFoundCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val dedupedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val filteredSeenCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val cachedNegCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val cachedPosCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolveSlotAllocations = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverRequestsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverOkCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverErrorsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolvedVideoCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val nonVideoSkippedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val notFoundCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val fxTimeoutCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val vxFallbackCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverThrottledFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var nextFxAllowedAt: Long = 0L
    private val surfaceCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    val outcomes = java.util.concurrent.ConcurrentHashMap<String, EndpointBudgetPolicy.Outcome>()
    private val fxSemaphore = kotlinx.coroutines.sync.Semaphore(X_FX_GLOBAL_CONCURRENCY)

    val resolverRequests: Int get() = resolverRequestsCount.get()
    val resolverOk: Int get() = resolverOkCount.get()
    val resolverErrors: Int get() = resolverErrorsCount.get()
    val resolverThrottled: Boolean get() = resolverThrottledFlag.get()
    val surfaceItems: Map<String, Int> get() = surfaceCounts.mapValues { it.value.get() }
    private val surfaceResolveSpend =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    val done: Boolean get() = items.size >= limit
    val deadlineReached: Boolean
        get() = deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs
    private val searchDeadlineReached: Boolean
        get() = System.currentTimeMillis() >= searchDeadlineAtMs
    val resolveImpossible: Boolean
        get() = resolverThrottled ||
            resolveSlotAllocations.get() >= maxResolves ||
            deadlineReached ||
            (resolverRequests >= 6 && resolverOk == 0 && resolverErrors >= 6)

    fun phaseTelemetry(elapsedMs: Long): XDiscoveryPolicy.PhaseTelemetry =
        XDiscoveryPolicy.PhaseTelemetry(
            asked = limit,
            urlsFound = urlsFoundCount.get(),
            deduped = dedupedCount.get(),
            filteredSeen = filteredSeenCount.get(),
            cachedNeg = cachedNegCount.get(),
            cachedPos = cachedPosCount.get(),
            resolveAttempted = resolverRequests,
            resolvedVideo = resolvedVideoCount.get(),
            nonVideoSkipped = nonVideoSkippedCount.get(),
            notFound = notFoundCount.get(),
            fxTimeout = fxTimeoutCount.get(),
            vxFallback = vxFallbackCount.get(),
            ytdlpFallback = 0,
            elapsedMs = elapsedMs.coerceAtLeast(0L),
        )

    private fun finishSurface(
        surfaceId: String,
        throttled: Boolean,
        challenged: Boolean,
        hadError: Boolean,
        urlsFound: Int,
        produced: Int,
    ): Boolean {
        val outcome = when {
            throttled || challenged -> EndpointBudgetPolicy.Outcome.THROTTLE
            produced > 0 -> EndpointBudgetPolicy.Outcome.SUCCESS
            hadError && urlsFound == 0 -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        outcomes[surfaceId] = outcome
        return outcome == EndpointBudgetPolicy.Outcome.SUCCESS
    }

    private data class XResolveOutcome(
        val item: FeedItem? = null,
        val ok: Boolean = false,
        val throttled: Boolean = false,
        val error: Boolean = false,
        val retryAfterSec: Long = 0L,
        val negativeKind: XStatusResolutionCache.NegativeKind? = null,
        val fxTimedOut: Boolean = false,
        val vxFallbackUsed: Boolean = false,
    )

    private fun isThrottle(error: Throwable): Boolean =
        (error as? HttpStatusException)?.status == 429 ||
            error.message?.contains("HTTP 429") == true

    private fun remainingBudgetMs(): Long =
        deadlineAtMs?.let { (it - System.currentTimeMillis()).coerceAtLeast(0L) } ?: Long.MAX_VALUE

    private fun hasResolveBudget(): Boolean =
        remainingBudgetMs() >= XDiscoveryPolicy.MIN_RESOLVE_BUDGET_MS

    private fun resolveTimeouts(nowMs: Long): Pair<Int, Int>? {
        if (deadlineAtMs == null) {
            return X_RESOLVE_CONNECT_TIMEOUT_MS to X_RESOLVE_READ_TIMEOUT_MS
        }
        if (deadlineAtMs - nowMs < XDiscoveryPolicy.MIN_RESOLVE_BUDGET_MS) return null
        val (connect, read) = FetchBudgetPolicy.requestTimeouts(
            X_RESOLVE_CONNECT_TIMEOUT_MS,
            X_RESOLVE_READ_TIMEOUT_MS,
            deadlineAtMs,
            nowMs,
        )
        return if (read <= 0) null else connect to read
    }

    private fun vxTimeouts(nowMs: Long): Pair<Int, Int>? {
        if (deadlineAtMs == null) return X_VX_CONNECT_TIMEOUT_MS to X_VX_READ_TIMEOUT_MS
        if (deadlineAtMs - nowMs < XResolverPolicy.MIN_VX_FALLBACK_MS) return null
        val (connect, read) = FetchBudgetPolicy.requestTimeouts(
            X_VX_CONNECT_TIMEOUT_MS,
            X_VX_READ_TIMEOUT_MS,
            deadlineAtMs,
            nowMs,
        )
        return if (read <= 0) null else connect to read
    }

    private fun searchTimeouts(nowMs: Long, capConnect: Int, capRead: Int): Pair<Int, Int>? {
        if (nowMs >= searchDeadlineAtMs) return null
        val (connect, read) = FetchBudgetPolicy.requestTimeouts(
            capConnect,
            capRead,
            searchDeadlineAtMs,
            nowMs,
        )
        return if (read <= 0) null else connect to read
    }

    suspend fun resolve(
        urls: List<String>,
        viaQuery: String? = null,
        surface: String = EndpointBudgetPolicy.X_BING_NEWS,
    ): Int {
        if (urls.isEmpty()) return 0
        val batch = XDiscoveryPolicy.prefilterStatusUrls(
            urls = urls,
            excludedStatusIds = excludedStatusIds,
            excludedUrls = excludedUrls,
            seenStatusIds = seenStatusIds,
        )
        dedupedCount.addAndGet(batch.deduped)
        filteredSeenCount.addAndGet(batch.filteredSeen + batch.rejectedNonStatus)
        if (batch.fresh.isEmpty()) return 0

        val now = System.currentTimeMillis()
        val fresh = ArrayList<XResolverPolicy.StatusRef>()
        val added = java.util.concurrent.atomic.AtomicInteger(0)
        for (ref in batch.fresh) {
            if (done) break
            val negative = XResolutionCacheStore.cache.negativeKind(ref.statusId, now)
            if (negative != null) {
                cachedNegCount.incrementAndGet()
                continue
            }
            val positive = XResolutionCacheStore.cache.getPositive(ref.statusId, now)
            if (positive != null) {
                cachedPosCount.incrementAndGet()
                addResolvedItem(positive, ref, viaQuery, surface, added)
                continue
            }
            fresh += ref
        }
        if (fresh.isEmpty() || done) return added.get()
        val allocated = synchronized(this) {
            val remainingNeed = (limit - items.size).coerceAtLeast(0)
            if (remainingNeed <= 0) {
                emptyList()
            } else {
                val usedSlots = resolveSlotAllocations.get()
                val maxTotal = minOf(
                    maxResolves,
                    usedSlots + XDiscoveryPolicy.fxResolveCapForRemaining(remainingNeed),
                )
                val totalBudget = (maxTotal - usedSlots).coerceAtLeast(0)
                val surfaces = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.size.coerceAtLeast(1)
                val perSurfaceCap = (maxResolves / surfaces).coerceAtLeast(1)
                val spend = surfaceResolveSpend.getOrPut(surface) {
                    java.util.concurrent.atomic.AtomicInteger(0)
                }
                val surfaceBudget = (perSurfaceCap - spend.get()).coerceAtLeast(0)
                val take = minOf(fresh.size, totalBudget, surfaceBudget)
                if (take > 0) {
                    resolveSlotAllocations.addAndGet(take)
                    spend.addAndGet(take)
                }
                fresh.take(take)
            }
        }
        if (allocated.isEmpty()) return added.get()
        coroutineScope {
            allocated.map { ref ->
                async {
                    fxSemaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        if (done || resolveImpossible || deadlineReached || !hasResolveBudget()) {
                            return@withPermit
                        }
                        resolverRequestsCount.incrementAndGet()
                        val outcome = resolveOne(ref)
                        applyOutcome(outcome, ref, viaQuery, surface, added)
                    }
                }
            }.awaitAll()
        }
        return added.get()
    }

    private fun addResolvedItem(
        item: FeedItem,
        ref: XResolverPolicy.StatusRef,
        viaQuery: String?,
        surface: String,
        added: java.util.concurrent.atomic.AtomicInteger,
    ) {
        val canonical = item.copy(pageUrl = ref.canonicalUrl)
        val tagged = tagDiscoveryQuery(listOf(canonical), viaQuery).first()
        if (items.putIfAbsent(tagged.pageUrl, tagged) == null) {
            surfaceCounts.getOrPut(surface) {
                java.util.concurrent.atomic.AtomicInteger(0)
            }.incrementAndGet()
            added.incrementAndGet()
        }
    }

    private fun applyOutcome(
        outcome: XResolveOutcome,
        ref: XResolverPolicy.StatusRef,
        viaQuery: String?,
        surface: String,
        added: java.util.concurrent.atomic.AtomicInteger,
    ) {
        if (outcome.fxTimedOut) fxTimeoutCount.incrementAndGet()
        if (outcome.vxFallbackUsed) vxFallbackCount.incrementAndGet()
        when {
            outcome.throttled -> {
                resolverThrottledFlag.set(true)
                resolverErrorsCount.incrementAndGet()
                if (outcome.retryAfterSec > 0) {
                    Log.w(X_TAG, "FxTwitter Retry-After=${outcome.retryAfterSec}s")
                }
            }
            outcome.error -> resolverErrorsCount.incrementAndGet()
            outcome.ok -> {
                resolverOkCount.incrementAndGet()
                when {
                    outcome.item != null -> {
                        resolvedVideoCount.incrementAndGet()
                        XResolutionCacheStore.cache.putPositive(
                            ref.statusId,
                            outcome.item,
                            System.currentTimeMillis(),
                        )
                        if (!done) addResolvedItem(outcome.item, ref, viaQuery, surface, added)
                    }
                    outcome.negativeKind != null -> {
                        XResolutionCacheStore.markNegative(ref.statusId, outcome.negativeKind)
                        when (outcome.negativeKind) {
                            XStatusResolutionCache.NegativeKind.NON_VIDEO ->
                                nonVideoSkippedCount.incrementAndGet()
                            else -> notFoundCount.incrementAndGet()
                        }
                    }
                }
            }
        }
    }

    private suspend fun resolveOne(ref: XResolverPolicy.StatusRef): XResolveOutcome {
        var retriedAfterThrottle = false
        var fxTimedOut = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!hasResolveBudget()) return XResolveOutcome(fxTimedOut = fxTimedOut)
            val waitMs = (nextFxAllowedAt - System.currentTimeMillis()).coerceAtLeast(0L)
            if (waitMs > 0L) {
                val sleepMs = minOf(waitMs, 2_000L, remainingBudgetMs())
                if (sleepMs > 0L) delay(sleepMs)
                if (!hasResolveBudget()) return XResolveOutcome(fxTimedOut = fxTimedOut)
            }
            val now = System.currentTimeMillis()
            val timeouts = resolveTimeouts(now)
                ?: return XResolveOutcome(fxTimedOut = fxTimedOut)
            try {
                val body = httpGetString(
                    url = XDiscoveryPolicy.fxTwitterV2StatusUrl(ref.canonicalUrl),
                    accept = "application/json",
                    connectTimeoutMs = timeouts.first,
                    readTimeoutMs = timeouts.second,
                    userAgent = X_RESOLVER_UA,
                )
                currentCoroutineContext().ensureActive()
                val item = parseFxTwitterPost(body, ref.canonicalUrl)
                if (item != null) {
                    return XResolveOutcome(item = item, ok = true, fxTimedOut = fxTimedOut)
                }
                val kind = classifyFxNoVideo(body)
                if (kind == null) {
                    return tryVxFallback(ref, fxTimedOut)
                }
                return XResolveOutcome(
                    ok = true,
                    negativeKind = kind,
                    fxTimedOut = fxTimedOut,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: HttpStatusException) {
                when (e.status) {
                    429 -> {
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
                        if (!retriedAfterThrottle && remainingBudgetMs() > delayMs + 250L) {
                            retriedAfterThrottle = true
                            delay(delayMs)
                            continue
                        }
                        return XResolveOutcome(
                            throttled = true,
                            retryAfterSec = e.retryAfterSec,
                            fxTimedOut = fxTimedOut,
                        )
                    }
                    // Deleted/private/not-found single post: skip that ID only.
                    // Never degrade the shared resolver/platform circuit.
                    401, 403, 404, 410 -> return XResolveOutcome(
                        ok = true,
                        negativeKind = XResolverPolicy.negativeKindForStatus(e.status),
                        fxTimedOut = fxTimedOut,
                    )
                    else -> return tryVxFallback(ref, fxTimedOut)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (e.isHttpTimeout() || e is java.net.SocketTimeoutException) fxTimedOut = true
                return tryVxFallback(ref, fxTimedOut)
            }
        }
    }

    private fun classifyFxNoVideo(body: String): XStatusResolutionCache.NegativeKind? =
        try {
            val root = JSONObject(body)
            val code = root.optInt("code", 200)
            when {
                code == 401 || code == 403 -> XStatusResolutionCache.NegativeKind.PRIVATE
                code == 404 || code == 410 -> XStatusResolutionCache.NegativeKind.NOT_FOUND
                code in 200..299 -> {
                    if (root.has("status") || root.has("tweet")) {
                        XStatusResolutionCache.NegativeKind.NON_VIDEO
                    } else {
                        XStatusResolutionCache.NegativeKind.UNSUPPORTED
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            XStatusResolutionCache.NegativeKind.UNSUPPORTED
        }

    private fun classifyVxNoVideo(body: String): XStatusResolutionCache.NegativeKind {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return XStatusResolutionCache.NegativeKind.UNSUPPORTED
        return if (root.has("hasMedia") || root.has("mediaURLs") || root.has("media_extended")) {
            XStatusResolutionCache.NegativeKind.NON_VIDEO
        } else {
            XStatusResolutionCache.NegativeKind.UNSUPPORTED
        }
    }

    private suspend fun tryVxFallback(
        ref: XResolverPolicy.StatusRef,
        fxTimedOut: Boolean,
    ): XResolveOutcome {
        val now = System.currentTimeMillis()
        val timeouts = vxTimeouts(now)
            ?: return XResolveOutcome(
                error = true,
                fxTimedOut = fxTimedOut,
                vxFallbackUsed = false,
            )
        currentCoroutineContext().ensureActive()
        try {
            val body = httpGetString(
                url = XDiscoveryPolicy.vxTwitterStatusUrl(ref.statusId),
                accept = "application/json",
                connectTimeoutMs = timeouts.first,
                readTimeoutMs = timeouts.second,
                userAgent = X_RESOLVER_UA,
            )
            currentCoroutineContext().ensureActive()
            val item = parseVxTwitterPost(body, ref.canonicalUrl)
            if (item != null) {
                return XResolveOutcome(
                    item = item,
                    ok = true,
                    fxTimedOut = fxTimedOut,
                    vxFallbackUsed = true,
                )
            }
            return XResolveOutcome(
                ok = true,
                negativeKind = classifyVxNoVideo(body),
                fxTimedOut = fxTimedOut,
                vxFallbackUsed = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: HttpStatusException) {
            return when (e.status) {
                404, 410 -> XResolveOutcome(
                    ok = true,
                    negativeKind = XStatusResolutionCache.NegativeKind.NOT_FOUND,
                    fxTimedOut = fxTimedOut,
                    vxFallbackUsed = true,
                )
                401, 403 -> XResolveOutcome(
                    ok = true,
                    negativeKind = XStatusResolutionCache.NegativeKind.PRIVATE,
                    fxTimedOut = fxTimedOut,
                    vxFallbackUsed = true,
                )
                else -> XResolveOutcome(
                    error = true,
                    fxTimedOut = fxTimedOut,
                    vxFallbackUsed = true,
                )
            }
        } catch (e: Exception) {
            return XResolveOutcome(
                error = true,
                fxTimedOut = fxTimedOut || e.isHttpTimeout(),
                vxFallbackUsed = true,
            )
        }
    }

    suspend fun discoverViaBing(): Boolean {
        val bingQueries = queries.take(XDiscoveryPolicy.BING_MAX_QUERIES)
        val pagesOk = java.util.concurrent.atomic.AtomicInteger(0)
        val urlsFound = java.util.concurrent.atomic.AtomicInteger(0)
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val throttled = java.util.concurrent.atomic.AtomicBoolean(false)
        val challenged = java.util.concurrent.atomic.AtomicBoolean(false)
        val resolveJobs = java.util.Collections.synchronizedList(ArrayList<Deferred<Int>>())

        coroutineScope {
            val jobScope = this
            bingQueries.chunked(4).forEach { chunk ->
                if (done || resolveImpossible || searchDeadlineReached || deadlineReached ||
                    throttled.get() || challenged.get()
                ) {
                    return@coroutineScope
                }
                chunk.map { query ->
                    async {
                        for (page in 0 until XDiscoveryPolicy.BING_MAX_PAGES) {
                            if (done || resolveImpossible || searchDeadlineReached || deadlineReached ||
                                throttled.get() || challenged.get()
                            ) {
                                break
                            }
                            currentCoroutineContext().ensureActive()
                            val first = XDiscoveryPolicy.BING_PAGE_FIRSTS.getOrNull(page) ?: break
                            val timeouts = searchTimeouts(System.currentTimeMillis(), 3_000, 4_500)
                                ?: break
                            try {
                                val html = httpGetString(
                                    url = XDiscoveryPolicy.bingNewsUrl(query, first, mkt = mkt, cc = cc),
                                    accept = "text/html",
                                    connectTimeoutMs = timeouts.first,
                                    readTimeoutMs = timeouts.second,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                pagesOk.incrementAndGet()
                                val urls = extractTweetUrls(html)
                                if (urls.isEmpty()) {
                                    if (XDiscoveryPolicy.isSearchChallengePage(html)) {
                                        challenged.set(true)
                                        Log.w(X_TAG, "X bing news challenge page \"$query\" first=$first")
                                    }
                                    break
                                }
                                urlsFound.addAndGet(urls.size)
                                urlsFoundCount.addAndGet(urls.size)
                                resolveJobs += jobScope.async {
                                    resolve(urls, query, EndpointBudgetPolicy.X_BING_NEWS)
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                if (isThrottle(e)) {
                                    throttled.set(true)
                                    Log.w(X_TAG, "X bing news HTTP 429 \"$query\" first=$first")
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
            challenged = challenged.get(),
            hadError = errors.get() > 0,
            urlsFound = urlsFound.get(),
            produced = items.size,
        )
    }

    suspend fun discoverViaYahoo(): Boolean {
        val yahooQueries = queries.take(XDiscoveryPolicy.YAHOO_MAX_QUERIES)
        val throttled = java.util.concurrent.atomic.AtomicBoolean(false)
        val challenged = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val pagesOk = java.util.concurrent.atomic.AtomicInteger(0)
        val urlsFound = java.util.concurrent.atomic.AtomicInteger(0)
        val resolveJobs = java.util.Collections.synchronizedList(ArrayList<Deferred<Int>>())

        coroutineScope {
            val jobScope = this
            yahooQueries.chunked(3).forEach { chunk ->
                if (done || resolveImpossible || searchDeadlineReached || deadlineReached ||
                    throttled.get() || challenged.get()
                ) {
                    return@coroutineScope
                }
                chunk.map { query ->
                    async {
                        for (offset in XDiscoveryPolicy.YAHOO_PAGE_OFFSETS) {
                            if (done || resolveImpossible || searchDeadlineReached || deadlineReached ||
                                throttled.get() || challenged.get()
                            ) {
                                break
                            }
                            currentCoroutineContext().ensureActive()
                            val timeouts = searchTimeouts(System.currentTimeMillis(), 2_500, 4_500)
                                ?: break
                            try {
                                val html = httpGetString(
                                    url = XDiscoveryPolicy.yahooVideoUrl(query, offset = offset, vl = vl),
                                    accept = "text/html",
                                    connectTimeoutMs = timeouts.first,
                                    readTimeoutMs = timeouts.second,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                pagesOk.incrementAndGet()
                                val urls = extractTweetUrls(html)
                                // Do not break on an empty page: Yahoo sometimes
                                // returns 0 at b=1 then 30-60 at b=31/61.
                                if (urls.isEmpty()) {
                                    if (XDiscoveryPolicy.isSearchChallengePage(html)) {
                                        challenged.set(true)
                                        Log.w(X_TAG, "X yahoo video challenge page \"$query\" b=$offset")
                                        break
                                    }
                                    continue
                                }
                                urlsFound.addAndGet(urls.size)
                                urlsFoundCount.addAndGet(urls.size)
                                resolveJobs += jobScope.async {
                                    resolve(urls, query, EndpointBudgetPolicy.X_YAHOO_VIDEO)
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                if (isThrottle(e)) {
                                    throttled.set(true)
                                    Log.w(X_TAG, "X yahoo video HTTP 429 \"$query\" b=$offset")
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
            challenged = challenged.get(),
            hadError = errors.get() > 0,
            urlsFound = urlsFound.get(),
            produced = items.size,
        )
    }
}
