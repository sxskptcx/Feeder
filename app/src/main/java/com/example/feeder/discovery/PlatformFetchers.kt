package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.discovery.instagram.InstagramAuthenticatedSource
import com.example.feeder.discovery.instagram.InstagramCookiePolicy
import com.example.feeder.discovery.instagram.InstagramSessionStore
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
 *  - YouTube:   direct keyless InnerTube WEB `POST /youtubei/v1/search` (+ continuations).
 *  - X:         Bing News `site:x.com <q> video` (paginated) + Yahoo Video backup,
 *               every found tweet validated via FxTwitter (vxTwitter fallback on error).
 *  - Instagram: opt-in authenticated same-origin WebView search (cookies never copied
 *               to HTTP); LOGGED_OUT/EXPIRED states skip with zero network.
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

    /** Loads creator caches only (Reddit deck/index is lazy in RedditEngine). */
    fun initCreatorFetcher(context: android.content.Context) {
        CreatorFetcher.init(context.applicationContext)
    }

    // ------------------------------------------------------------------
    // YouTube — keyless InnerTube WEB primary + Yahoo/oEmbed fallback (client-side sort)
    // ------------------------------------------------------------------

    suspend fun fetchYouTube(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        popularityMix: Double = 0.5,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
        excludedUrls: Set<String> = emptySet(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val popularity = if (popularityMix.isFinite()) popularityMix.coerceIn(0.0, 1.0) else 0.5
        return try {
            val effective = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
            val searchTerms = effective.map { it.text.trim() }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .take(SourceQueryRouter.MAX_PER_SOURCE)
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
            val mkt = plan?.params?.get("mkt") ?: "en-US"
            val byQuery = LinkedHashMap<String, MutableList<FeedItem>>()
            val continuations = linkedMapOf<String, String>()
            val concurrency = FetchBudgetPolicy.concurrencyFor("YOUTUBE")
            var innerTubeOk = false
            var innerTubeError = false
            var innerTubeThrottled = false
            var innerTubeBlocked = false

            // Pass 1: InnerTube WEB page 1 across ALL planned queries so every
            // active menu topic gets fair representation (round-robin merged).
            // If the first chunk fails/times out entirely, InnerTube is tarpitting
            // (bot challenge): stop after one short chunk and switch to the
            // keyless Yahoo Video + oEmbed fallback rather than burning the whole
            // source budget waiting for 6.5 s timeouts per chunk.
            for ((chunkIndex, chunk) in searchTerms.chunked(6).withIndex()) {
                if (innerTubeBlocked) break
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                val chunkResults = coroutineScope {
                    chunk.map { query ->
                        async {
                            val budget = remainingBudgetMs(deadlineAtMs, 2_500L)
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
                                    Triple(query, emptyList<FeedItem>(), null)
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
                if (chunkIndex == 0 && byQuery.values.all { it.isEmpty() } &&
                    (innerTubeError || innerTubeThrottled ||
                        chunkResults.all { it.second.isEmpty() })
                ) {
                    innerTubeBlocked = true
                    Log.i(TAG, "YouTube InnerTube unavailable; switching to search-engine fallback")
                }
            }

            // Search-engine fallback for any queries InnerTube did not cover:
            // Yahoo Video HTML -> YouTube video id -> keyless oEmbed metadata.
            val missingQueries = searchTerms.filter { byQuery[it].isNullOrEmpty() }
            if (missingQueries.isNotEmpty() &&
                (deadlineAtMs == null || System.currentTimeMillis() + 1_500L < deadlineAtMs)
            ) {
                var fallbackItems = 0
                val fallbackSemaphore = Semaphore(8)
                coroutineScope {
                    missingQueries.map { query ->
                        async {
                            fallbackSemaphore.withPermit {
                                if (deadlineAtMs != null &&
                                    System.currentTimeMillis() + 1_000L >= deadlineAtMs
                                ) {
                                    return@withPermit
                                }
                                val budget = remainingBudgetMs(deadlineAtMs, 4_000L)
                                if (budget <= 0L) return@withPermit
                                val item = withTimeoutOrNull(budget) {
                                    fetchYoutubeSearchFallback(
                                        query = query,
                                        mkt = mkt,
                                        gl = gl,
                                        hl = hl,
                                        excludedUrls = excludedUrls,
                                        deadlineAtMs = deadlineAtMs,
                                    )
                                }
                                if (item != null) {
                                    synchronized(byQuery) {
                                        byQuery.getOrPut(query) { ArrayList() } +=
                                            tagDiscoveryQuery(listOf(item), query)
                                        fallbackItems++
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
                if (fallbackItems > 0) {
                    Log.i(TAG, "YouTube search-engine fallback produced $fallbackItems candidates")
                }
            }
            val usedSearchFallback = missingQueries.isNotEmpty() && byQuery.values.any { it.isNotEmpty() } &&
                !innerTubeOk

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
                when (sort) {
                    "view_count" -> list.sortedWith(
                        compareByDescending<FeedItem> { it.viewCount }.thenBy { it.pageUrl },
                    )
                    "upload_date" -> list.sortedWith(
                        compareByDescending<FeedItem> { it.publishedAt }.thenBy { it.pageUrl },
                    )
                    "relevance" -> list
                    else -> when {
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
                        "searchFallback=$usedSearchFallback blocked=$innerTubeBlocked, " +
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
                // Combine the Time Dial upload-date filter with the Format
                // Dial duration filter (previously uploadDate always overrode
                // duration and "long" had no actual duration filter).
                SourceFetchPlanPolicy.youtubeSearchFilterParams(uploadDate, duration)
                    ?.let { put("params", it) }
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

    /**
     * Keyless search-engine fallback for YouTube discovery when InnerTube is
     * blocked/tarpitting: Yahoo Video (Bing Videos second) returns canonical
     * youtube.com/watch ids and YouTube's public oEmbed supplies real
     * title/author/thumbnail metadata (no login, no API key).
     */
    private suspend fun fetchYoutubeSearchFallback(
        query: String,
        mkt: String,
        gl: String,
        hl: String,
        excludedUrls: Set<String>,
        deadlineAtMs: Long?,
    ): FeedItem? {
        val budget = remainingBudgetMs(deadlineAtMs, 4_000L)
        if (budget <= 0L) return null
        val connect = minOf(2_500, budget.toInt().coerceAtLeast(200))
        val read = minOf(4_000, budget.toInt().coerceAtLeast(200))
        val urls = listOf(
            // Direct YouTube results HTML is the most reliable keyless fallback:
            // it returns query-specific video ids even when InnerTube tarpits
            // and when search engines degrade to generic/duplicate links.
            "https://www.youtube.com/results?search_query=" + query.encodeQuery() +
                "&hl=$hl&gl=${gl.ifBlank { "US" }}",
            "https://video.search.yahoo.com/search/video?p=" +
                ("youtube $query").encodeQuery(),
            "https://www.bing.com/videos/search?q=" +
                ("youtube $query").encodeQuery() +
                "&first=1&setlang=$mkt&cc=${gl.ifBlank { "US" }}&mkt=$mkt",
        )
        for (searchUrl in urls) {
            if (deadlineAtMs != null && System.currentTimeMillis() + 500L >= deadlineAtMs) break
            val html = try {
                if (searchUrl.startsWith("https://video.search.yahoo.com")) {
                    httpGetYahooString(
                        url = searchUrl,
                        accept = "text/html",
                        connectTimeoutMs = connect,
                        readTimeoutMs = read,
                        userAgent = DESKTOP_SEARCH_UA,
                    )
                } else {
                    httpGetString(
                        url = searchUrl,
                        accept = "text/html",
                        connectTimeoutMs = connect,
                        readTimeoutMs = read,
                        userAgent = DESKTOP_SEARCH_UA,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
            val ids = extractYouTubeVideoIds(html, limit = 12)
                .filter { id -> "https://www.youtube.com/watch?v=$id" !in excludedUrls }
            for (id in ids.take(5)) {
                if (deadlineAtMs != null && System.currentTimeMillis() + 400L >= deadlineAtMs) return null
                try {
                    val oembed = httpGetString(
                        url = "https://www.youtube.com/oembed?format=json&url=" +
                            ("https://www.youtube.com/watch?v=$id").encodeQuery(),
                        accept = "application/json",
                        connectTimeoutMs = 1_500,
                        readTimeoutMs = 2_000,
                    )
                    parseYouTubeOEmbed(oembed, id)?.let { return it }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Try the next id.
                }
            }
            // No usable metadata from this engine: try the next engine too.
        }
        return null
    }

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
            maxVariants = maxOf(XDiscoveryPolicy.BING_MAX_QUERIES, planned.size).coerceAtMost(24),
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
        val byQuery = run.items.values
            .groupBy { QueryHistoryCodec.normalizedKey(it.discoveryQuery) }
            .values
            .map { it.shuffled(Random) }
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
        excludedUrls: Set<String> = emptySet(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val session = InstagramSessionStore.current
        if (!InstagramCookiePolicy.shouldFetch(session.state)) {
            // Opt-in session gate: zero network, zero timeouts, no dead-wall probing.
            Log.i(TAG, "Instagram skipped: state=${session.state.name} (opt-in login required)")
            return emptyList()
        }
        val cooldownBefore = InstagramAuthenticatedSource.cooldownRemainingMs()
        if (cooldownBefore > 0L) {
            telemetry.throttled("Instagram 429 cooldown")
            Log.i(TAG, "Instagram skipped: 429 cooldown remainingMs=$cooldownBefore")
            return emptyList()
        }
        if (!InstagramAuthenticatedSource.validate()) {
            Log.i(TAG, "Instagram skipped: session validation rejected")
            return emptyList()
        }
        val effective = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
        val searchTerms = effective.map { it.text.trim() }
            .filter { isSearchableQuery(it) }
            .distinctBy { it.lowercase() }
            .take(SourceQueryRouter.MAX_PER_SOURCE)
        if (searchTerms.isEmpty()) {
            Log.i(TAG, "Instagram skipped: query-only discovery needs queries")
            return emptyList()
        }
        telemetry.queriesSent(searchTerms)
        val items = try {
            InstagramAuthenticatedSource.fetch(
                queries = searchTerms,
                limit = limit,
                deadlineAtMs = deadlineAtMs,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Instagram authenticated discovery failed: ${error.javaClass.simpleName}")
            emptyList()
        }
        if (InstagramAuthenticatedSource.cooldownRemainingMs() > 0L) {
            telemetry.throttled("Instagram 429 cooldown")
        }
        val fresh = items.filterNot { it.pageUrl in excludedUrls }
        val reelCount = fresh.count { it.pageUrl.contains("/reel/") }
        Log.i(
            TAG,
            "Instagram auth discovered ${fresh.size} candidates ($reelCount /reel/, " +
                "${fresh.size - reelCount} /p/; queries=${searchTerms.joinToString(" | ")})",
        )
        return fresh
    }

    private fun remainingBudgetMs(deadlineAtMs: Long?, capMs: Long): Long =
        deadlineAtMs?.let { (it - System.currentTimeMillis()).coerceIn(0L, capMs) } ?: capMs
}

// ----------------------------------------------------------------------
// X discovery run: query-only Bing News + Yahoo Video -> FxTwitter validation
// ----------------------------------------------------------------------

private const val X_TAG = "PlatformFetchers"
private const val X_FX_GLOBAL_CONCURRENCY = 12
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
    /** Spread resolution across queries so one query cannot starve the fan-out. */
    private val queryResolveAllocations = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    /** Adaptive bounded per-query allocation while filling the X quota. */
    private val perQueryResolveCap = XDiscoveryPolicy.perQueryResolveCap(maxResolves, queries.size)
    /** Limit concurrent VX hedges so one 429 burst cannot fan out into 12 429s. */
    private val vxHedgeSemaphore = Semaphore(2)

    private companion object {
        /** Shared across runs so each refill does not re-hammer a throttled VX. */
        val vxThrottleCircuit = XResolverPolicy.VxThrottleCircuit()
    }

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
    private val hedgeStartsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val hedgeVxWinsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val fxWinsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val fxLatencies = java.util.Collections.synchronizedList(ArrayList<Long>())
    private val vxLatencies = java.util.Collections.synchronizedList(ArrayList<Long>())
    private val searchLatencies = java.util.Collections.synchronizedList(ArrayList<Long>())
    private val resolverThrottledFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var nextFxAllowedAt: Long = 0L
    private val surfaceCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>().apply {
        put(EndpointBudgetPolicy.X_BING_NEWS, java.util.concurrent.atomic.AtomicInteger(0))
        put(EndpointBudgetPolicy.X_YAHOO_VIDEO, java.util.concurrent.atomic.AtomicInteger(0))
    }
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
        get() = XDiscoveryPolicy.isResolveImpossible(
            throttled = resolverThrottled,
            deadlineReached = deadlineReached,
            resolverRequests = resolverRequests,
            resolverOk = resolverOk,
            resolverErrors = resolverErrors,
        )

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
            fxLatency = XDiscoveryPolicy.LatencyHistogram.from(
                synchronized(fxLatencies) { fxLatencies.toList() },
            ),
            vxLatency = XDiscoveryPolicy.LatencyHistogram.from(
                synchronized(vxLatencies) { vxLatencies.toList() },
            ),
            searchLatency = XDiscoveryPolicy.LatencyHistogram.from(
                synchronized(searchLatencies) { searchLatencies.toList() },
            ),
            hedgeStarts = hedgeStartsCount.get(),
            hedgeVxWins = hedgeVxWinsCount.get(),
            fxWins = fxWinsCount.get(),
            surfaceItems = surfaceItems,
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
        val hedgeStarted: Boolean = false,
        val fxWon: Boolean = false,
        val vxWon: Boolean = false,
    )

    private fun isThrottle(error: Throwable): Boolean =
        (error as? HttpStatusException)?.status == 429 ||
            error.message?.contains("HTTP 429") == true

    private fun remainingBudgetMs(): Long =
        deadlineAtMs?.let { (it - System.currentTimeMillis()).coerceAtLeast(0L) } ?: Long.MAX_VALUE

    private fun hasResolveBudget(): Boolean =
        remainingBudgetMs() >= XDiscoveryPolicy.MIN_RESOLVE_BUDGET_MS

    private fun resolveTimeouts(nowMs: Long): Pair<Int, Int>? =
        XResolverPolicy.fxRequestTimeouts(
            X_RESOLVE_CONNECT_TIMEOUT_MS,
            X_RESOLVE_READ_TIMEOUT_MS,
            deadlineAtMs,
            nowMs,
        )

    private fun vxTimeouts(nowMs: Long): Pair<Int, Int>? =
        XResolverPolicy.vxRequestTimeouts(
            X_VX_CONNECT_TIMEOUT_MS,
            X_VX_READ_TIMEOUT_MS,
            deadlineAtMs,
            nowMs,
        )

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
        val queryKey = viaQuery?.trim()?.lowercase().orEmpty()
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
        // Under-quota X keeps resolving past the first video per query (bounded
        // by the adaptive per-query cap) so small/single-topic query slices can
        // still fill the 8-10 target instead of stopping at one card/query.
        for (ref in fresh) {
            currentCoroutineContext().ensureActive()
            if (done || resolveImpossible || deadlineReached || !hasResolveBudget()) break
            if (!claimResolveAttempt(queryKey, surface)) break
            val outcome = fxSemaphore.withPermit {
                currentCoroutineContext().ensureActive()
                if (done || resolveImpossible || deadlineReached || !hasResolveBudget()) {
                    return@withPermit null
                }
                resolveOne(ref)
            } ?: break
            applyOutcome(outcome, ref, viaQuery, surface, added)
        }
        return added.get()
    }

    /** Atomically claims one resolver attempt under all global/query/surface caps. */
    @Synchronized
    private fun claimResolveAttempt(
        queryKey: String,
        surface: String,
    ): Boolean {
        if (done || items.size >= limit) return false
        if (resolverRequestsCount.get() >= maxResolves) return false
        if (resolveSlotAllocations.get() >= maxResolves) return false
        val surfaces = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.size.coerceAtLeast(1)
        val perSurfaceCap = ((maxResolves + surfaces - 1) / surfaces).coerceAtLeast(1)
        val spend = surfaceResolveSpend.getOrPut(surface) {
            java.util.concurrent.atomic.AtomicInteger(0)
        }
        if (spend.get() >= perSurfaceCap) return false
        val queryUsed = if (queryKey.isNotEmpty()) {
            queryResolveAllocations.getOrPut(queryKey) {
                java.util.concurrent.atomic.AtomicInteger(0)
            }
        } else {
            null
        }
        if (queryUsed != null && queryUsed.get() >= perQueryResolveCap) return false
        spend.incrementAndGet()
        queryUsed?.incrementAndGet()
        resolveSlotAllocations.incrementAndGet()
        resolverRequestsCount.incrementAndGet()
        return true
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
        if (outcome.hedgeStarted) hedgeStartsCount.incrementAndGet()
        if (outcome.vxWon && outcome.item != null) hedgeVxWinsCount.incrementAndGet()
        if (outcome.fxWon && outcome.item != null) fxWinsCount.incrementAndGet()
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
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!hasResolveBudget()) return XResolveOutcome()
            val waitMs = (nextFxAllowedAt - System.currentTimeMillis()).coerceAtLeast(0L)
            if (waitMs > 0L) {
                val sleepMs = minOf(waitMs, 2_000L, remainingBudgetMs())
                if (sleepMs > 0L) delay(sleepMs)
                if (!hasResolveBudget()) return XResolveOutcome()
            }
            val now = System.currentTimeMillis()
            val timeouts = resolveTimeouts(now) ?: return XResolveOutcome()
            val race = if (!vxThrottleCircuit.isBlocked(now)) {
                XResolverPolicy.hedgeRace(
                    hedgeDelayMs = XResolverPolicy.HEDGE_DELAY_MS,
                    fx = { fxOnce(ref, timeouts) },
                    vx = { vxOnce(ref) },
                )
            } else {
                val direct = fxOnce(ref, timeouts)
                XResolverPolicy.HedgeOutcome(
                    result = direct,
                    fxWon = direct is XResolverPolicy.AttemptResult.Video,
                )
            }
            when (val result = race.result) {
                is XResolverPolicy.AttemptResult.Video -> return XResolveOutcome(
                    item = result.item,
                    ok = true,
                    vxFallbackUsed = race.vxUsed,
                    hedgeStarted = race.hedgeStarted,
                    fxWon = race.fxWon,
                    vxWon = race.vxWon,
                )
                is XResolverPolicy.AttemptResult.Negative -> return XResolveOutcome(
                    ok = true,
                    negativeKind = result.kind,
                    vxFallbackUsed = race.vxUsed,
                    hedgeStarted = race.hedgeStarted,
                )
                is XResolverPolicy.AttemptResult.Throttled -> {
                    val delayMs = if (result.retryAfterSec > 0L) {
                        (result.retryAfterSec * 1000L).coerceAtMost(2_000L)
                    } else {
                        1_000L
                    }
                    nextFxAllowedAt = maxOf(
                        nextFxAllowedAt,
                        System.currentTimeMillis() + delayMs,
                    )
                    Log.w(
                        X_TAG,
                        "FxTwitter rate-limited (HTTP 429, retryAfter=${result.retryAfterSec}s, " +
                            "wait=${delayMs}ms, retry=${!retriedAfterThrottle})",
                    )
                    if (!retriedAfterThrottle && remainingBudgetMs() > delayMs + 250L) {
                        retriedAfterThrottle = true
                        delay(delayMs)
                        continue
                    }
                    return XResolveOutcome(
                        throttled = true,
                        retryAfterSec = result.retryAfterSec,
                        hedgeStarted = race.hedgeStarted,
                        vxFallbackUsed = race.vxUsed,
                    )
                }
                is XResolverPolicy.AttemptResult.Failed -> return XResolveOutcome(
                    error = true,
                    fxTimedOut = result.timedOut,
                    vxFallbackUsed = race.vxUsed,
                    hedgeStarted = race.hedgeStarted,
                )
            }
        }
    }

    /** One FxTwitter attempt (media-capable primary, includes viewCount). */
    private suspend fun fxOnce(
        ref: XResolverPolicy.StatusRef,
        timeouts: Pair<Int, Int>,
    ): XResolverPolicy.AttemptResult {
        val startedNanos = System.nanoTime()
        try {
            val body = httpGetString(
                url = XDiscoveryPolicy.fxTwitterV2StatusUrl(ref.canonicalUrl),
                accept = "application/json",
                connectTimeoutMs = timeouts.first,
                readTimeoutMs = timeouts.second,
                userAgent = FEEDER_HTTP_USER_AGENT,
            )
            currentCoroutineContext().ensureActive()
            val item = parseFxTwitterPost(body, ref.canonicalUrl)
            if (item != null) return XResolverPolicy.AttemptResult.Video(item)
            val kind = classifyFxNoVideo(body)
                ?: return XResolverPolicy.AttemptResult.Failed(timedOut = false)
            return XResolverPolicy.AttemptResult.Negative(kind)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: HttpStatusException) {
            return when (e.status) {
                401, 403, 404, 410 -> XResolverPolicy.AttemptResult.Negative(
                    XResolverPolicy.negativeKindForStatus(e.status)
                        ?: XStatusResolutionCache.NegativeKind.UNSUPPORTED,
                )
                429 -> XResolverPolicy.AttemptResult.Throttled(e.retryAfterSec)
                else -> XResolverPolicy.AttemptResult.Failed(timedOut = false)
            }
        } catch (e: Exception) {
            return XResolverPolicy.AttemptResult.Failed(
                timedOut = e.isHttpTimeout() || e is java.net.SocketTimeoutException,
            )
        } finally {
            val elapsed = ((System.nanoTime() - startedNanos).coerceAtLeast(0L) / 1_000_000L)
            fxLatencies.add(elapsed)
        }
    }

    /** One vxTwitter attempt (fast hedge/fallback; no viewCount metadata). */
    private suspend fun vxOnce(ref: XResolverPolicy.StatusRef): XResolverPolicy.AttemptResult {
        if (vxThrottleCircuit.isBlocked(System.currentTimeMillis())) {
            return XResolverPolicy.AttemptResult.Failed(timedOut = false)
        }
        return vxHedgeSemaphore.withPermit {
            if (vxThrottleCircuit.isBlocked(System.currentTimeMillis())) {
                return@withPermit XResolverPolicy.AttemptResult.Failed(timedOut = false)
            }
            val now = System.currentTimeMillis()
            val timeouts = vxTimeouts(now)
                ?: return@withPermit XResolverPolicy.AttemptResult.Failed(timedOut = true)
            val startedNanos = System.nanoTime()
            try {
                val body = httpGetString(
                    url = XDiscoveryPolicy.vxTwitterStatusUrl(ref.statusId),
                    accept = "application/json",
                    connectTimeoutMs = timeouts.first,
                    readTimeoutMs = timeouts.second,
                    userAgent = FEEDER_HTTP_USER_AGENT,
                )
                currentCoroutineContext().ensureActive()
                val item = parseVxTwitterPost(body, ref.canonicalUrl)
                if (item != null) {
                    XResolverPolicy.AttemptResult.Video(item)
                } else {
                    XResolverPolicy.AttemptResult.Negative(classifyVxNoVideo(body))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: HttpStatusException) {
                when (e.status) {
                    404, 410 -> XResolverPolicy.AttemptResult.Negative(
                        XStatusResolutionCache.NegativeKind.NOT_FOUND,
                    )
                    401, 403 -> XResolverPolicy.AttemptResult.Negative(
                        XStatusResolutionCache.NegativeKind.PRIVATE,
                    )
                    429 -> {
                        val nowMs = System.currentTimeMillis()
                        val until = vxThrottleCircuit.recordThrottle(nowMs)
                        Log.w(
                            X_TAG,
                            "vxTwitter HTTP 429; pausing further VX hedges for " +
                                "${(until - nowMs).coerceAtLeast(0L) / 1000L}s",
                        )
                        XResolverPolicy.AttemptResult.Throttled(e.retryAfterSec)
                    }
                    else -> XResolverPolicy.AttemptResult.Failed(timedOut = false)
                }
            } catch (e: Exception) {
                XResolverPolicy.AttemptResult.Failed(
                    timedOut = e.isHttpTimeout() || e is java.net.SocketTimeoutException,
                )
            } finally {
                val elapsed = ((System.nanoTime() - startedNanos).coerceAtLeast(0L) / 1_000_000L)
                vxLatencies.add(elapsed)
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

    suspend fun discoverViaBing(): Boolean {
        val bingQueries = queries.take(maxOf(XDiscoveryPolicy.BING_MAX_QUERIES, queries.size).coerceAtMost(24))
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
                                val searchStartedNanos = System.nanoTime()
                                val html = try {
                                    httpGetString(
                                        url = XDiscoveryPolicy.bingNewsUrl(query, first, mkt = mkt, cc = cc),
                                        accept = "text/html",
                                        connectTimeoutMs = timeouts.first,
                                        readTimeoutMs = timeouts.second,
                                        userAgent = DESKTOP_SEARCH_UA,
                                    )
                                } finally {
                                    searchLatencies.add(
                                        ((System.nanoTime() - searchStartedNanos).coerceAtLeast(0L) / 1_000_000L),
                                    )
                                }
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
            produced = surfaceCounts[EndpointBudgetPolicy.X_BING_NEWS]?.get() ?: 0,
        )
    }

    suspend fun discoverViaYahoo(): Boolean {
        val yahooQueries = queries.take(maxOf(XDiscoveryPolicy.YAHOO_MAX_QUERIES, queries.size).coerceAtMost(24))
        val throttled = java.util.concurrent.atomic.AtomicBoolean(false)
        val challenged = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val pagesOk = java.util.concurrent.atomic.AtomicInteger(0)
        val urlsFound = java.util.concurrent.atomic.AtomicInteger(0)
        val resolveJobs = java.util.Collections.synchronizedList(ArrayList<Deferred<Int>>())

        coroutineScope {
            val jobScope = this
            yahooQueries.chunked(4).forEach { chunk ->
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
                                val searchStartedNanos = System.nanoTime()
                                val html = try {
                                    httpGetYahooString(
                                        url = XDiscoveryPolicy.yahooVideoUrl(query, offset = offset, vl = vl),
                                        accept = "text/html",
                                        connectTimeoutMs = timeouts.first,
                                        readTimeoutMs = timeouts.second,
                                        userAgent = DESKTOP_SEARCH_UA,
                                        allowProxy = true,
                                    )
                                } finally {
                                    searchLatencies.add(
                                        ((System.nanoTime() - searchStartedNanos).coerceAtLeast(0L) / 1_000_000L),
                                    )
                                }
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
            produced = surfaceCounts[EndpointBudgetPolicy.X_YAHOO_VIDEO]?.get() ?: 0,
        )
    }
}
