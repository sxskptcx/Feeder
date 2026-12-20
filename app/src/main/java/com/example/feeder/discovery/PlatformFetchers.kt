package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.feed.StreamResolver
import com.example.feeder.preference.HiddenGemPolicy
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** Result of one query-only X discovery run, including real endpoint health. */
data class XFetchOutcome(
    val items: List<FeedItem> = emptyList(),
    /** Each search endpoint actually tried, mapped to whether it worked. */
    val endpointOutcomes: Map<String, Boolean> = emptyMap(),
    val resolverAttempted: Boolean = false,
    val resolverSuccess: Boolean? = null,
    val resolverThrottled: Boolean = false,
    /** Precise per-surface health classification for the worker. */
    val endpointStates: Map<String, EndpointBudgetPolicy.Outcome> = emptyMap(),
    /** Items attributed to each search surface (for measured-yield ordering). */
    val surfaceItems: Map<String, Int> = emptyMap(),
)

/**
 * Platform fetchers for background discovery (README section 8).
 *
 * Each fetcher returns clean page URLs + metadata as [FeedItem] rows
 * (id = 0; the DiscoveryWorker assigns storage ids on insert). Stream URL
 * resolution stays deferred to just-in-time playback in [StreamResolver].
 *
 * All fetchers are best-effort: any network/parse failure returns an empty
 * list and is logged, never thrown — discovery must never crash the app.
 *
 * Randomness: each run asks [DiscoveryQueryPolicy] for its hints. With no
 * user preferences yet that is the same random mix from [DiscoverySources]
 * pools, so the feed can show ANY video — shorts, documentaries, lets-plays,
 * vlogs. Once eats exist (Phase 3.0d), most hints come from the user's menu
 * and eaten titles, while one exploration slot per platform keeps the feed
 * from converging.
 *
 * Endpoint notes (verified Dec 2026, no login / no API keys anywhere):
 *  - YouTube:   Invidious /api/v1/search (random query x random duration
 *               filter x random page). Search always carries real
 *               lengthSeconds/viewCount, unlike /trending on some instances.
 *  - Reddit:    Arctic Shift archive /api/posts/search (reddit.com .json is
 *               403 for unauthenticated clients since mid-2026).
 *  - X:         query-only search surfaces (Bing News first, batched Google
 *               News RSS fallback, Brave, DuckDuckGo); every found tweet URL
 *               is validated and resolved via FxTwitter.
 *  - Instagram: web search for public reel links (Bing HTML first, DuckDuckGo
 *               lite/html fallback) over random tags; single reels resolve
 *               via yt-dlp at playback.
 *  - TikTok:    query-driven via Brave/Bing video search, plus creator embed
 *               and Wayback backfill for handles already in the snowball graph.
 *               The creator-list fallback is capped per batch/endpoint budget.
 */
/**
 * Jittered pacing between requests that stops as soon as the quota is met or
 * the source deadline elapsed. Never used for hedging/stagger (those have
 * their own bounded delays below).
 */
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

object PlatformFetchers {
    private const val TAG = "PlatformFetchers"

    /** Legacy no-query TikTok creator path batch cap; queries use endpoint budgets. */
    private const val TIKTOK_LEGACY_BATCH_CAP = 6

    // ------------------------------------------------------------------
    // YouTube
    // ------------------------------------------------------------------

