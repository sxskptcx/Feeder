package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.feed.StreamResolver
import com.example.feeder.preference.HiddenGemPolicy
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.random.Random

/** Result of one query-only X discovery run, including real endpoint health. */
data class XFetchOutcome(
    val items: List<FeedItem> = emptyList(),
    /** Each search endpoint actually tried, mapped to whether it worked. */
    val endpointOutcomes: Map<String, Boolean> = emptyMap(),
    val resolverAttempted: Boolean = false,
    val resolverSuccess: Boolean? = null,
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
 * vlogs. Once eats exist (Phase 3.0d), most hints come from the user's menu,
 * profile facets and eaten titles, while one exploration slot per platform
 * keeps the feed from converging.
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
 *  - TikTok:    yt-dlp --flat-playlist over random public creator pages —
 *               strictly rate-protected (3h cooldown, max 6 items/batch).
 */
object PlatformFetchers {
    private const val TAG = "PlatformFetchers"

    /** Broad scopes for query-driven Reddit search (never query-derived). */
    private val REDDIT_QUERY_SCOPES = listOf(
        "mealtimevideos", "videos", "Documentaries", "interestingasfuck",
        "nextfuckinglevel", "BeAmazed", "ArtisanVideos", "SmarterEveryDay",
    )

    // ------------------------------------------------------------------
    // YouTube
    // ------------------------------------------------------------------

    suspend fun fetchYouTube(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<String> = emptyList(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            val all = linkedMapOf<String, FeedItem>()
            // Phase 3.0d: preference-aware once the user has eaten something;
            // the first run (empty taste) stays fully random, and one slot is
            // always reserved for exploration.
            // C1: the routed query mix is searched directly when present
            // (it covers menu, adjacent and AI seeds); the taste
            // policy stays as the fallback for callers without a mix.
            val searchTerms = if (queries.isNotEmpty()) {
                // A balanced sample of this platform's routed slice: the mix
                // already carries count-exact menu/AI shares, so a uniform
                // sample preserves them (no junk exists to avoid).
                queries.shuffled(Random).take(4)
            } else {
                DiscoveryQueryPolicy.youtubeQueries(taste, 3, Random)
            }
            android.util.Log.d(
                "PlatformFetchers",
                "YouTube queries: " + searchTerms.joinToString(" | "),
            )
            var lastError: Exception? = null
            for (query in searchTerms) {
                if (all.size >= limit) break
                val duration = listOf("short", "medium", "long", "").random(Random)
                // Invidious /api/v1/search accepts sort=relevance,
                // upload_date or view_count (documented; "views"/"date" are
                // not valid values and were silently ignored). upload_date +
                // random page/date filter makes old and low-view uploads as
                // reachable as popular ones.
                val sort = listOf("relevance", "upload_date", "view_count").random(Random)
                val date = listOf("", "hour", "today", "week", "month", "year").random(Random)
                val page = 1 + Random.nextInt(5)
                val q = buildString {
                    append("q=").append(query.encodeQuery())
                    append("&type=video")
                    if (duration.isNotEmpty()) append("&duration=").append(duration)
                    if (date.isNotEmpty()) append("&date=").append(date)
                    append("&sort=").append(sort)
                    append("&page=").append(page)
                    append("&region=US")
                }
                var parsed = emptyList<FeedItem>()
                for (base in DiscoverySources.INVIDIOUS_BASES) {
                    try {
                        val body = httpGetString(
                            url = "$base/api/v1/search?$q",
                            connectTimeoutMs = 4_000,
                            readTimeoutMs = 8_000,
                        )
                        parsed = parseInvidiousVideoArray(body)
                        if (parsed.isNotEmpty()) {
                            lastError = null
                            break
                        }
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                for (item in tagDiscoveryQuery(parsed, query).shuffled(Random)) {
                    all.putIfAbsent(item.pageUrl, item)
                }
            }
            if (all.isEmpty()) {
                throw lastError ?: Exception("All Invidious instances returned no videos")
            }
            all.values.shuffled(Random).take(limit).also {
                Log.i(
                    TAG,
                    "YouTube discovered ${it.size} candidates (asked $limit, queries=$queries)",
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "YouTube discovery failed", e)
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Reddit — Arctic Shift archive (no auth, not reddit.com, so no 403).
    // Random video-heavy subreddit, or a random full-text query.
    // ------------------------------------------------------------------

    suspend fun fetchReddit(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<String> = emptyList(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            // Phase 3.0d: eaten subreddits first, then curated matches, with
            // at least one exploratory community per run.
            val subs = DiscoveryQueryPolicy.redditCommunities(taste, 4, Random)
            // Random video-heavy subreddits; try up to four per run for
            // variety and to survive an empty/timeout window on one sub.
            // Arctic Shift rejects `query=` without author/subreddit and only
            // supports sort_type=default|created_utc, so use created_utc with
            // a RANDOM archive time window (not just the newest/popular posts).
            val all = linkedMapOf<String, FeedItem>()
            val nowSec = System.currentTimeMillis() / 1000L
            // Arctic Shift intermittently answers 422 ("Timeout. Maybe slow
            // down a bit") and deep-archive windows can contain no native
            // videos; cap total requests at 6 and rotate through the chosen
            // subreddits/windows until a batch is collected.
            var requests = 0
            val maxRequests = 6
            // When query jobs run, keep two requests for the scope fallback:
            // the text search is the part that times out (422).
            val queryPhaseBudget = if (queries.isNotEmpty()) maxRequests - 2 else maxRequests

            // C2: query-driven search. Arctic Shift rejects query= without a
            // subreddit scope, so broad video-heavy scopes are rotated and the
            // QUERY does the selection. The scope is never derived from the query.
            val jobs: List<Pair<String, String?>> = if (queries.isNotEmpty()) {
                val scopes = REDDIT_QUERY_SCOPES
                queries.take(4).mapIndexed { index, query ->
                    scopes[(index + Random.nextInt(scopes.size)) % scopes.size] to query
                }
            } else {
                subs.map { it to null }
            }
            var queryAbandoned = false
            for ((sub, query) in jobs) {
                if (all.size >= limit || requests >= queryPhaseBudget || queryAbandoned) break
                var requestsForSub = 0
                while (requestsForSub < 2 && requests < queryPhaseBudget &&
                    all.size < limit && !queryAbandoned
                ) {
                    requestsForSub++
                    requests++
                    val (after, before) = DiscoveryPolicy.randomArchiveWindow(nowSec, Random)
                    try {
                        val parsed = arcticShiftSearch(sub, query, after, before)
                        if (parsed.isNotEmpty()) {
                            for (item in tagDiscoveryQuery(parsed, query).shuffled(Random)) {
                                all.putIfAbsent(item.pageUrl, item)
                            }
                            break
                        }
                    } catch (e: Exception) {
                        Log.w(
                        TAG,
                        "Reddit r/$sub${query?.let { " q=\"$it\"" } ?: ""} attempt " +
                            "$requestsForSub failed (${e.message})",
                    )
                        // Arctic Shift text search times out systemically
                        // (422): one failure is enough to spend the rest of the
                        // budget on scopes, which do work.
                        queryAbandoned = true
                        delay(700)
                    }
                    delay(250)
                }
            }
            // C2 fallback: Arctic Shift text search times out (422) often, so
            // when the query jobs yielded nothing, rotate a couple of
            // video-heavy scopes with no query - the path the TikTok mirror
            // uses successfully.
            var usedScopeFallback = false
            if (queries.isNotEmpty() && all.size < limit) {
                usedScopeFallback = true
                // The video-heavy pool, not the generic query scopes: measured
                // Dec 2026, 100 recent posts of r/nextfuckinglevel held 77
                // native reddit videos and r/TikTokCringe 52, while r/videos
                // and r/Documentaries held none.
                for (sub in DiscoverySources.REDDIT_SUBREDDITS.shuffled(Random).take(4)) {
                    if (requests >= maxRequests || all.size >= limit) break
                    requests++
                    val (after, before) = DiscoveryPolicy.randomArchiveWindow(nowSec, Random)
                    try {
                        val parsed = arcticShiftSearch(sub, null, after, before)
                        for (item in tagDiscoveryQuery(parsed, "r/$sub").shuffled(Random)) {
                            all.putIfAbsent(item.pageUrl, item)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Reddit r/$sub scope fallback failed (${e.message})")
                        delay(700)
                    }
                    delay(250)
                }
            }
            all.values.shuffled(Random).take(limit).also {
                Log.i(
                    TAG,
                    "Reddit discovered ${it.size} candidates (asked $limit, " +
                        if (queries.isNotEmpty()) {
                            "queries=${queries.take(4).joinToString(" | ")}" +
                                if (usedScopeFallback) " + scope fallback" else ""
                        } else {
                            "subs=${subs.joinToString(",") { "r/$it" }}"
                        } + ")",
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Reddit discovery failed", e)
            emptyList()
        }
    }

    /** One Arctic Shift posts search; [query] is optional (scope does select). */
    private suspend fun arcticShiftSearch(
        sub: String,
        query: String?,
        after: Long,
        before: Long,
    ): List<FeedItem> {
        val body = httpGetString(
            url = "https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=" +
                sub.encodeQuery() +
                (query?.let { "&query=" + it.encodeQuery() } ?: "") +
                "&limit=100&sort_type=created_utc&sort=desc" +
                "&after=$after&before=$before",
            connectTimeoutMs = 8_000,
            readTimeoutMs = 15_000,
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
        queries: List<String> = emptyList(),
        primaryEndpoint: String? = null,
        readyEndpoints: Set<String>? = null,
    ): XFetchOutcome {
        if (limit <= 0) return XFetchOutcome()
        // No query mix means no X discovery: walking accounts is not a source.
        if (queries.isEmpty()) return XFetchOutcome()
        val searchable = XDiscoveryPolicy.searchableQueries(queries)
        if (searchable.isEmpty()) return XFetchOutcome()
        val ready = readyEndpoints ?: EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet()
        val order = XDiscoveryPolicy.engineOrder(primaryEndpoint, ready)
        if (order.isEmpty()) return XFetchOutcome()

        val run = XDiscoveryRun(limit, searchable.shuffled(Random))
        val outcomes = LinkedHashMap<String, Boolean>()
        for (engineId in order) {
            if (run.done || run.resolveImpossible) break
            val success = when (engineId) {
                EndpointBudgetPolicy.X_GOOGLE_NEWS -> run.discoverViaGoogleNews()
                EndpointBudgetPolicy.X_BING_NEWS -> run.discoverViaBing()
                EndpointBudgetPolicy.X_BRAVE_SEARCH -> run.discoverViaBrave()
                EndpointBudgetPolicy.X_DDG_SEARCH -> run.discoverViaDdg()
                else -> null
            } ?: continue
            outcomes[engineId] = success
            if (!run.done && !run.resolveImpossible) delay(150)
        }
        val items = run.items.values.shuffled(Random).take(limit)
        Log.i(
            TAG,
            "X discovered ${items.size} candidates (asked $limit, " +
                "engines=${outcomes.entries.joinToString(",") { "${it.key}=${if (it.value) "ok" else "fail"}" }}, " +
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
        )
    }

    // ------------------------------------------------------------------
    // Instagram — discover reel URLs via web search (Bing HTML first,
    // DuckDuckGo lite/html fallback) over a random tag; yt-dlp profile
    // enumeration is login-gated in 2026. Single reels are resolved at
    // playback via the working yt-dlp path. Best-effort with the 30-min
    // platform cooldown.
    // ------------------------------------------------------------------

    suspend fun fetchInstagram(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<String> = emptyList(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            // C4: only searchable routed queries (a nonsense entry can never
            // return a post). Menu/random tags come FIRST so a fresh install
            // still has usable tags before the model seeds arrive.
            val tagCount = if (limit >= 10) 3 else 2
            val tagPool = DiscoveryQueryPolicy.instagramTags(taste, tagCount, Random)
            val tags = (tagPool + queries.filter { isSearchableQuery(it) }.shuffled(Random))
                .distinct()
                .take(tagCount)
            val all = linkedMapOf<String, FeedItem>()
            for (tag in tags) {
                if (all.size >= limit) break
                val tagQuery = tag
                // Bing HTML is the reliable no-login source here (DDG often
                // answers 202 challenge pages from flagged IPs). Quote the
                // literal reel path so indexed reel URLs appear in results.
                val bingQuery = "%22instagram.com%2Freel%2F%22+${tag.encodeQuery()}"
                val bingVideoQuery = "instagram+reel+${tag.encodeQuery()}"
                val ddgQuery = "site%3Ainstagram.com%2Freel+${tag.encodeQuery()}"
                var items = runCatching {
                    parseInstagramLinks(
                        httpGetString(
                            url = "https://www.bing.com/search?q=$bingQuery" +
                                "&setlang=en-US&cc=US&mkt=en-US",
                            accept = "text/html",
                            connectTimeoutMs = 6_000,
                            readTimeoutMs = 10_000,
                        ),
                        limit * 3,
                    )
                }.getOrElse { emptyList() }
                if (items.size < limit) {
                    // Bing's VIDEO search indexes many more IG post URLs than
                    // its web search (verified Dec 2026); the desktop UA matters.
                    items += runCatching {
                        parseInstagramLinks(
                            httpGetString(
                                url = "https://www.bing.com/videos/search?q=$bingVideoQuery" +
                                    "&setlang=en-US",
                                accept = "text/html",
                                connectTimeoutMs = 6_000,
                                readTimeoutMs = 12_000,
                                userAgent = DESKTOP_SEARCH_UA,
                            ),
                            limit * 3,
                        )
                    }.getOrElse { emptyList() }
                    items = items.distinctBy { it.pageUrl }
                }
                if (items.size < limit) {
                    // DDG lite then html as fallbacks when Bing yields little.
                    for (ddgBase in listOf(
                        "https://lite.duckduckgo.com/lite/?q=",
                        "https://html.duckduckgo.com/html/?q=",
                    )) {
                        if (items.size >= limit) break
                        items += runCatching {
                            parseInstagramLinks(
                                httpGetString(
                                    url = ddgBase + ddgQuery,
                                    accept = "text/html",
                                    connectTimeoutMs = 6_000,
                                    readTimeoutMs = 10_000,
                                ),
                                limit * 3,
                            )
                        }.getOrElse { emptyList() }
                        items = items.distinctBy { it.pageUrl }
                    }
                }
                for (item in tagDiscoveryQuery(items, tagQuery).shuffled(Random)) {
                    all.putIfAbsent(item.pageUrl, item)
                }
            }
            all.values.shuffled(Random).take(limit).also {
                Log.i(
                    TAG,
                    "Instagram discovered ${it.size} candidates (asked $limit, " +
                        (if (queries.isNotEmpty()) "queries=" else "tags=") +
                        tags.joinToString(",") + ")",
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Instagram discovery failed", e)
            emptyList()
        }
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
        queries: List<String> = emptyList(),
    ): List<FeedItem> {
        if (queries.isNotEmpty()) return fetchTikTokByQueries(limit, queries)
        if (limit <= 0) return emptyList()
        val count = limit.coerceAtMost(TikTokCooldown.MAX_PER_BATCH)
        return try {
            // Phase 3.0d: eaten creators first, then curated matches, plus one
            // exploratory creator per run.
            val users = DiscoveryQueryPolicy.tiktokCreators(taste, 2, Random)
            val all = mutableListOf<FeedItem>()
            for (user in users) {
                try {
                    val json = StreamResolver.dumpFlatPlaylist(
                        pageUrl = "https://www.tiktok.com/@$user",
                        maxItems = count,
                    )
                    all += parseFlatPlaylist(json).filter { it.source == "TIKTOK" }
                } catch (e: Exception) {
                    Log.w(TAG, "TikTok flat-playlist failed for @$user", e)
                }
                if (all.size >= count) break
            }
            all.distinctBy { it.pageUrl }.shuffled(Random).take(count).also {
                Log.i(TAG, "TikTok discovered ${it.size} candidates (users=${users.size})")
            }
        } catch (e: Exception) {
            Log.w(TAG, "TikTok discovery failed", e)
            emptyList()
        }
    }

    /**
     * C5 query path: quoted dorks on Brave Search (the one engine that returned
     * real TikTok URLs in the probe), URL extraction including the opaque
     * /go/v1 wrappers, then just-in-time resolution at playback. Brave's HTML
     * surface rate-limits hard, so at most two queries run and Bing's video
     * search backs each one up. Never derives anything from a creator.
     */
    private suspend fun fetchTikTokByQueries(
        limit: Int,
        queries: List<String>,
    ): List<FeedItem> {
        val all = LinkedHashMap<String, FeedItem>()
        var braveBlocked = false
        for (query in queries.take(2)) {
            if (all.size >= limit) break
            var brave = emptyList<String>()
            if (!braveBlocked) {
                try {
                    brave = braveTikTokUrls(braveUrl("\"tiktok.com/@\" \"video/\" $query"))
                } catch (e: Exception) {
                    Log.w(TAG, "TikTok dork \"$query\" failed (${e.message})")
                    // A 429 is the engine's own backoff signal: stop asking
                    // Brave this run, but let the Bing fallback still run.
                    if (e.message?.contains("429") == true) braveBlocked = true
                }
            }
            val urls = brave.ifEmpty {
                try {
                    bingVideoTikTokUrls(query)
                } catch (e: Exception) {
                    Log.w(TAG, "TikTok bing fallback \"$query\" failed (${e.message})")
                    emptyList()
                }
            }
            for (url in urls) {
                if (all.size >= limit) break
                all.putIfAbsent(url, tagDiscoveryQuery(listOf(tiktokItem(url)), query).first())
            }
            delay(400)
        }
        Log.i(
            TAG,
            "TikTok discovered ${all.size} (asked $limit, " +
                "queries=${queries.take(2).joinToString(" | ")})",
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
    suspend fun fetchTikTokCreatorEmbed(creators: List<String>, limit: Int): SnowballResult {
        if (limit <= 0 || creators.isEmpty()) return SnowballResult(emptyList(), emptyList())
        val all = LinkedHashMap<String, FeedItem>()
        val polled = ArrayList<String>()
        for (creator in creators) {
            if (all.size >= limit) break
            try {
                val html = httpGetString(
                    url = "https://www.tiktok.com/embed/@$creator",
                    accept = "text/html",
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 15_000,
                )
                polled += creator
                // Shuffled: the page order is stable, so taking the same
                // first N every poll would never reach the older videos once
                // the newest ones are in the pool.
                for (url in extractTikTokUrls(html).shuffled(Random)) {
                    if (all.size >= limit) break
                    all.putIfAbsent(url, tagDiscoveryQuery(listOf(tiktokItem(url)), "@$creator (embed)").first())
                }
            } catch (e: Exception) {
                Log.w(TAG, "TikTok embed @$creator failed (${e.message})")
            }
            delay(300)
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
    suspend fun fetchTikTokWayback(creators: List<String>, limit: Int): List<FeedItem> {
        if (limit <= 0 || creators.isEmpty()) return emptyList()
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
                Log.w(TAG, "TikTok wayback @$creator failed (${e.message})")
            }
            delay(400)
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
    private suspend fun braveTikTokUrls(serpUrl: String): List<String> {
        serpCache.get(serpUrl)?.let { return it }
        val html = httpGetString(
            url = serpUrl,
            accept = "text/html",
            connectTimeoutMs = 8_000,
            readTimeoutMs = 15_000,
        )
        val found = LinkedHashSet(extractTikTokUrls(html))
        for (wrapper in extractBraveGoLinks(html).take(MAX_GO_LINKS)) {
            try {
                httpHeadLocation(wrapper, referer = serpUrl)
                    ?.let { tiktokVideoUrl(it) }
                    ?.let { found += it }
            } catch (e: Exception) {
                Log.w(TAG, "Brave /go/v1 resolve failed (${e.message})")
            }
            delay(250)
        }
        val result = found.toList()
        serpCache.put(serpUrl, result)
        return result
    }

    /**
     * Bing's video search as the Brave backup. It returns many literal TikTok
     * video URLs for a topic query (verified Dec 2026) but does not honor a
     * creator handle, so it is general-discovery fallback only. The desktop UA
     * matters: the mobile page carries a fraction of the links.
     */
    private suspend fun bingVideoTikTokUrls(query: String): List<String> {
        val html = httpGetString(
            url = "https://www.bing.com/videos/search?q=" +
                ("tiktok $query").encodeQuery() + "&setlang=en-US",
            accept = "text/html",
            connectTimeoutMs = 8_000,
            readTimeoutMs = 15_000,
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
private const val X_FX_CONCURRENCY = 3
private const val X_FX_PAUSE_MS = 250L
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
) {
    val items = LinkedHashMap<String, FeedItem>()
    private val attemptedTweetUrls = HashSet<String>()
    private val maxResolves = XDiscoveryPolicy.fxResolveBudget(limit)
    private val maxGoogleDecodes = XDiscoveryPolicy.googleDecodeBudget(limit)

    var resolverRequests = 0
        private set
    var resolverOk = 0
        private set
    var resolverErrors = 0
        private set
    var resolverThrottled = false
        private set

    val done: Boolean get() = items.size >= limit
    val resolveImpossible: Boolean
        get() = resolverThrottled ||
            resolverRequests >= maxResolves ||
            (resolverRequests > 0 && resolverOk == 0 && resolverErrors > 0)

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

    /** Resolve fresh tweet URLs through FxTwitter; returns videos added. */
    suspend fun resolve(urls: List<String>, viaQuery: String? = null): Int {
        val fresh = urls.asSequence()
            .mapNotNull { extractTweetUrls(it).firstOrNull() ?: it.takeIf { u -> u.startsWith("https://x.com/") } }
            .distinct()
            .filter { attemptedTweetUrls.add(it) }
            .toList()
        if (fresh.isEmpty()) return 0
        var added = 0
        var index = 0
        while (index < fresh.size && !done && !resolveImpossible) {
            val budget = maxResolves - resolverRequests
            if (budget <= 0) break
            val size = minOf(X_FX_CONCURRENCY, fresh.size - index, budget)
            val chunk = fresh.subList(index, index + size)
            index += size
            val results = coroutineScope {
                chunk.map { url -> async { resolveOne(url) } }.awaitAll()
            }
            resolverRequests += chunk.size
            for (result in results) {
                when {
                    result.throttled -> {
                        resolverThrottled = true
                        resolverErrors++
                    }
                    result.error -> resolverErrors++
                    result.ok -> resolverOk++
                }
                result.item?.let { item ->
                    val tagged = tagDiscoveryQuery(listOf(item), viaQuery).first()
                    if (items.putIfAbsent(tagged.pageUrl, tagged) == null) added++
                }
            }
            if (!done && !resolveImpossible) delay(X_FX_PAUSE_MS)
        }
        return added
    }

    private suspend fun resolveOne(tweetUrl: String): FxResult {
        return try {
            val body = httpGetString(
                url = fxTwitterApiUrl(tweetUrl),
                accept = "application/json",
                connectTimeoutMs = 6_000,
                readTimeoutMs = 10_000,
            )
            FxResult(item = parseFxTwitterPost(body, tweetUrl), ok = true)
        } catch (e: HttpStatusException) {
            when (e.status) {
                // Item-level FxTwitter outcomes (private/protected/removed
                // tweet): the API answered correctly, this URL just is not a
                // public video. Never counts against endpoint health.
                401, 403, 404, 410 -> FxResult(ok = true)
                429 -> {
                    Log.w(X_TAG, "FxTwitter rate-limited (HTTP 429)")
                    FxResult(throttled = true)
                }
                else -> {
                    Log.w(X_TAG, "FxTwitter HTTP ${e.status} for $tweetUrl")
                    FxResult(error = true)
                }
            }
        } catch (e: Exception) {
            Log.w(X_TAG, "FxTwitter failed for $tweetUrl (${e.message})")
            FxResult(error = true)
        }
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
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 15_000,
                )
                val links = parseGoogleNewsLinks(
                    rss,
                    XDiscoveryPolicy.GOOGLE_NEWS_LINKS_PER_QUERY,
                )
                if (links.isNotEmpty()) linksByQuery += links
            } catch (e: Exception) {
                if (isThrottle(e)) {
                    throttled = true
                    break
                }
                rssErrors++
                Log.w(X_TAG, "X google news rss \"$query\" failed (${e.message})")
            }
            if (index < googleQueries.lastIndex) delay(X_GN_QUERY_PAUSE_MS)
        }
        if (linksByQuery.isEmpty()) {
            Log.w(
                X_TAG,
                "X google news yielded no links (queries=${googleQueries.size}, " +
                    "rssErrors=$rssErrors, throttled=$throttled)",
            )
            return false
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
                .forEach { (query, urls) -> resolve(urls, query) }
        }
        if (done || resolveImpossible || pending.isEmpty()) {
            return !throttled && decodedUrls > 0
        }

        var articleAttempts = 0
        var hardFailures = rssErrors
        var blocked = false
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
            var sub = 0
            while (sub < batch.size && !throttled && !blocked) {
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
                for (result in results) {
                    when {
                        result.throttled -> throttled = true
                        result.article != null -> {
                            articles += result.article
                            chunkParsed++
                        }
                        result.error -> hardFailures++
                    }
                }
                // Two consecutive articles with no signature means Google is
                // serving a soft-blocked/basic page (or has started limiting
                // us). Stop probing instead of walking the whole candidate
                // list into a hard 429 - the worker records the backoff and
                // other ready X surfaces still fill the batch.
                if (!throttled && chunkParsed == 0) {
                    blocked = true
                    Log.w(
                        X_TAG,
                        "X google news aborted: no signatures in ${chunk.size} " +
                            "articles (attempted=$articleAttempts)",
                    )
                    break
                }
                if (!throttled && sub < batch.size && !done && !resolveImpossible) {
                    delay(X_GN_ARTICLE_PAUSE_MS)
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
                if (isThrottle(e)) {
                    throttled = true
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
                val tweetUrls = decoded.mapNotNull { extractTweetUrls(it).firstOrNull() }.distinct()
                decodedUrls += tweetUrls.size
                resolve(tweetUrls, pending.firstOrNull()?.query)
            }
            if (throttled || blocked || done || resolveImpossible) break
            delay(X_GN_ARTICLE_PAUSE_MS)
        }

        Log.d(
            X_TAG,
            "X google news: queries=${googleQueries.size} decoded=$decodedUrls " +
                "articles=$articleAttempts/${pending.size} errors=$hardFailures " +
                "videos=${items.size} throttled=$throttled blocked=$blocked",
        )
        return !throttled && !blocked && decodedUrls > 0
    }

    private suspend fun fetchArticle(ref: GoogleNewsRef): ArticleResult {
        return try {
            val html = httpGetString(
                url = ref.link,
                accept = "text/html",
                connectTimeoutMs = 8_000,
                readTimeoutMs = 15_000,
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
            if (isThrottle(e)) {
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
        val seenUrls = HashSet<String>()
        var urlsFound = 0
        var pagesOk = 0
        var throttled = false
        var errors = 0

        outer@ for ((qi, query) in bingQueries.withIndex()) {
            if (done || resolveImpossible) break
            for (page in 0 until XDiscoveryPolicy.BING_MAX_PAGES) {
                if (done || resolveImpossible) break@outer
                val first = 1 + page * 10
                try {
                    val html = httpGetString(
                        url = XDiscoveryPolicy.bingNewsUrl(query, first),
                        accept = "text/html",
                        connectTimeoutMs = 6_000,
                        readTimeoutMs = 12_000,
                    )
                    pagesOk++
                    val urls = extractTweetUrls(html)
                    if (urls.isEmpty()) break
                    val fresh = urls.filter { seenUrls.add(it) }
                    if (fresh.isEmpty()) break
                    urlsFound += fresh.size
                    resolve(fresh, query)
                } catch (e: Exception) {
                    if (isThrottle(e)) {
                        throttled = true
                        break@outer
                    }
                    errors++
                    Log.w(X_TAG, "X bing news \"$query\" first=$first failed (${e.message})")
                    break
                }
                if (page < XDiscoveryPolicy.BING_MAX_PAGES - 1 &&
                    !done && !resolveImpossible
                ) {
                    delay(X_BING_PAGE_PAUSE_MS)
                }
            }
            if (qi < bingQueries.lastIndex && !done && !resolveImpossible && !throttled) {
                delay(X_BING_QUERY_PAUSE_MS)
            }
        }
        Log.d(
            X_TAG,
            "X bing news: queries=${bingQueries.size} pagesOk=$pagesOk urls=$urlsFound " +
                "errors=$errors videos=${items.size} throttled=$throttled",
        )
        return !throttled && pagesOk > 0 && urlsFound > 0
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

        for ((qi, query) in braveQueries.withIndex()) {
            if (done || resolveImpossible) break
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
                    resolve(direct, query)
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
                            Log.w(X_TAG, "X brave /go/v1 resolve failed (${e.message})")
                        }
                        delay(250)
                    }
                    if (wrapperUrls.isNotEmpty()) {
                        urlsFound += wrapperUrls.size
                        resolve(wrapperUrls, query)
                    }
                }
            } catch (e: Exception) {
                if (isThrottle(e)) {
                    throttled = true
                    break
                }
                Log.w(X_TAG, "X brave search \"$query\" failed (${e.message})")
            }
            if (qi < braveQueries.lastIndex && !done && !resolveImpossible) delay(400)
        }
        Log.d(
            X_TAG,
            "X brave: queries=${braveQueries.size} serpOk=$serpOk urls=$urlsFound " +
                "videos=${items.size} throttled=$throttled",
        )
        return !throttled && serpOk > 0 && urlsFound > 0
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

        for ((qi, query) in ddgQueries.withIndex()) {
            if (done || resolveImpossible) break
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
                    resolve(fresh, query)
                }
            } catch (e: Exception) {
                if (isThrottle(e)) {
                    throttled = true
                    break
                }
                Log.w(X_TAG, "X ddg search \"$query\" failed (${e.message})")
            }
            if (qi < ddgQueries.lastIndex && !done && !resolveImpossible) delay(400)
        }
        Log.d(
            X_TAG,
            "X ddg: queries=${ddgQueries.size} pagesOk=$pagesOk urls=$urlsFound " +
                "videos=${items.size} throttled=$throttled",
        )
        return !throttled && pagesOk > 0 && urlsFound > 0
    }
}
