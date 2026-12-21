package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.ai.EmbeddingService
import com.example.feeder.feed.StreamResolver
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
 * Live-verified surfaces (Galaxy Z Fold 6):
 *  - YouTube:   direct keyless InnerTube WEB `POST /youtubei/v1/search` (+ continuations)
 *               with live Piped/Invidious fallbacks.
 *  - Reddit:    PullPush global search `?title=<q>&size=25` (no `sort=score`),
 *               with Yahoo Video -> Arctic Shift `/api/posts/ids` video-verified backup.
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
    private fun interleaveBuckets(
        buckets: List<List<FeedItem>>,
        limit: Int,
    ): List<FeedItem> {
        if (limit <= 0 || buckets.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, FeedItem>(minOf(limit, 128))
        val maxLen = buckets.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            if (out.size >= limit) break
            for (bucket in buckets) {
                if (out.size >= limit) break
                val item = bucket.getOrNull(i) ?: continue
                out.putIfAbsent(item.pageUrl, item)
            }
        }
        return out.values.take(limit)
    }

    /** Optional persistent negative cache of known non-video X tweet IDs. */
    fun initNonVideoCache(context: android.content.Context) {
        XNonVideoCache.init(context)
    }

    @Volatile
    private var appContext: android.content.Context? = null

    @Volatile
    private var subredditCache: SubredditMatchCache? = null

    @Volatile
    private var embeddingService: EmbeddingService? = null

    private val embedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Loads the bundled subreddit index + match cache (no network, no login). */
    fun initSubredditMatcher(context: android.content.Context) {
        val app = context.applicationContext
        appContext = app
        SubredditIndex.init(app)
        if (subredditCache == null) subredditCache = SubredditMatchCache(app)
        CreatorFetcher.init(app)
    }

    /** Reuses the installed MiniLM embedder when present; null = lexical only. */
    private suspend fun embedSubreddits(texts: List<String>): List<FloatArray>? {
        val ctx = appContext ?: return null
        val service = embeddingService ?: synchronized(this) {
            embeddingService ?: EmbeddingService.getInstance(
                ctx,
                FeedStorage.getInstance(ctx, embedScope),
            ).also { embeddingService = it }
        }
        return service.embedTexts(texts)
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
    // Reddit — bundled popular-subreddit index + Arctic Shift is PRIMARY.
    // The index is generated at dev time from the public Arctic Shift
    // subreddit metadata API (never scraped from www.reddit.com on phones).
    // Backup: Yahoo Video `reddit video <q>` -> Arctic Shift `/api/posts/ids`
    //         + capped-timeout PullPush ONLY when a menu item has no strong
    //         subreddit match or Arctic Shift fails.
    // ------------------------------------------------------------------

    private val REDDIT_STOP_WORDS = setOf(
        "the", "a", "an", "of", "for", "and", "or", "in", "on", "to", "at",
        "my", "your", "our", "with", "about",
    )

    /**
     * Short entity keyword for the backup surfaces, using structured
     * menuItem/subcategory fields instead of blindly truncating to one word.
     */
    private fun redditSearchTerm(query: QueryMixPolicy.Query): String {
        val base = query.menuSubcategory.trim()
            .ifEmpty { query.menuItem.trim() }
            .ifEmpty { query.text.trim() }
        val words = base.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return ""
        if (words.size <= 3) return words.joinToString(" ")
        val meaningful = words.filter { it.lowercase() !in REDDIT_STOP_WORDS }
        val chosen = if (meaningful.isNotEmpty()) meaningful else words
        return chosen.take(3).joinToString(" ")
    }

    private data class RedditSubGroup(
        val query: QueryMixPolicy.Query,
        val label: String,
        val entries: List<SubredditEntry>,
    )

    private data class RedditArcticResult(
        val buckets: List<List<FeedItem>>,
        val produced: Int,
        val outcome: EndpointBudgetPolicy.Outcome,
    )

    private suspend fun resolveRedditGroups(
        effective: List<QueryMixPolicy.Query>,
    ): List<RedditSubGroup> {
        if (!SubredditIndex.isLoaded()) return emptyList()
        val entries = SubredditIndex.entries()
        if (entries.isEmpty()) return emptyList()
        val validNames = entries.mapTo(HashSet()) { it.name.lowercase() }
        val cache = subredditCache
        val version = SubredditIndex.cacheVersion()
        val used = HashSet<String>()
        val seenKeys = HashSet<String>()
        val groups = ArrayList<RedditSubGroup>()
        for (query in effective) {
            val itemText = query.menuItem.trim().ifEmpty { query.text.trim() }
            if (itemText.isBlank()) continue
            val target = SubredditMenuTarget(
                itemText = itemText,
                subcategory = query.menuSubcategory.trim(),
            )
            if (!seenKeys.add(target.cacheKey)) continue
            val cached = cache?.get(version, target.cacheKey, validNames)
            val matches: List<SubredditEntry>
            if (cached != null) {
                matches = cached
                    .filter { used.add(it.name.lowercase()) }
                    .take(SubredditMatcher.DEFAULT_PER_ITEM)
            } else {
                val scored = SubredditMatcher.match(
                    entries = entries,
                    target = target,
                    limit = SubredditMatcher.MAX_PER_ITEM,
                    embedder = ::embedSubreddits,
                )
                val chosen = scored.map { it.entry }
                if (chosen.isNotEmpty()) cache?.put(version, target.cacheKey, chosen)
                matches = chosen
                    .filter { used.add(it.name.lowercase()) }
                    .take(SubredditMatcher.DEFAULT_PER_ITEM)
            }
            Log.i(
                TAG,
                "Reddit subreddit match: $itemText -> " +
                    if (matches.isEmpty()) "[] (no strong match)"
                    else matches.joinToString(prefix = "[", postfix = "]") { "r/${it.name}" },
            )
            if (matches.isNotEmpty()) groups += RedditSubGroup(query, itemText, matches)
        }
        return groups
    }

    private suspend fun fetchArcticShiftPage(
        url: String,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        throttled: AtomicBoolean,
    ): String? {
        var attempt = 0
        while (attempt < 2) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) return null
            val timeouts = FetchBudgetPolicy.requestTimeouts(
                connectTimeoutMs = 3_000,
                readTimeoutMs = 6_000,
                deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                nowMs = System.currentTimeMillis(),
            )
            if (timeouts.second < 600) return null
            try {
                return httpGetString(
                    url = url,
                    accept = "application/json",
                    connectTimeoutMs = timeouts.first,
                    readTimeoutMs = timeouts.second,
                    userAgent = X_RESOLVER_UA,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: HttpStatusException) {
                if (error.status != 429) throw error
                throttled.set(true)
                telemetry.throttled("Arctic Shift HTTP 429")
                val waitMs = if (error.retryAfterSec > 0) {
                    (error.retryAfterSec * 1000L).coerceAtMost(2_000L)
                } else {
                    1_000L
                }
                Log.w(TAG, "Reddit ArcticShift 429 retryAfter=${error.retryAfterSec}s wait=${waitMs}ms")
                attempt++
                if (attempt >= 2) throw error
                delay(waitMs)
            }
        }
        return null
    }

    private suspend fun fetchRedditViaArcticShift(
        groups: List<RedditSubGroup>,
        limit: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        cutoffEpochMs: Long = 0L,
    ): RedditArcticResult {
        if (groups.isEmpty() || limit <= 0) {
            return RedditArcticResult(emptyList(), 0, EndpointBudgetPolicy.Outcome.EMPTY)
        }
        val perItemTarget = ((limit.toDouble() / groups.size.coerceAtLeast(1)).toInt() + 4)
            .coerceAtLeast(5)
        val maxPages = 3
        val semaphore = Semaphore(3)
        val hadError = AtomicBoolean(false)
        val throttled = AtomicBoolean(false)
        val producedTotal = java.util.concurrent.atomic.AtomicInteger(0)
        val groupItems = Array(groups.size) { ConcurrentHashMap<String, FeedItem>() }
        coroutineScope {
            val jobs = ArrayList<Deferred<Unit>>()
            for ((groupIndex, group) in groups.withIndex()) {
                for (sub in group.entries) {
                    jobs += async {
                        semaphore.withPermit {
                            var before: Long? = null
                            for (page in 1..maxPages) {
                                if (deadlineAtMs != null &&
                                    System.currentTimeMillis() >= deadlineAtMs
                                ) break
                                if (groupItems[groupIndex].size >= perItemTarget) break
                                val url = buildString {
                                    append("https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=")
                                    append(sub.name.encodeQuery())
                                    append("&limit=25&sort=desc")
                                    if (cutoffEpochMs > 0L) append("&after=").append(cutoffEpochMs / 1000L)
                                    if (before != null) append("&before=$before")
                                }
                                val started = System.currentTimeMillis()
                                val body = try {
                                    fetchArcticShiftPage(url, deadlineAtMs, telemetry, throttled)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    hadError.set(true)
                                    if (classifyHttpOutcome(error) == EndpointBudgetPolicy.Outcome.THROTTLE) {
                                        throttled.set(true)
                                    }
                                    Log.w(
                                        TAG,
                                        "Reddit ArcticShift r/${sub.name} page=$page failed " +
                                            "(${error.message})",
                                    )
                                    break
                                }
                                if (body == null) break
                                val latency = (System.currentTimeMillis() - started).coerceAtLeast(0)
                                val rawCount = runCatching {
                                    JSONObject(body).optJSONArray("data")?.length() ?: 0
                                }.getOrDefault(0)
                                val parsed = parseArcticShiftPosts(body)
                                val tagged = tagDiscoveryQuery(parsed, group.query.text)
                                var added = 0
                                for (item in tagged) {
                                    if (groupItems[groupIndex].putIfAbsent(item.pageUrl, item) == null) {
                                        added++
                                    }
                                }
                                if (added > 0) producedTotal.addAndGet(added)
                                Log.i(
                                    TAG,
                                    "Reddit ArcticShift r/${sub.name} page=$page raw=$rawCount " +
                                        "videos=${parsed.size} added=$added latency=${latency}ms " +
                                        "before=${before ?: "-"}",
                                )
                                val oldest = oldestArcticShiftCreatedUtc(body)
                                if (oldest == null || oldest == before) break
                                before = oldest
                            }
                        }
                    }
                }
            }
            jobs.awaitAll()
        }
        val buckets = groupItems.map { map ->
            map.values.toList().shuffled(Random)
        }.filter { it.isNotEmpty() }
        val outcome = when {
            producedTotal.get() > 0 -> EndpointBudgetPolicy.Outcome.SUCCESS
            throttled.get() -> EndpointBudgetPolicy.Outcome.THROTTLE
            hadError.get() -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        return RedditArcticResult(buckets, producedTotal.get(), outcome)
    }

    private suspend fun fetchRedditViaGlobalBackup(
        searchTerms: List<String>,
        limit: Int,
        vl: String,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): Pair<List<List<FeedItem>>, EndpointBudgetPolicy.Outcome?> {
        if (limit <= 0 || searchTerms.isEmpty()) return emptyList<List<FeedItem>>() to null
        var pullpushOutcome: EndpointBudgetPolicy.Outcome? = null
        val (pullpushBuckets, yahooBuckets) = coroutineScope {
            val ppDeferred = async {
                val buckets = ArrayList<List<FeedItem>>()
                for ((index, query) in searchTerms.take(2).withIndex()) {
                    if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                    val timeouts = FetchBudgetPolicy.requestTimeouts(
                        connectTimeoutMs = 3_000,
                        readTimeoutMs = 8_000,
                        deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                        nowMs = System.currentTimeMillis(),
                    )
                    if (timeouts.second < 1_000) break
                    try {
                        val body = httpGetString(
                            url = "https://api.pullpush.io/reddit/search/submission/?title=" +
                                query.encodeQuery() + "&size=15",
                            accept = "application/json",
                            connectTimeoutMs = timeouts.first,
                            readTimeoutMs = timeouts.second,
                            userAgent = X_RESOLVER_UA,
                        )
                        val items = tagDiscoveryQuery(parseArcticShiftPosts(body), query)
                        if (items.isNotEmpty()) {
                            pullpushOutcome = EndpointBudgetPolicy.Outcome.SUCCESS
                            buckets += items.shuffled(Random)
                        } else if (pullpushOutcome == null) {
                            pullpushOutcome = EndpointBudgetPolicy.Outcome.EMPTY
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "Reddit PullPush \"$query\" failed (${error.message})")
                        val errOutcome = classifyHttpOutcome(error)
                        if (pullpushOutcome != EndpointBudgetPolicy.Outcome.SUCCESS) {
                            pullpushOutcome = errOutcome
                        }
                        if (error.isHttpThrottle()) {
                            telemetry.throttled(error.message.orEmpty())
                            break
                        }
                        if (error.isHttpTimeout()) break
                    }
                    if (index == 0) {
                        paceIfNeeded(
                            buckets.sumOf { it.size },
                            limit,
                            baseMs = 400L,
                            jitterMs = 200L,
                            deadlineAtMs = deadlineAtMs,
                        )
                    }
                }
                buckets
            }
            val backupDeferred = async {
                fetchRedditViaYahooAndArcticShift(
                    queries = searchTerms,
                    limit = limit,
                    vl = vl,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                )
            }
            val ppResult = withTimeoutOrNull(5_500L) { ppDeferred.await() }
            if (ppResult == null) {
                ppDeferred.cancel()
                if (pullpushOutcome == null) {
                    pullpushOutcome = EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                }
            }
            (ppResult ?: emptyList()) to backupDeferred.await()
        }
        return (pullpushBuckets + yahooBuckets) to pullpushOutcome
    }

    /**
     * Keyless fallback when Arctic Shift is unavailable: official Reddit
     * subreddit embed pages (`embed.reddit.com/r/<sub>/?embed=true`) contain
     * the recent posts with player/v.redd.it metadata. Uses ONLY the bundled
     * matched subreddits; never touches accounts/handles or reddit.com JSON.
     */
    private suspend fun fetchRedditViaEmbedFeeds(
        groups: List<RedditSubGroup>,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): Pair<List<List<FeedItem>>, EndpointBudgetPolicy.Outcome?> {
        if (groups.isEmpty()) return emptyList<List<FeedItem>>() to null
        val produced = java.util.concurrent.atomic.AtomicInteger(0)
        val hadError = AtomicBoolean(false)
        val perGroup = Array(groups.size) { ConcurrentHashMap<String, FeedItem>() }
        val semaphore = Semaphore(4)
        coroutineScope {
            val jobs = ArrayList<Deferred<Unit>>()
            for ((groupIndex, group) in groups.withIndex()) {
                for (sub in group.entries) {
                    jobs += async {
                        semaphore.withPermit {
                            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) {
                                return@withPermit
                            }
                            val timeouts = FetchBudgetPolicy.requestTimeouts(
                                connectTimeoutMs = 3_000,
                                readTimeoutMs = 6_000,
                                deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                                nowMs = System.currentTimeMillis(),
                            )
                            if (timeouts.second < 800) return@withPermit
                            val started = System.currentTimeMillis()
                            try {
                                val html = httpGetString(
                                    url = "https://embed.reddit.com/r/${sub.name}/?embed=true",
                                    accept = "text/html",
                                    connectTimeoutMs = timeouts.first,
                                    readTimeoutMs = timeouts.second,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                val items = parseRedditEmbedFeed(html, sub.name)
                                val tagged = tagDiscoveryQuery(items, group.query.text)
                                var added = 0
                                for (item in tagged) {
                                    if (perGroup[groupIndex].putIfAbsent(item.pageUrl, item) == null) {
                                        added++
                                        produced.incrementAndGet()
                                    }
                                }
                                Log.i(
                                    TAG,
                                    "Reddit embed r/${sub.name}: raw=${items.size} added=$added " +
                                        "latency=${System.currentTimeMillis() - started}ms",
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                hadError.set(true)
                                Log.w(TAG, "Reddit embed r/${sub.name} failed (${error.message})")
                                if (error.isHttpThrottle()) {
                                    telemetry.throttled(error.message.orEmpty())
                                }
                            }
                        }
                    }
                }
            }
            jobs.awaitAll()
        }
        val buckets = perGroup.map { it.values.toList().shuffled(Random) }
            .filter { it.isNotEmpty() }
        val outcome = when {
            produced.get() > 0 -> EndpointBudgetPolicy.Outcome.SUCCESS
            hadError.get() -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        return buckets to outcome
    }

    suspend fun fetchReddit(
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
            val searchTerms = effective.map { redditSearchTerm(it) }
                .filter { it.isNotBlank() && isSearchableQuery(it) }
                .distinctBy { it.lowercase() }
                .take(5)
            if (effective.isEmpty()) {
                Log.i(TAG, "Reddit skipped: query-only discovery needs queries")
                return emptyList()
            }
            val vl = plan?.params?.get("vl").orEmpty()
            val cutoffEpochMs = plan?.cutoffEpochMs ?: 0L

            // Primary: bundled subreddit index -> Arctic Shift subreddit feed.
            // Match active Menu items (not random fallback queries) so every
            // menu item gets its own fair subreddit split.
            val menuQueries = effective.filter {
                it.reason == QueryMixPolicy.REASON_MENU && it.menuItem.isNotBlank()
            }
            val matchQueries = if (menuQueries.isNotEmpty()) menuQueries else effective
            val groups = resolveRedditGroups(matchQueries)
            telemetry.queriesSent(
                if (groups.isNotEmpty()) {
                    groups.flatMap { group -> group.entries.map { "r/${it.name}" } }.distinct()
                } else {
                    searchTerms
                },
            )
            val targetKeys = matchQueries.map { query ->
                val item = query.menuItem.trim().ifEmpty { query.text.trim() }
                "${item.lowercase()}|${query.menuSubcategory.trim().lowercase()}"
            }.distinct()
            val primary = fetchRedditViaArcticShift(
                groups,
                limit,
                deadlineAtMs,
                telemetry,
                cutoffEpochMs,
            )
            telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_ARCTIC_SHIFT, primary.outcome)
            Log.i(
                TAG,
                "Reddit ArcticShift primary: matched=${groups.size}/${targetKeys.size} " +
                    "subs=${groups.sumOf { it.entries.size }} candidates=${primary.produced} " +
                    "outcome=${primary.outcome}",
            )

            // Keyless official embed fallback for matched subreddits whenever
            // Arctic Shift failed or left a deficit (e.g. HTTP 530 outage).
            val embed = if (groups.isNotEmpty() && primary.produced < limit) {
                val result = fetchRedditViaEmbedFeeds(groups, deadlineAtMs, telemetry)
                result.second?.let { outcome ->
                    telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_EMBED, outcome)
                }
                result
            } else {
                emptyList<List<FeedItem>>() to null
            }
            val embedProduced = embed.first.sumOf { it.size }
            val producedSoFar = primary.produced + embedProduced

            // Global query backup ONLY when a menu item has zero strong
            // subreddit matches or both subreddit paths returned nothing.
            val missingTargets = groups.size < targetKeys.size
            val backupNeeded = producedSoFar < limit &&
                (groups.isEmpty() || missingTargets || producedSoFar == 0)
            val matchedItemLabels = groups.map { it.label.lowercase() }.toSet()
            val backupTerms = if (!backupNeeded) {
                emptyList()
            } else if (producedSoFar == 0 || groups.isEmpty()) {
                searchTerms
            } else {
                matchQueries.asSequence()
                    .filter { query ->
                        val item = query.menuItem.trim().ifEmpty { query.text.trim() }
                        item.lowercase() !in matchedItemLabels
                    }
                    .map { redditSearchTerm(it) }
                    .filter { it.isNotBlank() && isSearchableQuery(it) }
                    .distinctBy { it.lowercase() }
                    .take(5)
                    .toList()
            }
            val backup = if (backupNeeded && backupTerms.isNotEmpty()) {
                fetchRedditViaGlobalBackup(
                    searchTerms = backupTerms,
                    limit = limit,
                    vl = vl,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                )
            } else {
                emptyList<List<FeedItem>>() to null
            }
            backup.second?.let { pullpushOutcome ->
                telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_PULLPUSH, pullpushOutcome)
            }
            val allBuckets = primary.buckets + embed.first + backup.first
            val windowed = TimeWindowPolicy.filterByCutoff(
                interleaveBuckets(allBuckets, limit),
                cutoffEpochMs,
            )
            if (cutoffEpochMs > 0L) {
                Log.i(
                    TAG,
                    "Reddit time window cutoff=$cutoffEpochMs kept=${windowed.kept.size} " +
                        "droppedOlder=${windowed.droppedOlder} unknownAge=${windowed.unknownAge}",
                )
            }
            windowed.kept.also {
                Log.i(
                    TAG,
                    "Reddit discovered ${it.size} candidates (asked $limit, " +
                        "arctic=${primary.produced}, embed=$embedProduced (${embed.second}), " +
                        "subs=${groups.sumOf { g -> g.entries.size }}, " +
                        "backupNeeded=$backupNeeded, backup=${backup.first.sumOf { b -> b.size }}, " +
                        "queries=${searchTerms.joinToString(" | ")}, pullpush=${backup.second})",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
            else telemetry.error(e.message ?: "Reddit discovery failed")
            Log.w(TAG, "Reddit discovery failed", e)
            emptyList()
        }
    }

    private suspend fun fetchRedditViaYahooAndArcticShift(
        queries: List<String>,
        limit: Int,
        vl: String,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): List<List<FeedItem>> {
        if (limit <= 0 || queries.isEmpty()) return emptyList()
        val hadError = java.util.concurrent.atomic.AtomicBoolean(false)
        val vlParam = if (vl.isNotBlank()) "&vl=$vl" else ""

        // Step 1: Collect (subreddit, postId) refs across paginated Yahoo Video.
        val idToQuery = LinkedHashMap<String, String>()
        val idToSub = LinkedHashMap<String, String>()
        val searchUrls = buildList {
            for (query in queries) {
                add(query to "https://video.search.yahoo.com/search/video?p=${("reddit video $query").encodeQuery()}&b=1$vlParam")
                add(query to "https://video.search.yahoo.com/search/video?p=${("reddit $query clip").encodeQuery()}&b=1$vlParam")
                add(query to "https://video.search.yahoo.com/search/video?p=${("reddit video $query").encodeQuery()}&b=31$vlParam")
            }
        }

        coroutineScope {
            searchUrls.chunked(6).forEach { chunk ->
                if (idToQuery.size >= 50) return@forEach
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) return@forEach
                val hits = chunk.map { (query, url) ->
                    async {
                        val timeouts = FetchBudgetPolicy.requestTimeouts(
                            connectTimeoutMs = 2_500,
                            readTimeoutMs = 4_500,
                            deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                            nowMs = System.currentTimeMillis(),
                        )
                        if (timeouts.second < 600) return@async query to emptyList<Pair<String, String>>()
                        try {
                            val html = httpGetString(
                                url = url,
                                accept = "text/html",
                                connectTimeoutMs = timeouts.first,
                                readTimeoutMs = timeouts.second,
                                userAgent = DESKTOP_SEARCH_UA,
                            )
                            query to extractRedditPostRefs(html, limit = 15)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            hadError.set(true)
                            Log.w(TAG, "Reddit Yahoo search \"$query\" failed (${error.message})")
                            query to emptyList()
                        }
                    }
                }.awaitAll()
                for ((query, refs) in hits) {
                    for ((sub, id) in refs) {
                        idToQuery.putIfAbsent(id, query)
                        idToSub.putIfAbsent(id, sub)
                    }
                }
            }
        }

        // Step 2: Keyless verify each post through embed.reddit.com (works when
        // Arctic Shift's /api/posts/ids is down); only playable video posts pass.
        val byQuery = LinkedHashMap<String, MutableList<FeedItem>>()
        if (idToQuery.isNotEmpty() && (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)) {
            val semaphore = Semaphore(5)
            val verified = coroutineScope {
                idToQuery.keys.toList().take(20).map { postId ->
                    async {
                        semaphore.withPermit {
                            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) {
                                return@withPermit null
                            }
                            val timeouts = FetchBudgetPolicy.requestTimeouts(
                                connectTimeoutMs = 3_000,
                                readTimeoutMs = 5_000,
                                deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                                nowMs = System.currentTimeMillis(),
                            )
                            if (timeouts.second < 600) return@withPermit null
                            val sub = idToSub[postId].orEmpty()
                            val url = if (sub.isNotBlank()) {
                                "https://embed.reddit.com/r/$sub/comments/$postId/?embed=true"
                            } else {
                                "https://embed.reddit.com/comments/$postId/?embed=true"
                            }
                            try {
                                val html = httpGetString(
                                    url = url,
                                    accept = "text/html",
                                    connectTimeoutMs = timeouts.first,
                                    readTimeoutMs = timeouts.second,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                val post = parseRedditEmbedPost(html) ?: return@withPermit null
                                val page = if (sub.isNotBlank() && sub.equals(post.subreddit, ignoreCase = true)) {
                                    "https://www.reddit.com/r/$sub/comments/$postId/"
                                } else {
                                    "https://www.reddit.com/r/${post.subreddit.ifBlank { sub }}/comments/$postId/"
                                }
                                feedItem(
                                    pageUrl = page,
                                    source = "REDDIT",
                                    title = post.title,
                                    creator = "u/${post.author}",
                                    durationSec = post.durationSec,
                                    thumbnailUrl = post.thumbnailUrl,
                                    description = if (post.nsfw) "nsfw" else "",
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                hadError.set(true)
                                Log.w(TAG, "Reddit embed post $postId failed (${error.message})")
                                null
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            for (item in verified) {
                val postId = Regex("""/comments/([a-z0-9]{5,8})""", RegexOption.IGNORE_CASE)
                    .find(item.pageUrl)?.groupValues?.getOrNull(1)?.lowercase() ?: ""
                val query = idToQuery[postId] ?: queries.first()
                val tagged = tagDiscoveryQuery(listOf(item), query).first()
                byQuery.getOrPut(query) { ArrayList() } += tagged
            }
        }
        val buckets = byQuery.values.map { it.shuffled(Random) }
        telemetry.endpointOutcome(
            EndpointBudgetPolicy.REDDIT_YAHOO_VIDEO,
            when {
                buckets.any { it.isNotEmpty() } -> EndpointBudgetPolicy.Outcome.SUCCESS
                hadError.get() -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                else -> EndpointBudgetPolicy.Outcome.EMPTY
            },
        )
        return buckets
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
                "queries=${searchable.take(6).joinToString(" | ")}, " +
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