    suspend fun fetchYouTube(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        popularityMix: Double = 0.5,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val popularity = if (popularityMix.isFinite()) {
            popularityMix.coerceIn(0.0, 1.0)
        } else {
            0.5
        }
        return try {
            val all = linkedMapOf<String, FeedItem>()
            // Phase 3.0d: preference-aware once the user has eaten something;
            // the first run (empty taste) stays fully random, and one slot is
            // always reserved for exploration.
            // C1: the routed/planned query mix is searched directly when
            // present (it covers menu, adjacent and AI seeds).
            val planQueries = plan?.queries.orEmpty()
            val searchTerms = if (planQueries.isNotEmpty()) {
                planQueries.map { it.text }.distinctBy { it.lowercase() }
            } else if (queries.isNotEmpty()) {
                QuerySamplingPolicy.sampleStratified(queries, minOf(queries.size, 8), Random)
                    .map { it.text }
            } else {
                DiscoveryQueryPolicy.youtubeQueries(taste, 3, Random)
            }
            telemetry.queriesSent(searchTerms)
            val duration = plan?.params?.get("duration")
                ?: SourceFetchPlanPolicy.durationFor(0.5)
            val sort = plan?.params?.get("sort") ?: SourceFetchPlanPolicy.sortFor(popularity)
            val hl = plan?.params?.get("hl")
            // Map endpoint IDs to real Invidious bases; keep remaining bases
            // as hedged fallbacks so health/budgets match actual traffic.
            val orderedBases = buildList {
                val used = HashSet<String>()
                for (id in endpointIds) {
                    DiscoverySources.invidiousBaseFor(id)?.let { base ->
                        if (used.add(base)) add(id to base)
                    }
                }
                DiscoverySources.INVIDIOUS_BASES.forEachIndexed { index, base ->
                    if (used.add(base)) add("invidious-${index + 1}" to base)
                }
            }
            val concurrency = FetchBudgetPolicy.concurrencyFor("YOUTUBE")
            for (page in 1..3) {
                if (all.size >= limit) break
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                var pageYielded = 0
                for (chunk in searchTerms.chunked(concurrency)) {
                    if (all.size >= limit) break
                    if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                    val chunkResults = coroutineScope {
                        chunk.map { query ->
                            async {
                                val queryBudgetMs = deadlineAtMs?.let {
                                    (it - System.currentTimeMillis()).coerceAtLeast(0L)
                                } ?: 8_000L
                                if (queryBudgetMs <= 0L) return@async emptyList<FeedItem>()
                                withTimeoutOrNull(minOf(queryBudgetMs, 9_000L)) {
                                    fetchYoutubeQueryPage(
                                        query = query,
                                        page = page,
                                        bases = orderedBases,
                                        preferredEndpointIds = endpointIds,
                                        duration = duration,
                                        sort = sort,
                                        hl = hl,
                                        deadlineAtMs = deadlineAtMs,
                                        telemetry = telemetry,
                                    )
                                } ?: emptyList()
                            }
                        }.awaitAll()
                    }
                    for (items in chunkResults) {
                        pageYielded += items.size
                        for (item in items) {
                            if (all.size >= limit) break
                            all.putIfAbsent(item.pageUrl, item)
                        }
                    }
                }
                if (pageYielded == 0) break
            }
            if (all.isEmpty()) {
                Log.w(TAG, "YouTube discovery returned no videos (${sinkSummary(telemetry)})")
            }
            val candidates = all.values.toList()
            val ordered = when {
                popularity >= 0.65 -> candidates.sortedWith(
                    compareByDescending<FeedItem> { it.viewCount }.thenBy { it.pageUrl },
                )
                popularity <= 0.35 -> candidates.sortedWith(
                    compareBy<FeedItem> { if (it.viewCount <= 0L) Long.MAX_VALUE else it.viewCount }
                        .thenBy { it.pageUrl },
                )
                else -> candidates.shuffled(Random)
            }
            ordered.take(limit).also {
                Log.i(
                    TAG,
                    "YouTube discovered ${it.size} candidates (asked $limit, " +
                        "queries=${searchTerms.joinToString(" | ")})",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
            else telemetry.error(e.message ?: "YouTube discovery failed")
            Log.w(TAG, "YouTube discovery failed", e)
            emptyList()
        }
    }

    private fun sinkSummary(telemetry: DiscoveryTelemetrySink): String =
        if (telemetry is RecordingTelemetrySink) {
            telemetry.endpointOutcomes.entries.joinToString(",") { "${it.key}=${it.value}" }
        } else {
            "no-detail"
        }

    private suspend fun fetchYoutubeQueryPage(
        query: String,
        page: Int,
        bases: List<Pair<String, String>>,
        preferredEndpointIds: List<String>,
        duration: String,
        sort: String,
        hl: String?,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): List<FeedItem> {
        val q = buildString {
            append("q=").append(query.encodeQuery())
            append("&type=video")
            if (duration.isNotEmpty()) append("&duration=").append(duration)
            append("&sort=").append(sort)
            append("&page=").append(page)
            if (hl != null) append("&hl=").append(hl)
            append("&region=US")
        }
        val invidiousTargets = bases.map { (id, base) ->
            HedgedTarget(id, "$base/api/v1/search?$q")
        }
        val pipedBases = buildList {
            val used = HashSet<String>()
            for (id in preferredEndpointIds) {
                DiscoverySources.pipedBaseFor(id)?.let { base ->
                    if (used.add(base)) add(id to base)
                }
            }
            DiscoverySources.PIPED_BASES.forEachIndexed { index, base ->
                if (used.add(base)) add("piped-${index + 1}" to base)
            }
        }
        val pipedQuery = buildString {
            append("q=").append(query.encodeQuery())
            append("&filter=videos")
        }
        val pipedTargets = pipedBases.map { (id, base) ->
            HedgedTarget(id, "$base/search?$pipedQuery")
        }
        val winner = coroutineScope {
            val invidious = async {
                hedgedFetch(
                    targets = invidiousTargets,
                    accept = "application/json",
                    connectTimeoutMs = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
                    readTimeoutMs = FetchBudgetPolicy.READ_TIMEOUT_MS,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                    parse = ::parseInvidiousVideoArray,
                )
            }
            val piped = async {
                hedgedFetch(
                    targets = pipedTargets,
                    accept = "application/json",
                    connectTimeoutMs = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
                    readTimeoutMs = FetchBudgetPolicy.READ_TIMEOUT_MS,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                    hedgeDelayMs = 900L,
                    parse = ::parsePipedSearch,
                )
            }
            val pending = mutableListOf<Deferred<Pair<String, List<FeedItem>>?>>(invidious, piped)
            var first: Pair<String, List<FeedItem>>? = null
            while (pending.isNotEmpty() && first == null) {
                val (result, done) = select<Pair<Pair<String, List<FeedItem>>?, Deferred<Pair<String, List<FeedItem>>?>>> {
                    pending.forEach { deferred -> deferred.onAwait { it to deferred } }
                }
                pending.remove(done)
                if (!result?.second.isNullOrEmpty()) first = result
            }
            pending.forEach { it.cancel() }
            first
        }
        Log.d(
            TAG,
            "YouTube q=\"$query\" page=$page winner=${winner?.first ?: "-"} " +
                "items=${winner?.second?.size ?: 0}",
        )
        return tagDiscoveryQuery(winner?.second.orEmpty(), query).shuffled(Random)
    }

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

    /**
     * Races endpoints with a staggered hedge (next instance starts after
     * ~1.5 s, not after the previous one times out) and returns the first
     * non-empty parsed result. Cancels losing requests so slow instances never
     * hold the source or worker alive.
     */
    private suspend fun <T> hedgedFetch(
        targets: List<HedgedTarget>,
        accept: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        hedgeDelayMs: Long = 1_500L,
        parse: (String) -> List<T>,
    ): Pair<String, List<T>>? = coroutineScope {
        if (targets.isEmpty()) return@coroutineScope null
        val jobs: List<Deferred<HedgedAttempt<T>>> = targets.mapIndexed { index, target ->
            val id = target.endpointId
            async {
                if (index > 0) delay(index * hedgeDelayMs)
                val now = System.currentTimeMillis()
                if (deadlineAtMs != null && now >= deadlineAtMs) {
                    return@async HedgedAttempt<T>(id)
                }
                val timeouts = if (deadlineAtMs != null) {
                    FetchBudgetPolicy.requestTimeouts(
                        connectTimeoutMs,
                        readTimeoutMs,
                        deadlineAtMs,
                        now,
                    )
                } else {
                    connectTimeoutMs to readTimeoutMs
                }
                if (timeouts.first <= 0 || timeouts.second <= 0) {
                    return@async HedgedAttempt<T>(id)
                }
                try {
                    val body = httpGetString(
                        url = target.url,
                        accept = accept,
                        connectTimeoutMs = timeouts.first,
                        readTimeoutMs = timeouts.second,
                        userAgent = target.userAgent,
                    )
                    val parsed = runCatching { parse(body) }
                    parsed.fold(
                        onSuccess = { list -> HedgedAttempt(id, values = list) },
                        onFailure = { error -> HedgedAttempt(id, error = error) },
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    HedgedAttempt(id, error = error)
                }
            }
        }
        val pending = jobs.toMutableList()
        var winner: Pair<String, List<T>>? = null
        while (pending.isNotEmpty() && winner == null) {
            val (attempt, done) = select<Pair<HedgedAttempt<T>, Deferred<HedgedAttempt<T>>>> {
                pending.forEach { deferred -> deferred.onAwait { it to deferred } }
            }
            pending.remove(done)
            when {
                attempt.error != null -> {
                    telemetry.endpointOutcome(
                        attempt.endpointId,
                        classifyHttpOutcome(attempt.error),
                    )
                }
                attempt.values != null && attempt.values.isNotEmpty() -> {
                    telemetry.endpointOutcome(
                        attempt.endpointId,
                        EndpointBudgetPolicy.Outcome.SUCCESS,
                    )
                    winner = attempt.endpointId to attempt.values
                }
                else -> telemetry.endpointOutcome(
                    attempt.endpointId,
                    EndpointBudgetPolicy.Outcome.EMPTY,
                )
            }
        }
        pending.forEach { it.cancel() }
        winner
    }

    // ------------------------------------------------------------------
    // Reddit — Arctic Shift archive (no auth, not reddit.com, so no 403).
    // Random video-heavy subreddit, or a random full-text query.
    // ------------------------------------------------------------------

    private data class RedditJob(
        val sub: String,
        val query: String?,
        val provenance: String,
        val reason: String,
    )

    suspend fun fetchReddit(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            val effectiveQueries = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
            val sampledQueries = if (effectiveQueries.isNotEmpty()) {
                QuerySamplingPolicy.sampleStratified(
                    effectiveQueries,
                    minOf(effectiveQueries.size, 10),
                    Random,
                )
            } else {
                emptyList()
            }
            val all = linkedMapOf<String, FeedItem>()
            val sentQueries = LinkedHashSet<String>()
            val nowSec = System.currentTimeMillis() / 1000L
            val maxRequests = plan?.requestCap?.coerceAtLeast(6) ?: 12
            val menuQueries = sampledQueries.filter { it.reason == QueryMixPolicy.REASON_MENU }
            val freeQueriesExist = sampledQueries.any {
                RedditQueryPolicy.allowsScopeFallback(it.reason)
            }
            // When the whole slice is free/exploration share (e.g. empty menu),
            // Arctic Shift's flaky text search is skipped in favour of quick
            // no-query scope browsing; menu-share queries always try text search.
            val fallbackReserve = when {
                !freeQueriesExist -> 0
                menuQueries.isEmpty() -> maxRequests
                else -> minOf(4, maxRequests / 3)
            }
            val queryBudget = (maxRequests - fallbackReserve).coerceAtLeast(0)

            // Query-driven jobs use query-aware local topic scopes (primary
            // scope for every menu query first, second scope only if budget).
            // Menu-share queries NEVER use no-query scope fallback.
            val queryJobs = ArrayList<RedditJob>()
            val scopeLists = menuQueries.map { query ->
                query to RedditQueryPolicy.scopesForQuery(query.text, query.menuItem, limit = 2)
            }
            for ((query, scopes) in scopeLists) {
                if (queryJobs.size >= queryBudget) break
                val scope = scopes.firstOrNull() ?: continue
                queryJobs += RedditJob(scope, query.text, query.text, query.reason)
            }
            for ((query, scopes) in scopeLists) {
                if (queryJobs.size >= queryBudget) break
                val scope = scopes.getOrNull(1) ?: continue
                queryJobs += RedditJob(scope, query.text, query.text, query.reason)
            }
            if (queryJobs.isEmpty() && sampledQueries.isEmpty()) {
                // No plan/queries: legacy taste-driven exploration only.
                val subs = DiscoveryQueryPolicy.redditCommunities(taste, 4, Random)
                for (sub in subs) {
                    queryJobs += RedditJob(sub, null, "r/$sub", QueryMixPolicy.REASON_FALLBACK)
                }
            }
            var endpointOutcome: EndpointBudgetPolicy.Outcome? = null
            fun mergeOutcome(outcome: EndpointBudgetPolicy.Outcome) {
                endpointOutcome = when {
                    endpointOutcome == null -> outcome
                    endpointOutcome == EndpointBudgetPolicy.Outcome.SUCCESS -> endpointOutcome
                    outcome == EndpointBudgetPolicy.Outcome.SUCCESS -> outcome
                    endpointOutcome!!.ordinal > outcome.ordinal -> endpointOutcome
                    else -> outcome
                }
            }
            var throttledSeen = false
            suspend fun runJobs(jobs: List<RedditJob>, abortOnThrottle: Boolean = true): Int {
                var index = 0
                var fetched = 0
                while (index < jobs.size && all.size < limit && !(abortOnThrottle && throttledSeen)) {
                    if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                    val chunk = jobs.drop(index).take(FetchBudgetPolicy.concurrencyFor("REDDIT"))
                    index += chunk.size
                    var chunkThrottled = false
                    val outcomes = coroutineScope {
                        chunk.map { job ->
                            async {
                                if (job.query == null) sentQueries += job.provenance
                                val (after, before) = DiscoveryPolicy.randomArchiveWindow(nowSec, Random)
                                try {
                                    val parsed = arcticShiftSearch(
                                        sub = job.sub,
                                        query = job.query,
                                        after = after,
                                        before = before,
                                        deadlineAtMs = deadlineAtMs,
                                    )
                                    JobResult(job, parsed, null)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    JobResult(job, emptyList(), error)
                                }
                            }
                        }.awaitAll()
                    }
                    for ((job, items, error) in outcomes) {
                        if (error != null) {
                            Log.w(
                                TAG,
                                "Reddit r/${job.sub}${job.query?.let { " q=\"$it\"" } ?: ""} " +
                                    "failed (${error.message})",
                            )
                            when {
                                error.isHttpThrottle() -> {
                                    if (abortOnThrottle) throttledSeen = true
                                    chunkThrottled = true
                                    telemetry.throttled(error.message.orEmpty())
                                    mergeOutcome(EndpointBudgetPolicy.Outcome.THROTTLE)
                                }
                                RedditQueryPolicy.shouldAbandonQueryPhase(error) -> {
                                    telemetry.error(error.message ?: "Reddit search failed")
                                    mergeOutcome(EndpointBudgetPolicy.Outcome.NETWORK_ERROR)
                                }
                                error is kotlinx.serialization.SerializationException -> {
                                    telemetry.error(error.message ?: "Reddit parse failed")
                                    mergeOutcome(EndpointBudgetPolicy.Outcome.PARSE_ERROR)
                                }
                                else -> {
                                    telemetry.error(error.message ?: "Reddit search failed")
                                    mergeOutcome(EndpointBudgetPolicy.Outcome.NETWORK_ERROR)
                                }
                            }
                            continue
                        }
                        fetched += items.size
                        if (items.isEmpty()) {
                            mergeOutcome(EndpointBudgetPolicy.Outcome.EMPTY)
                        } else {
                            mergeOutcome(EndpointBudgetPolicy.Outcome.SUCCESS)
                            for (item in tagDiscoveryQuery(items, job.provenance).shuffled(Random)) {
                                all.putIfAbsent(item.pageUrl, item)
                            }
                        }
                    }
                    // Jittered pacing between small parallel batches keeps
                    // Arctic Shift from rate-limiting (429) a burst of reads.
                    if (index < jobs.size) {
                        if (chunkThrottled) {
                            // Short jittered throttle backoff, never a multi-minute lock.
                            paceIfNeeded(all.size, limit, baseMs = 450L, jitterMs = 200L, deadlineAtMs = deadlineAtMs)
                        } else {
                            paceIfNeeded(all.size, limit, baseMs = 180L, jitterMs = 180L, deadlineAtMs = deadlineAtMs)
                        }
                    }
                }
                return fetched
            }
            sentQueries += sampledQueries.map { it.text }
            if (queryJobs.isNotEmpty() && queryBudget > 0) {
                runJobs(queryJobs.take(queryBudget), abortOnThrottle = true)
            }

            // Free/exploration share only: query text search times out (422)
            // or throttles (429) often, so fill remaining free slots from
            // video-heavy scopes with no query (with short throttle backoff).
            var usedScopeFallback = false
            if (all.size < limit && freeQueriesExist &&
                fallbackReserve > 0 &&
                (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)
            ) {
                usedScopeFallback = true
                val fallbackJobs = DiscoverySources.REDDIT_SUBREDDITS
                    .shuffled(Random)
                    .take(fallbackReserve)
                    .map {
                        RedditJob(
                            sub = it,
                            query = null,
                            provenance = "r/$it",
                            reason = QueryMixPolicy.REASON_FALLBACK,
                        )
                    }
                runJobs(fallbackJobs, abortOnThrottle = false)
            }
            endpointOutcome?.let { telemetry.endpointOutcome("arctic-shift", it) }
            telemetry.queriesSent(sentQueries.toList())
            all.values.shuffled(Random).take(limit).also {
                Log.i(
                    TAG,
                    "Reddit discovered ${it.size} candidates (asked $limit, " +
                        "queries=${sampledQueries.size}, " +
                        "scopeFallback=$usedScopeFallback, " +
                        "outcome=$endpointOutcome)",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
            else telemetry.error(e.message ?: "Reddit discovery failed")
            Log.w(TAG, "Reddit discovery failed", e)
            emptyList()
        }
    }

    private data class JobResult(
        val job: RedditJob,
        val items: List<FeedItem>,
        val error: Exception?,
    )

    /** One Arctic Shift posts search; [query] is optional (scope does select). */
    private suspend fun arcticShiftSearch(
        sub: String,
        query: String?,
        after: Long,
        before: Long,
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        val now = System.currentTimeMillis()
        val timeouts = if (deadlineAtMs != null) {
            FetchBudgetPolicy.requestTimeouts(
                4_000,
                8_000,
                deadlineAtMs,
                now,
            )
        } else {
            4_000 to 8_000
        }
        val body = httpGetString(
            url = "https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=" +
                sub.encodeQuery() +
                (query?.let { "&query=" + it.encodeQuery() } ?: "") +
                "&limit=100&sort_type=created_utc&sort=desc" +
                "&after=$after&before=$before",
            connectTimeoutMs = timeouts.first.coerceAtLeast(100),
            readTimeoutMs = timeouts.second.coerceAtLeast(100),
        )
        return parseArcticShiftPosts(body)
    }

    // ------------------------------------------------------------------
    // X - AI/menu queries ONLY, never an account list: X has no public
    // search, so each query goes through query-only web-search surfaces
    // (Bing News first, Google News batched fallback, Brave, DDG) and every
    // found tweet is validated through FxTwitter.
    // ------------------------------------------------------------------

    suspend fun fetchX(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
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
        // No query mix means no X discovery: walking accounts is not a source.
        if (planned.isEmpty()) return XFetchOutcome()
        val weightedSearchable = planned
            .filter { isSearchableQuery(it.text.trim()) }
            .map { query ->
                val compact = XDiscoveryPolicy.compactQuery(query.text)
                query.copy(text = compact.ifBlank { query.text.trim() })
            }
            .distinctBy { it.text.lowercase() }
        // Keep the same menu/free share while broadening each query into a
        // short variant for more literal tweet URLs per run.
        val baseSearchable = QuerySamplingPolicy.sampleStratified(
            weightedSearchable,
            minOf(weightedSearchable.size, 12),
            Random,
        ).map { it.text }
        val searchable = XDiscoveryPolicy.queryVariants(baseSearchable)
        if (searchable.isEmpty()) return XFetchOutcome()
        telemetry.queriesSent(searchable)
        val ready = readyEndpoints ?: EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet()
        val order = XDiscoveryPolicy.engineOrder(primaryEndpoint, ready, yieldScores)
        if (order.isEmpty()) return XFetchOutcome()

        val run = XDiscoveryRun(limit, searchable, telemetry, deadlineAtMs, excludedUrls)
        // Run ready search surfaces concurrently (primary first, slight
        // stagger) so one slow engine cannot block another. Each surface stops
        // at quota/deadline and shares the global Fx resolver budget/semaphore.
        coroutineScope {
            val jobs = order.mapIndexed { index, engineId ->
                async {
                    if (index > 0) {
                        delay(
                            RequestPacingPolicy.jitteredDelayMs(
                                baseMs = index * 150L,
                                jitterMs = 100L,
                                random = Random,
                            ),
                        )
                    }
                    if (run.done || run.resolveImpossible) return@async
                    try {
                        when (engineId) {
                            EndpointBudgetPolicy.X_GOOGLE_NEWS -> run.discoverViaGoogleNews()
                            EndpointBudgetPolicy.X_BING_NEWS -> run.discoverViaBing()
                            EndpointBudgetPolicy.X_BRAVE_SEARCH -> run.discoverViaBrave()
                            EndpointBudgetPolicy.X_DDG_SEARCH -> run.discoverViaDdg()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(X_TAG, "X ${engineId} surface failed (${error.message})")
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
        val outcomes = LinkedHashMap<String, Boolean>()
        val states = LinkedHashMap<String, EndpointBudgetPolicy.Outcome>()
        val producedBySurface = run.surfaceItems
        for (engineId in order) {
            // A surface cut off by the deadline may not reach finishSurface();
            // if it already contributed videos it is still a SUCCESS, never a
            // low-yield/empty penalty.
            val state = run.outcomes[engineId] ?: if ((producedBySurface[engineId] ?: 0) > 0) {
                EndpointBudgetPolicy.Outcome.SUCCESS
            } else {
                EndpointBudgetPolicy.Outcome.EMPTY
            }
            states[engineId] = state
            outcomes[engineId] = state == EndpointBudgetPolicy.Outcome.SUCCESS
        }
        val items = run.items.values.shuffled(Random).take(limit)
        if (run.resolverThrottled) telemetry.throttled("FxTwitter HTTP 429")
        if (items.isEmpty() && states.isNotEmpty() &&
            states.values.none { it == EndpointBudgetPolicy.Outcome.SUCCESS }
        ) {
            telemetry.error("all X search surfaces failed")
        }
        Log.i(
            TAG,
            "X discovered ${items.size} candidates (asked $limit, " +
                "engines=${states.entries.joinToString(",") { "${it.key}=${it.value}" }}, " +
                "queries=${searchable.take(6).joinToString(" | ")}, " +
                "fx=${run.resolverRequests} req/${run.resolverOk} ok)",
        )
        return XFetchOutcome(
            items = items,
            endpointOutcomes = outcomes,
            resolverAttempted = run.resolverRequests > 0,
            resolverSuccess = if (run.resolverRequests == 0) {
                null
            } else {
                !run.resolverThrottled && run.resolverOk > 0
            },
            resolverThrottled = run.resolverThrottled,
            endpointStates = states,
            surfaceItems = run.surfaceItems,
        )
    }

    // ------------------------------------------------------------------
    // Instagram — discover reel URLs via web search (Bing HTML first,
    // DuckDuckGo lite/html fallback) over a random tag; yt-dlp profile
    // enumeration is login-gated in 2026. Single reels are resolved at
    // playback via the working yt-dlp path. Best-effort with the 30-min
    // platform cooldown.
    // ------------------------------------------------------------------

    private data class InstagramTerm(val text: String, val provenance: String)

    suspend fun fetchInstagram(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
        backlog: List<FeedItem> = emptyList(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            val effectiveQueries = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
            val terms: List<InstagramTerm> = if (effectiveQueries.isNotEmpty()) {
                // Keep the routed/planned menu-vs-free composition by count.
                // Menu queries search their topic/query form; free slots use
                // short Instagram tag phrases (long fallback sentences return
                // no indexed reel/video results).
                val sampled = QuerySamplingPolicy.sampleStratified(
                    effectiveQueries
                        .filter { isSearchableQuery(it.text.trim()) }
                        .map { it.copy(text = it.text.trim()) }
                        .distinctBy { it.text.lowercase() },
                    minOf(effectiveQueries.size, 12),
                    Random,
                )
                val freeCount = sampled.count { it.reason != QueryMixPolicy.REASON_MENU }
                val menuQueries = sampled.filter { it.reason == QueryMixPolicy.REASON_MENU }
                val menuTerms = menuQueries.map { query ->
                    val searchTerm = query.menuItem.ifBlank { query.text }
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(36)
                    InstagramTerm(searchTerm, query.text)
                }
                // Index-dependent video surfaces only answer a subset of tags;
                // when there is no menu share, scan a wider set of curated
                // tags while keeping every query free/exploration share.
                val tagScanCount = when {
                    menuTerms.isEmpty() && freeCount > 0 -> minOf(40, DiscoverySources.INSTAGRAM_TAGS.size)
                    freeCount > 0 -> freeCount
                    else -> 0
                }
                val tags = if (tagScanCount > 0) {
                    DiscoverySources.INSTAGRAM_TAGS.shuffled(Random).take(tagScanCount)
                } else {
                    emptyList()
                }
                val freeTerms = tags.mapIndexed { index, tag ->
                    val sourceQuery = sampled.filter { it.reason != QueryMixPolicy.REASON_MENU }
                        .getOrNull(index)
                    InstagramTerm(tag, sourceQuery?.text ?: tag)
                }
                QuerySamplingPolicy.interleave(
                    menuTerms.map { it.text },
                    freeTerms.map { it.text },
                ).map { text ->
                    val menu = menuTerms.firstOrNull { it.text.equals(text, ignoreCase = true) }
                    val free = freeTerms.firstOrNull { it.text.equals(text, ignoreCase = true) }
                    when {
                        menu != null -> menu
                        free != null -> free
                        else -> InstagramTerm(text, text)
                    }
                }.ifEmpty {
                    listOf(InstagramTerm("instagram reel", "instagram reel"))
                }
            } else {
                val tagCount = if (limit >= 10) 4 else 2
                DiscoveryQueryPolicy.instagramTags(taste, tagCount, Random)
                    .map { InstagramTerm(it, it) }
            }
            telemetry.queriesSent(terms.map { it.provenance })
            val all = linkedMapOf<String, FeedItem>()
            val concurrency = FetchBudgetPolicy.concurrencyFor("INSTAGRAM")
            val preferred = endpointIds.toSet()
            // Surface live index results first; retry tags that returned
            // nothing once in a small second pass if quota is still short.
            for (pass in 0..1) {
                if (all.size >= limit) break
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                for (chunk in terms.chunked(concurrency)) {
                    if (all.size >= limit) break
                    if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                    val chunkResults = coroutineScope {
                        chunk.map { term ->
                            async {
                                val remaining = deadlineAtMs?.let {
                                    (it - System.currentTimeMillis()).coerceAtLeast(0L)
                                } ?: 10_000L
                                if (remaining <= 0L) return@async emptyList<FeedItem>()
                                withTimeoutOrNull(minOf(remaining, 5_500L)) {
                                    fetchInstagramTerm(
                                        term = term,
                                        limit = limit,
                                        preferredEndpoints = preferred,
                                        deadlineAtMs = deadlineAtMs,
                                        telemetry = telemetry,
                                    )
                                } ?: emptyList()
                            }
                        }.awaitAll()
                    }
                    for (items in chunkResults) {
                        for (item in items) {
                            if (all.size >= limit) break
                            all.putIfAbsent(item.pageUrl, item)
                        }
                    }
                }
                if (pass == 0 && all.size >= minOf(limit, 12)) break
            }
            // Refresh from the rolling backlog when surfaces are slow/throttled.
            for (item in backlog.shuffled(Random)) {
                if (all.size >= limit) break
                val canonical = InstagramBacklogPolicy.canonical(item.pageUrl) ?: continue
                if (all.containsKey(canonical)) continue
                all[canonical] = item.copy(pageUrl = canonical)
            }
            all.values.shuffled(Random).take(limit).also {
                Log.i(
                    TAG,
                    "Instagram discovered ${it.size} candidates (asked $limit, " +
                        "terms=${terms.joinToString(" | ") { it.provenance }}, " +
                        "backlog=${backlog.size})",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
            else telemetry.error(e.message ?: "Instagram discovery failed")
            Log.w(TAG, "Instagram discovery failed", e)
            emptyList()
        }
    }

    private suspend fun fetchInstagramTerm(
        term: InstagramTerm,
        limit: Int,
        preferredEndpoints: Set<String>,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): List<FeedItem> {
        val collected = linkedMapOf<String, FeedItem>()
        val termLimit = minOf(limit, 24)
        // Bing video/web is the only surface that answered from the test
        // network (Brave 429, DDG 202 challenge). Probe both cheaply and stop
        // at the first non-empty parse; pagination is ignored by Bing for
        // these queries, so don't waste requests on extra pages.
        val tagQuery = term.text
        val bingQuery = "%22instagram.com%2Freel%2F%22+${tagQuery.encodeQuery()}"
        val bingVideoQuery = "instagram+reel+${tagQuery.encodeQuery()}"
        val targets = ArrayList<HedgedTarget>()
        if ("bing" in preferredEndpoints || preferredEndpoints.isEmpty()) {
            targets += HedgedTarget(
                "bing",
                "https://www.bing.com/videos/search?q=$bingVideoQuery&first=1" +
                    "&setlang=en-US&cc=US&mkt=en-US",
                userAgent = DESKTOP_SEARCH_UA,
            )
            targets += HedgedTarget(
                "bing",
                "https://www.bing.com/search?q=$bingQuery&first=1" +
                    "&setlang=en-US&cc=US&mkt=en-US",
            )
        } else if ("ddg" in preferredEndpoints) {
            targets += HedgedTarget(
                "ddg",
                "https://lite.duckduckgo.com/lite/?q=site%3Ainstagram.com%2Freel+${tagQuery.encodeQuery()}",
            )
        }
        if (targets.isEmpty()) {
            targets += HedgedTarget(
                "bing",
                "https://www.bing.com/videos/search?q=$bingVideoQuery&first=1" +
                    "&setlang=en-US&cc=US&mkt=en-US",
                userAgent = DESKTOP_SEARCH_UA,
            )
        }
        val winner = hedgedFetch(
            targets = targets,
            accept = "text/html",
            connectTimeoutMs = 3_000,
            readTimeoutMs = 4_500,
            deadlineAtMs = deadlineAtMs,
            telemetry = telemetry,
            hedgeDelayMs = 400L,
            parse = { html -> parseInstagramLinks(html, termLimit * 3, includePosts = true) },
        )
        val fresh = tagDiscoveryQuery(winner?.second.orEmpty(), term.provenance)
            .sortedWith(
                compareBy<FeedItem> { if (it.pageUrl.contains("/reel/")) 0 else 1 }
                    .thenBy { it.pageUrl },
            )
        for (item in fresh) {
            if (collected.size >= termLimit) break
            val canonical = InstagramBacklogPolicy.canonical(item.pageUrl) ?: continue
            collected.putIfAbsent(canonical, item.copy(pageUrl = canonical))
        }
        return collected.values.toList()
    }

    // ------------------------------------------------------------------
    // TikTok - no profile walking, no Reddit mirror: every TikTok row is a
    // real tiktok.com URL from a content query (Brave dorks, Bing video
    // search) or a creator embed. Reddit-hosted clips are Reddit videos and
    // are not relabeled as TikTok.
    // ------------------------------------------------------------------

    suspend fun fetchTikTok(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        val effectiveQueries = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
        if (effectiveQueries.isNotEmpty()) {
            return fetchTikTokByQueries(
                limit,
                effectiveQueries,
                bingOnly = false,
                telemetry = telemetry,
                deadlineAtMs = deadlineAtMs,
            )
        }
        if (limit <= 0) return emptyList()
        val count = limit.coerceAtMost(TIKTOK_LEGACY_BATCH_CAP)
        return try {
            // Phase 3.0d: eaten creators first, then curated matches, plus one
            // exploratory creator per run.
            val users = DiscoveryQueryPolicy.tiktokCreators(taste, 2, Random)
            telemetry.queriesSent(users.map { "@$it" })
            val all = mutableListOf<FeedItem>()
            for (user in users) {
                try {
                    val json = StreamResolver.dumpFlatPlaylist(
                        pageUrl = "https://www.tiktok.com/@$user",
                        maxItems = count,
                    )
                    all += parseFlatPlaylist(json).filter { it.source == "TIKTOK" }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "TikTok flat-playlist failed for @$user", e)
                }
                if (all.size >= count) break
            }
            all.distinctBy { it.pageUrl }.shuffled(Random).take(count).also {
                Log.i(TAG, "TikTok discovered ${it.size} candidates (users=${users.size})")
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
            else telemetry.error(e.message ?: "TikTok discovery failed")
            Log.w(TAG, "TikTok discovery failed", e)
            emptyList()
        }
    }

    /**
     * Bing-video-only query path used when the worker chooses the
     * `bing-videos` endpoint. It must never touch Brave: that endpoint is its
     * own budget and its own fallback contract.
     */
    suspend fun fetchTikTokBing(
        limit: Int,
        queries: List<QueryMixPolicy.Query>,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        val effectiveQueries = plan?.queries?.takeIf { it.isNotEmpty() } ?: queries
        if (limit <= 0 || effectiveQueries.isEmpty()) return emptyList()
        return fetchTikTokByQueries(
            limit,
            effectiveQueries,
            bingOnly = true,
            telemetry = telemetry,
            deadlineAtMs = deadlineAtMs,
        )
    }

    /**
     * C5 query path: quoted dorks on Brave Search (the one engine that returned
     * real TikTok URLs in the probe), URL extraction including the opaque
     * /go/v1 wrappers, then just-in-time resolution at playback. Brave's HTML
     * surface rate-limits hard, so at most two weighted queries run and Bing's
     * video search backs each one up (or is the only engine for the
     * `bing-videos` endpoint). Never derives anything from a creator.
     */
    private suspend fun fetchTikTokByQueries(
        limit: Int,
        queries: List<QueryMixPolicy.Query>,
        bingOnly: Boolean,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        val all = LinkedHashMap<String, FeedItem>()
        val sampled = QuerySamplingPolicy.sampleStratified(
            queries,
            minOf(queries.size, 8),
            Random,
        ).map { it.text }
        telemetry.queriesSent(sampled)
        var braveThrottled = false
        var braveProduced = false
        var bingProduced = false
        var bingThrottled = false
        var braveHadError = false
        var bingHadError = false
        val pendingQueries = sampled.toMutableList()
        while (pendingQueries.isNotEmpty() && all.size < limit) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            val chunk = pendingQueries.take(FetchBudgetPolicy.concurrencyFor("TIKTOK"))
            repeat(chunk.size) { pendingQueries.removeAt(0) }
            val chunkResults = coroutineScope {
                chunk.map { query ->
                    async {
                        val brave = if (!bingOnly && !braveThrottled) {
                            try {
                                braveTikTokUrls(
                                    serpUrl = braveUrl("\"tiktok.com/@\" \"video/\" $query"),
                                    deadlineAtMs = deadlineAtMs,
                                ).also { if (it.isNotEmpty()) braveProduced = true }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                if (e.isHttpThrottle()) {
                                    braveThrottled = true
                                    telemetry.throttled(e.message.orEmpty())
                                } else {
                                    braveHadError = true
                                    telemetry.error(e.message ?: "TikTok dork failed")
                                }
                                Log.w(TAG, "TikTok dork \"$query\" failed (${e.message})")
                                emptyList()
                            }
                        } else {
                            emptyList()
                        }
                        val bing = try {
                            bingVideoTikTokUrls(query, deadlineAtMs).also {
                                if (it.isNotEmpty()) bingProduced = true
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            if (e.isHttpThrottle()) {
                                bingThrottled = true
                                telemetry.throttled(e.message.orEmpty())
                            } else {
                                bingHadError = true
                                telemetry.error(e.message ?: "TikTok bing query failed")
                            }
                            Log.w(TAG, "TikTok bing query \"$query\" failed (${e.message})")
                            emptyList()
                        }
                        query to (brave + bing).distinct()
                    }
                }.awaitAll()
            }
            for ((query, urls) in chunkResults) {
                for (url in urls) {
                    if (all.size >= limit) break
                    all.putIfAbsent(url, tagDiscoveryQuery(listOf(tiktokItem(url)), query).first())
                }
                if (all.size >= limit) break
            }
        }
        if (!bingOnly) {
            telemetry.endpointOutcome(
                "tiktok-websearch",
                when {
                    braveProduced -> EndpointBudgetPolicy.Outcome.SUCCESS
                    braveThrottled -> EndpointBudgetPolicy.Outcome.THROTTLE
                    braveHadError -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                    else -> EndpointBudgetPolicy.Outcome.EMPTY
                },
            )
        }
        telemetry.endpointOutcome(
            EndpointBudgetPolicy.TIKTOK_BING_VIDEOS,
            when {
                bingProduced -> EndpointBudgetPolicy.Outcome.SUCCESS
                bingThrottled -> EndpointBudgetPolicy.Outcome.THROTTLE
                bingHadError -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                else -> EndpointBudgetPolicy.Outcome.EMPTY
            },
        )
        Log.i(
            TAG,
            "TikTok discovered ${all.size} (asked $limit, " +
                "path=${if (bingOnly) "bing-videos" else "brave+bing"} " +
                "queries=${sampled.joinToString(" | ")})",
        )
        return all.values.take(limit)
    }

    /**
     * Public TikTok embed/tag pages (server-rendered, ~10 videos/page, no
     * cursor, zero search-engine calls). Used as a query surface when the
     * creator graph is still empty.
     */
    suspend fun fetchTikTokTagEmbed(
        tags: List<String>,
        limit: Int,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        val cleanTags = tags.asSequence()
            .map { it.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "") }
            .filter { it.isNotBlank() }
            .distinct()
            .take(4)
            .toList()
        if (limit <= 0 || cleanTags.isEmpty()) return emptyList()
        telemetry.queriesSent(cleanTags.map { "#$it (tag embed)" })
        val all = LinkedHashMap<String, FeedItem>()
        var produced = false
        var throttled = false
        var hadError = false
        coroutineScope {
            cleanTags.chunked(FetchBudgetPolicy.concurrencyFor("TIKTOK")).map { chunk ->
                async {
                    for (tag in chunk) {
                        if (all.size >= limit) break
                        if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                        val timeouts = if (deadlineAtMs != null) {
                            FetchBudgetPolicy.requestTimeouts(
                                3_500,
                                7_000,
                                deadlineAtMs,
                                System.currentTimeMillis(),
                            )
                        } else {
                            3_500 to 7_000
                        }
                        if (timeouts.first <= 0) continue
                        try {
                            val html = httpGetString(
                                url = "https://www.tiktok.com/embed/tag/$tag",
                                accept = "text/html",
                                connectTimeoutMs = timeouts.first,
                                readTimeoutMs = timeouts.second,
                            )
                            val urls = extractTikTokUrls(html)
                            if (urls.isNotEmpty()) produced = true
                            for (url in urls.shuffled(Random)) {
                                synchronized(all) {
                                    if (all.size >= limit) return@synchronized
                                    all.putIfAbsent(
                                        url,
                                        tagDiscoveryQuery(
                                            listOf(tiktokItem(url)),
                                            "#$tag",
                                        ).first(),
                                    )
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            if (e.isHttpThrottle()) throttled = true
                            else hadError = true
                            if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
                            else telemetry.error(e.message ?: "TikTok tag embed failed")
                        }
                    }
                }
            }.awaitAll()
        }
        telemetry.endpointOutcome(
            "tiktok-tag",
            when {
                produced -> EndpointBudgetPolicy.Outcome.SUCCESS
                throttled -> EndpointBudgetPolicy.Outcome.THROTTLE
                hadError -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                else -> EndpointBudgetPolicy.Outcome.EMPTY
            },
        )
        return all.values.take(limit)
    }

    /**
     * C5 snowball: Brave creator dorks for handles the local graph already
     * knows. TikTok's own creator pages are unreliable on Android (yt-dlp
     * needs curl_cffi browser impersonation there), so the queue is polled
     * through the engine that actually returns TikTok URLs. Strictly one
     * dork per creator, sequential, with a 429 stop.
     *
     * [SnowballResult.polled] lists only the creators whose request actually
     * completed, so a rate-limited (429) or failed request never counts as an
     * "empty creator" in the graph's health.
     */
    data class SnowballResult(val items: List<FeedItem>, val polled: List<String>)

    /**
     * C5 creator polling with zero search-engine requests: TikTok's official
     * creator-profile embed serves up to ten of a public creator's recent
     * videos as plain anchors in the HTML (verified Dec 2026 for large and
     * small handles). The regular page hydration is JS-only, the embed is not.
     * A completed request counts as a poll even when it lists nothing.
     */
    suspend fun fetchTikTokCreatorEmbed(
        creators: List<String>,
        limit: Int,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
    ): SnowballResult {
        if (limit <= 0 || creators.isEmpty()) return SnowballResult(emptyList(), emptyList())
        telemetry.queriesSent(creators.map { "@$it (embed)" })
        val all = LinkedHashMap<String, FeedItem>()
        val polled = java.util.Collections.synchronizedList(ArrayList<String>())
        coroutineScope {
            creators.take(2).map { creator ->
                async {
                    if (all.size >= limit) return@async
                    try {
                        val html = httpGetString(
                            url = "https://www.tiktok.com/embed/@$creator",
                            accept = "text/html",
                            connectTimeoutMs = 8_000,
                            readTimeoutMs = 15_000,
                        )
                        polled += creator
                        for (url in extractTikTokUrls(html).shuffled(Random)) {
                            synchronized(all) {
                                if (all.size >= limit) return@synchronized
                                all.putIfAbsent(
                                    url,
                                    tagDiscoveryQuery(
                                        listOf(tiktokItem(url)),
                                        "@$creator (embed)",
                                    ).first(),
                                )
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
                        else telemetry.error(e.message ?: "TikTok embed failed")
                        Log.w(TAG, "TikTok embed @$creator failed (${e.message})")
                    }
                }
            }.awaitAll()
        }
        Log.i(
            TAG,
            "TikTok embed discovered ${all.size} (asked $limit, " +
                "creators=${creators.joinToString(",")}, polled=${polled.joinToString(",")})",
        )
        return SnowballResult(all.values.toList(), polled)
    }

    /**
     * C5 historical backfill: the Wayback CDX index lists archived TikTok
     * video URLs per creator with no key and no login. It is not a freshness
     * source (and never counts as a creator poll), it only widens the pool
     * from creators the graph already knows.
     */
    suspend fun fetchTikTokWayback(
        creators: List<String>,
        limit: Int,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
    ): List<FeedItem> {
        if (limit <= 0 || creators.isEmpty()) return emptyList()
        telemetry.queriesSent(creators.map { "@$it (wayback)" })
        val all = LinkedHashMap<String, FeedItem>()
        for (creator in creators) {
            if (all.size >= limit) break
            try {
                val body = httpGetString(
                    url = "https://web.archive.org/cdx/search/cdx?url=tiktok.com/%40" +
                        creator + "/video/&matchType=prefix&collapse=urlkey&limit=200" +
                        "&filter=statuscode:200",
                    accept = "text/plain",
                    connectTimeoutMs = 10_000,
                    // The CDX server can be slow on a cold query.
                    readTimeoutMs = 30_000,
                )
                for (url in extractTikTokUrls(body)) {
                    if (all.size >= limit) break
                    all.putIfAbsent(url, tagDiscoveryQuery(listOf(tiktokItem(url)), "@$creator (wayback)").first())
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e.isHttpThrottle()) telemetry.throttled(e.message.orEmpty())
                else telemetry.error(e.message ?: "TikTok wayback failed")
                Log.w(TAG, "TikTok wayback @$creator failed (${e.message})")
            }
            if (creator != creators.lastOrNull()) {
                paceIfNeeded(all.size, limit, baseMs = 250L, jitterMs = 250L)
            }
        }
        Log.i(
            TAG,
            "TikTok wayback discovered ${all.size} (asked $limit, " +
                "creators=${creators.joinToString(",")})",
        )
        return all.values.toList()
    }

    /** How many opaque Brave /go/v1 wrappers one SERP may resolve. */
    private const val MAX_GO_LINKS = 8

    /** Successful SERP extractions only; a 429 or error is never cached. */
    private val serpCache = SerpCache()

    private fun braveUrl(dork: String): String =
        "https://search.brave.com/search?q=" + dork.encodeQuery()

    /**
     * One Brave SERP -> TikTok video URLs, including the opaque /go/v1
     * wrappers. They are resolved with a HEAD carrying the exact SERP URL as
     * the Referer (the token is never decoded) and every destination is
     * filtered to a real TikTok video URL. Successful extractions are cached
     * for [SerpCache]'s TTL so a repeated query (a creator polled again)
     * never spends a second Brave request.
     */
    private suspend fun braveTikTokUrls(
        serpUrl: String,
        deadlineAtMs: Long? = null,
    ): List<String> {
        serpCache.get(serpUrl)?.let { return it }
        val serpTimeouts = if (deadlineAtMs != null) {
            FetchBudgetPolicy.requestTimeouts(
                3_500,
                7_000,
                deadlineAtMs,
                System.currentTimeMillis(),
            )
        } else {
            3_500 to 7_000
        }
        if (serpTimeouts.first <= 0) return emptyList()
        val html = httpGetString(
            url = serpUrl,
            accept = "text/html",
            connectTimeoutMs = serpTimeouts.first,
            readTimeoutMs = serpTimeouts.second,
        )
        val found = LinkedHashMap<String, String>()
        for (url in extractTikTokUrls(html)) found.putIfAbsent(url, url)
        val wrappers = extractBraveGoLinks(html).take(MAX_GO_LINKS)
        // Resolve opaque /go/v1 wrappers in bounded parallel batches.
        for (chunk in wrappers.chunked(FetchBudgetPolicy.concurrencyFor("TIKTOK"))) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            val resolved = coroutineScope {
                chunk.map { wrapper ->
                    async {
                        try {
                            val now = System.currentTimeMillis()
                            val timeouts = if (deadlineAtMs != null) {
                                FetchBudgetPolicy.requestTimeouts(
                                    3_500,
                                    7_000,
                                    deadlineAtMs,
                                    now,
                                )
                            } else {
                                3_500 to 7_000
                            }
                            if (timeouts.first <= 0) return@async null
                            httpHeadLocation(
                                wrapper,
                                referer = serpUrl,
                                connectTimeoutMs = timeouts.first,
                                readTimeoutMs = timeouts.second,
                            )?.let { tiktokVideoUrl(it) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(TAG, "Brave /go/v1 resolve failed (${e.message})")
                            null
                        }
                    }
                }.awaitAll()
            }
            for (url in resolved) {
                if (url != null) found.putIfAbsent(url, url)
            }
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            delay(
                RequestPacingPolicy.jitteredDelayMs(
                    baseMs = 40L,
                    jitterMs = 60L,
                    random = Random,
                ),
            )
        }
        val result = found.values.toList()
        serpCache.put(serpUrl, result)
        return result
    }

    /**
     * Bing's video search as the Brave backup. It returns many literal TikTok
     * video URLs for a topic query (verified Dec 2026) but does not honor a
     * creator handle, so it is general-discovery fallback only. The desktop UA
     * matters: the mobile page carries a fraction of the links.
     */
    private suspend fun bingVideoTikTokUrls(
        query: String,
        deadlineAtMs: Long? = null,
    ): List<String> {
        val timeouts = if (deadlineAtMs != null) {
            FetchBudgetPolicy.requestTimeouts(
                3_500,
                7_000,
                deadlineAtMs,
                System.currentTimeMillis(),
            )
        } else {
            3_500 to 7_000
        }
        if (timeouts.first <= 0) return emptyList()
        val html = httpGetString(
            url = "https://www.bing.com/videos/search?q=" +
                ("tiktok $query").encodeQuery() + "&setlang=en-US",
            accept = "text/html",
            connectTimeoutMs = timeouts.first,
            readTimeoutMs = timeouts.second,
            userAgent = DESKTOP_SEARCH_UA,
        )
        return extractTikTokUrls(html)
    }

    /** One TikTok page URL as a FeedItem; the worker assigns the storage id. */
    private fun tiktokItem(url: String): FeedItem {
        val handle = Regex("@([A-Za-z0-9_.]+)").find(url)?.groupValues?.get(1).orEmpty()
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
// X discovery run (C5 follow-up): query-only, multi-surface, batched.
// ----------------------------------------------------------------------

private const val X_TAG = "PlatformFetchers"
/** Identifying app UA: FxTwitter answers fast and vxTwitter passes Cloudflare. */
private const val X_RESOLVER_UA = "Feeder/0.1.0"
private const val X_FX_CONCURRENCY = 6
private const val X_FX_GLOBAL_CONCURRENCY = 6
private const val X_FX_PAUSE_MS = 150L
/** Resolver timeouts match the shared discovery HTTP budget (~3.5s/7s). */
private const val X_RESOLVE_CONNECT_TIMEOUT_MS = 3_500
private const val X_RESOLVE_READ_TIMEOUT_MS = 7_000
private const val X_GN_ARTICLE_CONCURRENCY = 2
private const val X_GN_ARTICLE_PAUSE_MS = 400L
private const val X_GN_QUERY_PAUSE_MS = 500L
private const val X_BING_PAGE_PAUSE_MS = 400L
private const val X_BING_QUERY_PAUSE_MS = 350L
private const val X_MAX_GO_LINKS = 8
private const val X_BATCH_EXECUTE_URL =
    "https://news.google.com/_/DotsSplashUi/data/batchexecute"

/**
 * One run's search + validation state. Search surfaces only supply tweet
 * URLs; every URL is validated through FxTwitter and only actual video tweets
 * enter [items]. Bounded concurrency + pauses keep each surface polite, and a
 * 429 stops poking that surface (the worker records its backoff) while other
 * ready surfaces can still fill the batch.
 */
private class XDiscoveryRun(
    val limit: Int,
    val queries: List<String>,
    val telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
    val deadlineAtMs: Long? = null,
    val excludedUrls: Set<String> = emptySet(),
) {
    val items = java.util.concurrent.ConcurrentHashMap<String, FeedItem>()
    private val attemptedTweetUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val maxResolves = XDiscoveryPolicy.fxResolveBudget(limit)
    private val maxGoogleDecodes = XDiscoveryPolicy.googleDecodeBudget(limit)

    private val resolverRequestsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverOkCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverErrorsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resolverThrottledFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    private val surfaceCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    val outcomes = java.util.concurrent.ConcurrentHashMap<String, EndpointBudgetPolicy.Outcome>()
    private val fxSemaphore = kotlinx.coroutines.sync.Semaphore(X_FX_GLOBAL_CONCURRENCY)

    val resolverRequests: Int get() = resolverRequestsCount.get()
    val resolverOk: Int get() = resolverOkCount.get()
    val resolverErrors: Int get() = resolverErrorsCount.get()
    val resolverThrottled: Boolean get() = resolverThrottledFlag.get()
    val surfaceItems: Map<String, Int>
        get() = surfaceCounts.mapValues { it.value.get() }

    val done: Boolean get() = items.size >= limit
    val deadlineReached: Boolean get() =
        deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs
    val resolveImpossible: Boolean
        get() = resolverThrottled ||
            resolverRequests >= maxResolves ||
            deadlineReached ||
            (resolverRequests >= 3 && resolverOk == 0 && resolverErrors >= 3)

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
    )

    private data class GoogleNewsRef(
        val articleId: String,
        val link: String,
        /** The discovery query whose RSS search surfaced this article. */
        val query: String = "",
    )

    private data class ArticleResult(
        val article: GoogleNewsArticle? = null,
        val throttled: Boolean = false,
        val error: Boolean = false,
    )

    private fun isThrottle(error: Throwable): Boolean =
        (error as? HttpStatusException)?.status == 429 ||
            error.message?.contains("HTTP 429") == true

    /** Resolve fresh tweet URLs through FxTwitter (vxTwitter fallback). */
    suspend fun resolve(
        urls: List<String>,
        viaQuery: String? = null,
        surface: String = EndpointBudgetPolicy.X_BING_NEWS,
    ): Int {
        val fresh = urls.asSequence()
            .mapNotNull { extractTweetUrls(it).firstOrNull() ?: it.takeIf { u -> u.startsWith("https://x.com/") } }
            .distinct()
            .filter { it !in excludedUrls && attemptedTweetUrls.add(it) }
            .toList()
        if (fresh.isEmpty()) return 0
        // Allocate the remaining resolver budget and launch every URL as an
        // independent suspended task sharing the global semaphore. There is no
        // per-chunk barrier, so one slow/404 request cannot stall the others
        // or delay the next batch until the wall-clock deadline.
        val allocated = synchronized(this) {
            val budget = (maxResolves - resolverRequestsCount.get()).coerceAtLeast(0)
            val take = minOf(fresh.size, budget)
            if (take > 0) resolverRequestsCount.addAndGet(take)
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
                            }
                            result.error -> resolverErrorsCount.incrementAndGet()
                            result.ok -> resolverOkCount.incrementAndGet()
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
                        // Small jittered gap after each resolved URL (not a
                        // chunk barrier); stops immediately once quota is met.
                        paceIfNeeded(
                            produced = items.size,
                            quota = limit,
                            baseMs = 40L,
                            jitterMs = 80L,
                            deadlineAtMs = deadlineAtMs,
                        )
                    }
                }
            }.awaitAll()
        }
        return added.get()
    }

    private data class ResolveAttempt(
        val item: FeedItem? = null,
        val ok: Boolean = false,
        val throttled: Boolean = false,
        val error: Boolean = false,
        val itemLevelNoVideo: Boolean = false,
        val metadataOnly: Boolean = false,
    )

    private suspend fun attemptSyndication(tweetUrl: String): ResolveAttempt {
        val url = XResolverPolicy.syndicationUrl(tweetUrl) ?: return ResolveAttempt(error = true)
        return try {
            val body = httpGetString(
                url = url,
                accept = "application/json",
                connectTimeoutMs = 2_500,
                readTimeoutMs = 4_000,
                userAgent = X_RESOLVER_UA,
            )
            val item = parseXSyndication(body, tweetUrl)
            if (item != null) ResolveAttempt(item = item, ok = true) else ResolveAttempt(ok = true)
        } catch (e: HttpStatusException) {
            when (e.status) {
                404, 410 -> ResolveAttempt(ok = true, itemLevelNoVideo = true)
                429 -> ResolveAttempt(throttled = true)
                // 401/403/5xx: undocumented surface unavailable; continue to oEmbed validation.
                else -> ResolveAttempt(error = true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(X_TAG, "X syndication failed for $tweetUrl (${e.message})")
            ResolveAttempt(error = true)
        }
    }

    /**
     * Official X oEmbed: display/metadata validation only. A 200 confirms the
     * tweet exists and carries public display metadata, but it never yields a
     * playable video URL or metrics and is not added as a discovery item.
     */
    private suspend fun attemptOEmbedValidation(tweetUrl: String): ResolveAttempt = try {
        val body = httpGetString(
            url = XResolverPolicy.oEmbedUrl(tweetUrl),
            accept = "application/json",
            connectTimeoutMs = 2_500,
            readTimeoutMs = 4_000,
            userAgent = X_RESOLVER_UA,
        )
        val metadata = parseOEmbedMetadata(body, "X", tweetUrl)
        if (metadata != null) {
            ResolveAttempt(ok = true, metadataOnly = true)
        } else {
            ResolveAttempt(error = true)
        }
    } catch (e: HttpStatusException) {
        when (e.status) {
            // 400/404: private, disabled or missing tweet.
            400, 401, 403, 404, 410 -> ResolveAttempt(ok = true, itemLevelNoVideo = true)
            429 -> ResolveAttempt(throttled = true)
            else -> ResolveAttempt(error = true)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(X_TAG, "X oEmbed validation failed for $tweetUrl (${e.message})")
        ResolveAttempt(error = true)
    }

    private suspend fun resolveOne(tweetUrl: String): FxResult = coroutineScope {
        // FxTwitter is primary; vxTwitter starts shortly after as a fast hedge
        // so a slow FxTwitter response cannot starve X's quota. The first real
        // video wins and cancels the loser.
        val fx = async { attemptFx(tweetUrl) }
        val vx = async {
            delay(
                RequestPacingPolicy.jitteredDelayMs(
                    baseMs = 200L,
                    jitterMs = 100L,
                    random = Random,
                ),
            )
            attemptVx(tweetUrl)
        }
        val pending = mutableListOf<Deferred<ResolveAttempt>>(fx, vx)
        val completed = ArrayList<ResolveAttempt>()
        while (pending.isNotEmpty()) {
            val (attempt, done) = select<Pair<ResolveAttempt, Deferred<ResolveAttempt>>> {
                pending.forEach { deferred -> deferred.onAwait { it to deferred } }
            }
            pending.remove(done)
            completed += attempt
            if (attempt.item != null) {
                pending.forEach { it.cancel() }
                return@coroutineScope FxResult(item = attempt.item, ok = true)
            }
            if (attempt.ok) {
                // First healthy "no video" answer wins: waiting for the slower
                // mirror just serializes throughput on non-video tweets.
                pending.forEach { it.cancel() }
                return@coroutineScope FxResult(ok = true)
            }
            if (done === fx && attempt.itemLevelNoVideo && !attempt.throttled) {
                pending.forEach { it.cancel() }
                return@coroutineScope FxResult(ok = true)
            }
        }
        // Honor a primary/mirror 429 with the short resolver backoff before
        // probing further hosts; never hammer a throttled service.
        if (completed.any { it.throttled }) {
            return@coroutineScope FxResult(throttled = true)
        }
        // Both media resolvers failed: continue the deterministic fallback
        // chain (syndication media, then oEmbed metadata validation only).
        val syndication = attemptSyndication(tweetUrl)
        if (syndication.item != null) {
            return@coroutineScope FxResult(item = syndication.item, ok = true)
        }
        if (syndication.ok || syndication.itemLevelNoVideo) {
            return@coroutineScope FxResult(ok = true)
        }
        val oembed = attemptOEmbedValidation(tweetUrl)
        if (oembed.ok || oembed.metadataOnly || oembed.itemLevelNoVideo) {
            return@coroutineScope FxResult(ok = true)
        }
        when {
            syndication.throttled || oembed.throttled -> FxResult(throttled = true)
            completed.any { it.ok } -> FxResult(ok = true)
            else -> FxResult(error = true)
        }
    }

    private suspend fun attemptFx(tweetUrl: String): ResolveAttempt = try {
        val body = httpGetString(
            url = fxTwitterApiUrl(tweetUrl),
            accept = "application/json",
            connectTimeoutMs = X_RESOLVE_CONNECT_TIMEOUT_MS,
            readTimeoutMs = X_RESOLVE_READ_TIMEOUT_MS,
            userAgent = X_RESOLVER_UA,
        )
        val item = parseFxTwitterPost(body, tweetUrl)
        if (item != null) {
            ResolveAttempt(item = item, ok = true)
        } else {
            // FxTwitter answered correctly; this tweet simply has no video.
            ResolveAttempt(ok = true)
        }
    } catch (e: HttpStatusException) {
        when (e.status) {
            401, 403, 404, 410 -> ResolveAttempt(ok = true, itemLevelNoVideo = true)
            429 -> {
                Log.w(X_TAG, "FxTwitter rate-limited (HTTP 429)")
                ResolveAttempt(throttled = true)
            }
            else -> {
                Log.w(X_TAG, "FxTwitter HTTP ${e.status} for $tweetUrl")
                ResolveAttempt(error = true)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(X_TAG, "FxTwitter failed for $tweetUrl (${e.message})")
        ResolveAttempt(error = true)
    }

    private suspend fun attemptVx(tweetUrl: String): ResolveAttempt = try {
        val body = httpGetString(
            url = XDiscoveryPolicy.vxTwitterApiUrl(tweetUrl),
            accept = "application/json",
            connectTimeoutMs = 2_500,
            readTimeoutMs = 4_000,
            userAgent = X_RESOLVER_UA,
        )
        val item = parseVxTwitterPost(body, tweetUrl)
        if (item != null) ResolveAttempt(item = item, ok = true) else ResolveAttempt(ok = true)
    } catch (e: HttpStatusException) {
        // vxTwitter 403/404/429 is an API refusal/rate limit, NOT proof the
        // tweet has no video - let the primary FxTwitter decide (and never let
        // a fallback rate limit trip the global resolver circuit).
        ResolveAttempt(error = true)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        Log.w(X_TAG, "vxTwitter failed for $tweetUrl (${e.message})")
        ResolveAttempt(error = true)
    }

    // ------------------------------------------------------------------
    // Google News: RSS -> article signatures -> batched batchexecute decode
    // -> FxTwitter validation. This is the only surface that needs a decode
    // per item, so articles are fetched in paced batches and the batchexecute
    // POST carries up to GOOGLE_NEWS_DECODE_BATCH signatures at once.
    // ------------------------------------------------------------------

    suspend fun discoverViaGoogleNews(): Boolean {
        val googleQueries = queries.take(XDiscoveryPolicy.GOOGLE_NEWS_MAX_QUERIES)
        val linksByQuery = ArrayList<List<String>>()
        var throttled = false
        var rssErrors = 0
        for ((index, query) in googleQueries.withIndex()) {
            if (done) break
            try {
                val rss = httpGetString(
                    url = XDiscoveryPolicy.googleNewsRssUrl(query),
                    accept = "application/rss+xml, application/xml",
                    connectTimeoutMs = 3_500,
                    readTimeoutMs = 6_000,
                )
                val links = parseGoogleNewsLinks(
                    rss,
                    XDiscoveryPolicy.GOOGLE_NEWS_LINKS_PER_QUERY,
                )
                if (links.isNotEmpty()) linksByQuery += links
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isThrottle(e)) {
                    throttled = true
                    telemetry.throttled("Google News HTTP 429")
                    break
                }
                rssErrors++
                Log.w(X_TAG, "X google news rss \"$query\" failed (${e.message})")
            }
            if (index < googleQueries.lastIndex && !done && !deadlineReached) {
                paceIfNeeded(
                    produced = items.size,
                    quota = limit,
                    baseMs = X_GN_QUERY_PAUSE_MS - 150L,
                    jitterMs = 300L,
                    deadlineAtMs = deadlineAtMs,
                )
            }
        }
        if (linksByQuery.isEmpty()) {
            Log.w(
                X_TAG,
                "X google news yielded no links (queries=${googleQueries.size}, " +
                    "rssErrors=$rssErrors, throttled=$throttled)",
            )
            return finishSurface(
                EndpointBudgetPolicy.X_GOOGLE_NEWS,
                throttled = throttled,
                hadError = rssErrors > 0,
            )
        }

        // Round-robin across queries: broad topic coverage even if only the
        // first decode batches run. Each link keeps the query it came from so
        // the resolved tweet can be tagged with its discovery query.
        data class LinkRef(val link: String, val query: String)

        val orderedLinks = ArrayList<LinkRef>()
        val seenLinkIds = HashSet<String>()
        val maxLinks = linksByQuery.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLinks) {
            for ((qIndex, links) in linksByQuery.withIndex()) {
                if (i >= links.size) continue
                val link = links[i]
                val id = googleNewsArticleId(link) ?: continue
                if (seenLinkIds.add(id)) orderedLinks += LinkRef(link, googleQueries[qIndex])
            }
        }

        val pending = ArrayList<GoogleNewsRef>()
        val cachedRefs = ArrayList<LinkRef>()
        val seenArticleIds = HashSet<String>()
        for (ref in orderedLinks) {
            val articleId = googleNewsArticleId(ref.link) ?: continue
            if (!seenArticleIds.add(articleId)) continue
            val cached = GoogleNewsDecodeCache.get(articleId)
            if (cached != null) {
                extractTweetUrls(cached).firstOrNull()?.let { url ->
                    cachedRefs += LinkRef(url, ref.query)
                }
            } else {
                pending += GoogleNewsRef(articleId, ref.link, ref.query)
            }
        }

        var decodedUrls = 0
        if (cachedRefs.isNotEmpty()) {
            decodedUrls += cachedRefs.size
            cachedRefs
                .groupBy({ it.query }) { it.link }
                .forEach { (query, urls) ->
                    resolve(urls, query, EndpointBudgetPolicy.X_GOOGLE_NEWS)
                }
        }
        if (done || resolveImpossible || pending.isEmpty()) {
            return finishSurface(
                EndpointBudgetPolicy.X_GOOGLE_NEWS,
                throttled = throttled,
                hadError = rssErrors > 0,
            )
        }

        var articleAttempts = 0
        var hardFailures = rssErrors
        var blocked = false
        var failedChunksInRow = 0
        var cursor = 0
        while (cursor < pending.size &&
            articleAttempts < maxGoogleDecodes &&
            !done && !resolveImpossible && !throttled && !blocked
        ) {
            val remainingBudget = maxGoogleDecodes - articleAttempts
            val batchSize = minOf(
                XDiscoveryPolicy.GOOGLE_NEWS_DECODE_BATCH,
                remainingBudget,
                pending.size - cursor,
            )
            val batch = pending.subList(cursor, cursor + batchSize)
            cursor += batchSize

            val articles = ArrayList<GoogleNewsArticle>(batch.size)
            val articleQueries = ArrayList<String>(batch.size)
            var sub = 0
            while (sub < batch.size && !throttled && !blocked && !deadlineReached) {
                val chunk = batch.subList(
                    sub,
                    minOf(sub + X_GN_ARTICLE_CONCURRENCY, batch.size),
                )
                sub += chunk.size
                articleAttempts += chunk.size
                val results = coroutineScope {
                    chunk.map { ref -> async { fetchArticle(ref) } }.awaitAll()
                }
                var chunkParsed = 0
                for ((resultIndex, result) in results.withIndex()) {
                    when {
                        result.throttled -> throttled = true
                        result.article != null -> {
                            articles += result.article
                            articleQueries += chunk[resultIndex].query
                            chunkParsed++
                        }
                        result.error -> hardFailures++
                    }
                }
                if (chunkParsed > 0) {
                    failedChunksInRow = 0
                } else if (!throttled) {
                    failedChunksInRow++
                }
                // Two consecutive chunks with no signatures means Google is
                // softly blocking us; a single unlucky pair is retried.
                if (!throttled && failedChunksInRow >= 2) {
                    blocked = true
                    Log.w(
                        X_TAG,
                        "X google news aborted: no signatures in ${chunk.size} " +
                            "articles (attempted=$articleAttempts)",
                    )
                    break
                }
                if (!throttled && sub < batch.size && !done && !resolveImpossible) {
                    paceIfNeeded(
                        produced = items.size,
                        quota = limit,
                        baseMs = X_GN_ARTICLE_PAUSE_MS - 150L,
                        jitterMs = 300L,
                        deadlineAtMs = deadlineAtMs,
                    )
                }
            }
            // On a Google throttle/soft block do not poke the same service
            // with a batchexecute POST.
            if (throttled || blocked) break
            if (articles.isEmpty()) break

            val decoded = try {
                parseBatchExecuteUrls(
                    httpPostForm(
                        url = X_BATCH_EXECUTE_URL,
                        form = "f.req=" +
                            googleNewsDecodeBatchFreq(articles).encodeQuery(),
                        connectTimeoutMs = 8_000,
                        readTimeoutMs = 15_000,
                    ),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isThrottle(e)) {
                    throttled = true
                    telemetry.throttled("Google News decode HTTP 429")
                } else {
                    hardFailures++
                }
                Log.w(X_TAG, "X google news batch decode failed (${e.message})")
                emptyList()
            }
            if (decoded.isNotEmpty()) {
                // Response entries preserve request order. Only cache mappings
                // when every article in the batch decoded.
                if (decoded.size == articles.size) {
                    for (i in articles.indices) {
                        val url = decoded[i]
                        if (extractTweetUrls(url).isNotEmpty()) {
                            GoogleNewsDecodeCache.put(articles[i].articleId, url)
                        }
                    }
                }
                val tweetUrls = decoded.mapNotNull { extractTweetUrls(it).firstOrNull() }
                val attributed = XDiscoveryPolicy.attributeGoogleNewsUrls(
                    tweetUrls,
                    articleQueries,
                )
                decodedUrls += tweetUrls.size
                attributed
                    .groupBy({ it.second }) { it.first }
                    .forEach { (query, urls) ->
                        resolve(urls.distinct(), query, EndpointBudgetPolicy.X_GOOGLE_NEWS)
                    }
            }
            if (throttled || blocked || done || resolveImpossible || deadlineReached) break
            paceIfNeeded(
                produced = items.size,
                quota = limit,
                baseMs = X_GN_ARTICLE_PAUSE_MS - 150L,
                jitterMs = 300L,
                deadlineAtMs = deadlineAtMs,
            )
        }

        Log.d(
            X_TAG,
            "X google news: queries=${googleQueries.size} decoded=$decodedUrls " +
                "articles=$articleAttempts/${pending.size} errors=$hardFailures " +
                "videos=${items.size} throttled=$throttled blocked=$blocked",
        )
        return finishSurface(
            EndpointBudgetPolicy.X_GOOGLE_NEWS,
            throttled = throttled,
            hadError = hardFailures > 0 || blocked,
        )
    }

    private suspend fun fetchArticle(ref: GoogleNewsRef): ArticleResult {
        return try {
            val timeouts = if (deadlineAtMs != null) {
                FetchBudgetPolicy.requestTimeouts(
                    6_000,
                    10_000,
                    deadlineAtMs,
                    System.currentTimeMillis(),
                )
            } else {
                6_000 to 10_000
            }
            if (timeouts.first <= 0) return ArticleResult(error = true)
            val html = httpGetString(
                url = ref.link,
                accept = "text/html",
                connectTimeoutMs = timeouts.first,
                readTimeoutMs = timeouts.second,
            )
            val article = parseGoogleNewsArticle(html, ref.articleId)
            if (article == null) {
                Log.w(
                    X_TAG,
                    "X google news article had no signature (${html.length} chars, " +
                        "${ref.link.take(80)})",
                )
                ArticleResult(error = true)
            } else {
                ArticleResult(article = article)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (isThrottle(e)) {
                telemetry.throttled("Google News article HTTP 429")
                Log.w(X_TAG, "X google news article throttled (HTTP 429)")
                ArticleResult(throttled = true)
            } else {
                Log.w(X_TAG, "X google news article failed (${e.message})")
                ArticleResult(error = true)
            }
        }
    }

    // ------------------------------------------------------------------
    // Bing News: paginated SERP HTML carries literal x.com/status links (no
    // decode step). The video-intent query raises the video hit rate.
    // ------------------------------------------------------------------

    suspend fun discoverViaBing(): Boolean {
        val bingQueries = queries.take(XDiscoveryPolicy.BING_MAX_QUERIES)
        val seenUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val urlsFound = java.util.concurrent.atomic.AtomicInteger(0)
        val pagesOk = java.util.concurrent.atomic.AtomicInteger(0)
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val throttled = java.util.concurrent.atomic.AtomicBoolean(false)

        // Collect and resolve concurrently: each page's fresh tweet URLs start
        // resolving immediately through the shared Fx/vx resolver semaphore
        // while later query chunks keep fetching, so collection latency does
        // not subtract from the wall-clock resolve window.
        val resolveJobs = java.util.Collections.synchronizedList(ArrayList<Deferred<Int>>())
        coroutineScope {
            bingQueries.chunked(4).forEach { chunk ->
                if (done || resolveImpossible || deadlineReached || throttled.get()) {
                    return@coroutineScope
                }
                chunk.map { query ->
                    async {
                        for (page in 0 until XDiscoveryPolicy.BING_MAX_PAGES) {
                            if (done || resolveImpossible || deadlineReached || throttled.get()) break
                            val first = 1 + page * 10
                            try {
                                val html = httpGetString(
                                    url = XDiscoveryPolicy.bingNewsUrl(query, first),
                                    accept = "text/html",
                                    connectTimeoutMs = 3_500,
                                    readTimeoutMs = 5_500,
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
                if (!done && !resolveImpossible && !deadlineReached && !throttled.get()) {
                    paceIfNeeded(
                        produced = items.size,
                        quota = limit,
                        baseMs = 50L,
                        jitterMs = 50L,
                        deadlineAtMs = deadlineAtMs,
                    )
                }
            }
            // Wait for in-flight resolves only while they can still contribute;
            // the source deadline cancels the whole scope once it elapses.
            resolveJobs.toList().awaitAll()
        }
        Log.d(
            X_TAG,
            "X bing news: queries=${bingQueries.size} pagesOk=${pagesOk.get()} urls=${urlsFound.get()} " +
                "errors=${errors.get()} videos=${items.size} throttled=${throttled.get()}",
        )
        return finishSurface(
            EndpointBudgetPolicy.X_BING_NEWS,
            throttled = throttled.get(),
            hadError = errors.get() > 0,
        )
    }

    // ------------------------------------------------------------------
    // Brave Search: quoted dork + opaque /go/v1 wrapper resolution.
    // ------------------------------------------------------------------

    suspend fun discoverViaBrave(): Boolean {
        val braveQueries = queries.take(XDiscoveryPolicy.BRAVE_MAX_QUERIES)
        val seenUrls = HashSet<String>()
        var serpOk = 0
        var urlsFound = 0
        var throttled = false

        var errors = 0
        for ((qi, query) in braveQueries.withIndex()) {
            if (done || resolveImpossible || deadlineReached) break
            try {
                val serp = "https://search.brave.com/search?q=" +
                    ("site:x.com \"$query\"").encodeQuery()
                val html = httpGetString(
                    url = serp,
                    accept = "text/html",
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 15_000,
                )
                serpOk++
                val direct = extractTweetUrls(html).filter { seenUrls.add(it) }
                if (direct.isNotEmpty()) {
                    urlsFound += direct.size
                    resolve(direct, query, EndpointBudgetPolicy.X_BRAVE_SEARCH)
                }
                if (!done && !resolveImpossible) {
                    val wrapperUrls = ArrayList<String>()
                    for (wrapper in extractBraveGoLinks(html).take(X_MAX_GO_LINKS)) {
                        if (done || resolveImpossible) break
                        try {
                            httpHeadLocation(wrapper, referer = serp)
                                ?.let { extractTweetUrls(it).firstOrNull() }
                                ?.takeIf { seenUrls.add(it) }
                                ?.let { wrapperUrls += it }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(X_TAG, "X brave /go/v1 resolve failed (${e.message})")
                        }
                        paceIfNeeded(
                            produced = items.size,
                            quota = limit,
                            baseMs = 200L,
                            jitterMs = 150L,
                            deadlineAtMs = deadlineAtMs,
                        )
                    }
                    if (wrapperUrls.isNotEmpty()) {
                        urlsFound += wrapperUrls.size
                        resolve(wrapperUrls, query, EndpointBudgetPolicy.X_BRAVE_SEARCH)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isThrottle(e)) {
                    throttled = true
                    telemetry.throttled("Brave Search HTTP 429")
                    break
                }
                errors++
                Log.w(X_TAG, "X brave search \"$query\" failed (${e.message})")
            }
            if (qi < braveQueries.lastIndex && !done && !resolveImpossible) {
                paceIfNeeded(
                    produced = items.size,
                    quota = limit,
                    baseMs = 320L,
                    jitterMs = 180L,
                    deadlineAtMs = deadlineAtMs,
                )
            }
        }
        Log.d(
            X_TAG,
            "X brave: queries=${braveQueries.size} serpOk=$serpOk urls=$urlsFound " +
                "videos=${items.size} throttled=$throttled",
        )
        return finishSurface(
            EndpointBudgetPolicy.X_BRAVE_SEARCH,
            throttled = throttled,
            hadError = errors > 0,
        )
    }

    // ------------------------------------------------------------------
    // DuckDuckGo HTML fallback.
    // ------------------------------------------------------------------

    suspend fun discoverViaDdg(): Boolean {
        val ddgQueries = queries.take(XDiscoveryPolicy.DDG_MAX_QUERIES)
        val seenUrls = HashSet<String>()
        var urlsFound = 0
        var pagesOk = 0
        var throttled = false

        var errors = 0
        for ((qi, query) in ddgQueries.withIndex()) {
            if (done || resolveImpossible || deadlineReached) break
            try {
                val html = httpGetString(
                    url = "https://html.duckduckgo.com/html/?q=" +
                        ("site:x.com $query").encodeQuery(),
                    accept = "text/html",
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 15_000,
                )
                pagesOk++
                val fresh = extractTweetUrls(html).filter { seenUrls.add(it) }
                if (fresh.isNotEmpty()) {
                    urlsFound += fresh.size
                    resolve(fresh, query, EndpointBudgetPolicy.X_DDG_SEARCH)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isThrottle(e)) {
                    throttled = true
                    telemetry.throttled("DuckDuckGo HTTP 429")
                    break
                }
                errors++
                Log.w(X_TAG, "X ddg search \"$query\" failed (${e.message})")
            }
            if (qi < ddgQueries.lastIndex && !done && !resolveImpossible) {
                paceIfNeeded(
                    produced = items.size,
                    quota = limit,
                    baseMs = 320L,
                    jitterMs = 180L,
                    deadlineAtMs = deadlineAtMs,
                )
            }
        }
        Log.d(
            X_TAG,
            "X ddg: queries=${ddgQueries.size} pagesOk=$pagesOk urls=$urlsFound " +
                "videos=${items.size} throttled=$throttled",
        )
        return finishSurface(
            EndpointBudgetPolicy.X_DDG_SEARCH,
            throttled = throttled,
            hadError = errors > 0,
        )
    }
}
