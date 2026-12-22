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

    @Volatile
    private var appContext: android.content.Context? = null

    @Volatile
    private var subredditCache: SubredditMatchCache? = null

    @Volatile
    private var deckStore: SubredditDeckStore? = null

    @Volatile
    private var embeddingService: EmbeddingService? = null

    private val embedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Loads the bundled subreddit index + match cache (no network, no login). */
    fun initSubredditMatcher(context: android.content.Context) {
        val app = context.applicationContext
        appContext = app
        SubredditIndex.init(app)
        if (subredditCache == null) subredditCache = SubredditMatchCache(app)
        if (deckStore == null) deckStore = SubredditDeckStore(app)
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
        val wantNsfw: Boolean = false,
    )

    private data class RedditArcticResult(
        val buckets: List<List<FeedItem>>,
        val produced: Int,
        val outcome: EndpointBudgetPolicy.Outcome,
    )

    /**
     * Open-discovery Reddit slots draw from the persisted shuffled subreddit
     * deck instead of reusing sticky matched groups. Every slot gets a fresh
     * distinct subreddit and a distinct random free query; SFW/NSFW pools are
     * split and an NSFW slot is included only when the user allows it.
     */
    private suspend fun resolveRedditGroups(
        effective: List<QueryMixPolicy.Query>,
        limit: Int,
        hideRedditNsfw: Boolean,
        deck: SubredditDeckPolicy.Deck,
        random: Random = Random.Default,
    ): List<RedditSubGroup> {
        if (effective.isEmpty()) return emptyList()
        val slots = SubredditDeckPolicy.deckSlotCount(limit, 1.0).coerceAtLeast(1)
        val freeQueries = effective.filter { it.reason != QueryMixPolicy.REASON_MENU }
        val recentTexts = effective.map { it.text }
        val fallbackTerms = FallbackQueryPolicy.pool(
            formatMix = 0.5,
            random = random,
            recent = recentTexts,
        )
        val slotQueries = ArrayList<QueryMixPolicy.Query>(slots)
        val seenQueryTexts = HashSet<String>()
        fun offer(query: QueryMixPolicy.Query) {
            val key = query.text.trim().lowercase()
            if (key.isEmpty() || !seenQueryTexts.add(key)) return
            slotQueries += query
        }
        for (query in freeQueries.shuffled(random)) offer(query)
        for (text in fallbackTerms) {
            if (slotQueries.size >= slots) break
            offer(QueryMixPolicy.Query(text, 0.0, QueryMixPolicy.REASON_FALLBACK))
        }
        if (slotQueries.isEmpty()) {
            offer(
                QueryMixPolicy.Query(
                    text = "close up process",
                    weight = 0.0,
                    reason = QueryMixPolicy.REASON_FALLBACK,
                ),
            )
        }
        val nsfwSlotIndex = if (!hideRedditNsfw && deck.hasNsfwPool) {
            (slots / 2).coerceIn(0, (slots - 1).coerceAtLeast(0))
        } else {
            -1
        }
        val groups = ArrayList<RedditSubGroup>(slots)
        val usedNames = HashSet<String>()
        for (slot in 0 until slots) {
            val wantNsfw = slot == nsfwSlotIndex
            val name = if (wantNsfw) {
                deck.drawNsfw() ?: deck.drawSfw()
            } else {
                deck.drawSfw()
            } ?: break
            if (!usedNames.add(name.lowercase())) continue
            val query = slotQueries[slot % slotQueries.size]
            val over18 = wantNsfw || RedditNsfwPolicy.isKnownNsfwSubreddit(name)
            if (hideRedditNsfw && over18) continue
            val entry = SubredditEntry(
                name = name,
                category = if (over18) "NSFW" else "Deck",
                over18 = over18,
            )
            groups += RedditSubGroup(
                query = query,
                label = query.menuItem.trim().ifEmpty { query.text.trim() },
                entries = listOf(entry),
                wantNsfw = over18,
            )
            Log.i(
                TAG,
                "Reddit deck slot=$slot sub=r/$name over18=$over18 query=\"${query.text}\"",
            )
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
        deck: SubredditDeckPolicy.Deck? = null,
        store: SubredditDeckStore? = null,
        hideRedditNsfw: Boolean = true,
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
                jobs += async {
                    semaphore.withPermit {
                        var sub = group.entries.firstOrNull()
                        val failedHere = HashSet<String>()
                        var attempt = 0
                        while (sub != null && attempt < 4) {
                            attempt++
                            val slotItems = LinkedHashMap<String, FeedItem>()
                            var before: Long? = null
                            var subFailed = false
                            for (page in 1..maxPages) {
                                if (deadlineAtMs != null &&
                                    System.currentTimeMillis() >= deadlineAtMs
                                ) {
                                    subFailed = true
                                    break
                                }
                                if (slotItems.size >= perItemTarget) break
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
                                    subFailed = true
                                    break
                                }
                                if (body == null) {
                                    subFailed = true
                                    break
                                }
                                val latency = (System.currentTimeMillis() - started).coerceAtLeast(0)
                                val rawCount = runCatching {
                                    JSONObject(body).optJSONArray("data")?.length() ?: 0
                                }.getOrDefault(0)
                                val parsed = parseArcticShiftPosts(body)
                                val filtered = if (hideRedditNsfw) {
                                    parsed.filterNot { RedditNsfwPolicy.isNsfw(it) }
                                } else {
                                    parsed
                                }
                                val tagged = tagDiscoveryQuery(filtered, group.query.text)
                                var added = 0
                                for (item in tagged) {
                                    if (slotItems.putIfAbsent(item.pageUrl, item) == null) {
                                        added++
                                    }
                                }
                                Log.i(
                                    TAG,
                                    "Reddit ArcticShift r/${sub.name} page=$page raw=$rawCount " +
                                        "videos=${filtered.size} added=$added latency=${latency}ms " +
                                        "before=${before ?: "-"}",
                                )
                                val oldest = oldestArcticShiftCreatedUtc(body)
                                if (oldest == null || oldest == before) break
                                before = oldest
                            }
                            if (slotItems.isNotEmpty()) {
                                var addedTotal = 0
                                for ((url, item) in slotItems) {
                                    if (groupItems[groupIndex].putIfAbsent(url, item) == null) {
                                        addedTotal++
                                    }
                                }
                                producedTotal.addAndGet(addedTotal)
                                if (subFailed) {
                                    store?.recordFailed(sub.name)
                                }
                                break
                            }
                            // Failed or yielded 0 usable videos: temporary
                            // cooldown + fresh random replacement subreddit.
                            store?.recordFailed(sub.name)
                            failedHere += sub.name.lowercase()
                            val replacement = deck?.drawReplacement(
                                exclude = failedHere,
                                wantNsfw = group.wantNsfw,
                            )
                            sub = replacement?.let {
                                SubredditEntry(
                                    name = it,
                                    category = if (group.wantNsfw) "NSFW" else "Deck",
                                    over18 = group.wantNsfw,
                                )
                            }
                            if (sub != null) {
                                Log.i(
                                    TAG,
                                    "Reddit fresh-sub failover -> r/${sub.name} for slot=$groupIndex",
                                )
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
    /**
     * Keyless fallback when Arctic Shift is unavailable: official Reddit
     * subreddit embed pages (`embed.reddit.com/r/<sub>/?embed=true`) contain
     * the recent posts with player/v.redd.it metadata. Uses the same deck
     * slots and fresh-sub failover as the Arctic Shift path.
     */
    private suspend fun fetchRedditViaEmbedFeeds(
        groups: List<RedditSubGroup>,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        deck: SubredditDeckPolicy.Deck? = null,
        store: SubredditDeckStore? = null,
        hideRedditNsfw: Boolean = true,
    ): Pair<List<List<FeedItem>>, EndpointBudgetPolicy.Outcome?> {
        if (groups.isEmpty()) return emptyList<List<FeedItem>>() to null
        val produced = java.util.concurrent.atomic.AtomicInteger(0)
        val hadError = AtomicBoolean(false)
        val perGroup = Array(groups.size) { ConcurrentHashMap<String, FeedItem>() }
        val semaphore = Semaphore(4)
        coroutineScope {
            val jobs = ArrayList<Deferred<Unit>>()
            for ((groupIndex, group) in groups.withIndex()) {
                jobs += async {
                    semaphore.withPermit {
                        var sub = group.entries.firstOrNull()
                        val failedHere = HashSet<String>()
                        var attempt = 0
                        while (sub != null && attempt < 4) {
                            attempt++
                            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) {
                                break
                            }
                            val timeouts = FetchBudgetPolicy.requestTimeouts(
                                connectTimeoutMs = 3_000,
                                readTimeoutMs = 6_000,
                                deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                                nowMs = System.currentTimeMillis(),
                            )
                            if (timeouts.second < 800) break
                            val started = System.currentTimeMillis()
                            var subYielded = false
                            var subFailed = false
                            try {
                                val html = httpGetString(
                                    url = "https://embed.reddit.com/r/${sub.name}/?embed=true",
                                    accept = "text/html",
                                    connectTimeoutMs = timeouts.first,
                                    readTimeoutMs = timeouts.second,
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                val items = parseRedditEmbedFeed(html, sub.name)
                                val filtered = if (hideRedditNsfw) {
                                    items.filterNot { RedditNsfwPolicy.isNsfw(it) }
                                } else {
                                    items
                                }
                                val tagged = tagDiscoveryQuery(filtered, group.query.text)
                                var added = 0
                                for (item in tagged) {
                                    if (perGroup[groupIndex].putIfAbsent(item.pageUrl, item) == null) {
                                        added++
                                        produced.incrementAndGet()
                                    }
                                }
                                subYielded = tagged.isNotEmpty()
                                Log.i(
                                    TAG,
                                    "Reddit embed r/${sub.name}: raw=${items.size} added=$added " +
                                        "latency=${System.currentTimeMillis() - started}ms",
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                hadError.set(true)
                                subFailed = true
                                Log.w(TAG, "Reddit embed r/${sub.name} failed (${error.message})")
                                if (error.isHttpThrottle()) {
                                    telemetry.throttled(error.message.orEmpty())
                                }
                            }
                            if (subYielded) {
                                if (subFailed) store?.recordFailed(sub.name)
                                break
                            }
                            // Failed or yielded 0 usable videos: temporary
                            // cooldown + fresh random replacement.
                            store?.recordFailed(sub.name)
                            failedHere += sub.name.lowercase()
                            val replacement = deck?.drawReplacement(
                                exclude = failedHere,
                                wantNsfw = group.wantNsfw,
                            )
                            sub = replacement?.let {
                                SubredditEntry(
                                    name = it,
                                    category = if (group.wantNsfw) "NSFW" else "Deck",
                                    over18 = group.wantNsfw,
                                )
                            }
                            if (sub != null) {
                                Log.i(
                                    TAG,
                                    "Reddit embed fresh-sub failover -> r/${sub.name} slot=$groupIndex",
                                )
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
        hideRedditNsfw: Boolean = true,
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val effective = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
        if (effective.isEmpty()) {
            Log.i(TAG, "Reddit skipped: query-only discovery needs queries")
            return emptyList()
        }
        val searchTerms = effective.map { redditSearchTerm(it) }
            .filter { it.isNotBlank() && isSearchableQuery(it) }
            .distinctBy { it.lowercase() }
            .take(5)
        val vl = plan?.params?.get("vl").orEmpty()
        val cutoffEpochMs = plan?.cutoffEpochMs ?: 0L

        val store = deckStore
        val persisted = store?.load() ?: SubredditDeckStore.State()
        val entries = if (SubredditIndex.isLoaded()) SubredditIndex.entries() else emptyList()
        val deck = SubredditDeckPolicy.Deck(
            sfwPool = SubredditDeckPolicy.sfwPool(entries),
            nsfwPool = if (hideRedditNsfw) {
                emptyList()
            } else {
                SubredditDeckPolicy.nsfwPool(entries)
            },
            cooldown = persisted.cooldown,
            random = Random.Default,
            remainingSfw = persisted.remainingSfw,
            remainingNsfw = persisted.remainingNsfw,
        )
        return try {
            val groups = resolveRedditGroups(
                effective = effective,
                limit = limit,
                hideRedditNsfw = hideRedditNsfw,
                deck = deck,
                random = Random.Default,
            )
            telemetry.queriesSent(
                if (groups.isNotEmpty()) {
                    groups.flatMap { group -> group.entries.map { "r/${it.name}" } }.distinct()
                } else {
                    searchTerms
                },
            )
            val primary = fetchRedditViaArcticShift(
                groups = groups,
                limit = limit,
                deadlineAtMs = deadlineAtMs,
                telemetry = telemetry,
                cutoffEpochMs = cutoffEpochMs,
                deck = deck,
                store = store,
                hideRedditNsfw = hideRedditNsfw,
            )
            telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_ARCTIC_SHIFT, primary.outcome)
            Log.i(
                TAG,
                "Reddit ArcticShift primary: slots=${groups.size} " +
                    "subs=${groups.sumOf { it.entries.size }} candidates=${primary.produced} " +
                    "outcome=${primary.outcome}",
            )

            // Keyless official embed fallback for unmatched/failed slots when
            // Arctic Shift failed or left a deficit (e.g. HTTP 530 outage).
            val embed = if (groups.isNotEmpty() && primary.produced < limit) {
                val result = fetchRedditViaEmbedFeeds(
                    groups = groups,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                    deck = deck,
                    store = store,
                    hideRedditNsfw = hideRedditNsfw,
                )
                result.second?.let { outcome ->
                    telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_EMBED, outcome)
                }
                result
            } else {
                emptyList<List<FeedItem>>() to null
            }
            val embedProduced = embed.first.sumOf { it.size }
            val producedSoFar = primary.produced + embedProduced

            // Global query backup ONLY when both subreddit paths yielded
            // nothing at all; otherwise fresh-sub failover already replaced
            // failed/empty subreddits with brand-new random ones.
            val backup = if (producedSoFar == 0 && searchTerms.isNotEmpty()) {
                fetchRedditViaGlobalBackup(
                    searchTerms = searchTerms,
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
            val interleaved = interleaveBuckets(allBuckets, limit)
            val windowed = TimeWindowPolicy.filterByCutoff(interleaved, cutoffEpochMs)
            val filtered = SubredditDeckPolicy.spreadBySubreddit(
                RedditNsfwPolicy.filterRedditBatch(windowed.kept, hideRedditNsfw),
            )
            if (cutoffEpochMs > 0L) {
                Log.i(
                    TAG,
                    "Reddit time window cutoff=$cutoffEpochMs kept=${windowed.kept.size} " +
                        "droppedOlder=${windowed.droppedOlder} unknownAge=${windowed.unknownAge}",
                )
            }
            filtered.also {
                Log.i(
                    TAG,
                    "Reddit discovered ${it.size} candidates (asked $limit, " +
                        "arctic=${primary.produced}, embed=$embedProduced (${embed.second}), " +
                        "slots=${groups.size}, backup=${backup.first.sumOf { b -> b.size }}, " +
                        "hideNsfw=$hideRedditNsfw, " +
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
        } finally {
            store?.recordFetch(
                drawn = deck.drawnNames,
                remainingSfw = deck.remainingSfwNames,
                remainingNsfw = deck.remainingNsfwNames,
            )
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
                                    isNsfw = post.nsfw ||
                                        RedditNsfwPolicy.isKnownNsfwSubreddit(post.subreddit),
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
