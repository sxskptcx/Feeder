package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.feed.StreamResolver
import com.example.feeder.preference.HiddenGemPolicy
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.delay
import kotlin.random.Random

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
 *  - X:         syndication embed-widget profile timeline (Nitter is dead):
 *               syndication.twitter.com/srv/timeline-profile/... HTML with
 *               __NEXT_DATA__, falling back to the cdn JSON variant.
 *               Resolved at playback via the existing FxTwitter path.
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
            // (it already covers menu, adjacent, AI and chaos); the taste
            // policy stays as the fallback for callers without a mix.
            val searchTerms = if (queries.isNotEmpty()) {
                // A balanced sample of this platform's routed slice, not the
                // top four (which could all be chaos).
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
                for (item in parsed.shuffled(Random)) {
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
                            for (item in parsed.shuffled(Random)) {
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
                        for (item in parsed.shuffled(Random)) {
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
    // search, so each query goes through web search (Bing first, Brave as
    // the second engine) and every found tweet is validated with FxTwitter.
    // ------------------------------------------------------------------

    suspend fun fetchX(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<String> = emptyList(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        // No query mix means no X discovery: walking accounts is not a source.
        if (queries.isEmpty()) return emptyList()
        return fetchXByQueries(limit, queries)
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
            // C4: only searchable routed queries (a chaos entry like "🐢" or
            // "# z" can never return a post). Menu/random tags come FIRST:
            // on first launch there is no menu, and the routed slice can be
            // chaos that no search can use.
            val tagCount = if (limit >= 10) 3 else 2
            val tagPool = DiscoveryQueryPolicy.instagramTags(taste, tagCount, Random)
            val tags = (tagPool + queries.filter { isSearchableQuery(it) }.shuffled(Random))
                .distinct()
                .take(tagCount)
            val all = linkedMapOf<String, FeedItem>()
            for (tag in tags) {
                if (all.size >= limit) break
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
                for (item in items.shuffled(Random)) {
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
     * C3 query path: no public X search exists, so the query goes through web
     * search (`site:x.com`), and each tweet URL is resolved with FxTwitter.
     * Never derives anything from an account.
     */
    private suspend fun fetchXByQueries(limit: Int, queries: List<String>): List<FeedItem> {
        val all = linkedMapOf<String, FeedItem>()
        // A chaos entry ("? !") can never return a tweet: searchable queries
        // first, the rest only if nothing usable is left.
        val ordered = queries.filter { isSearchableQuery(it) } + queries.filterNot { isSearchableQuery(it) }
        for (query in ordered.take(3)) {
            if (all.size >= limit) break
            try {
                for (tweetUrl in searchTweetUrls(query).take(4)) {
                    if (all.size >= limit) break
                    val body = httpGetString(
                        url = tweetUrl.replace("x.com", "api.fxtwitter.com"),
                        connectTimeoutMs = 8_000,
                        readTimeoutMs = 12_000,
                    )
                    parseFxTwitterPost(body, tweetUrl)?.let { all.putIfAbsent(it.pageUrl, it) }
                    delay(300)
                }
            } catch (e: Exception) {
                Log.w(TAG, "X query \"$query\" failed (${e.message})")
            }
            delay(400)
        }
        Log.i(
            TAG,
            "X discovered ${all.size} candidates (asked $limit, " +
                "queries=${queries.take(3).joinToString(" | ")})",
        )
        return all.values.shuffled(Random).take(limit)
    }

    /**
     * Tweet URLs for one query from web search: Google News first (the only
     * engine that still indexes x.com posts), then Bing, Brave (quoted dork
     * plus /go/v1 wrapper resolution) and DuckDuckGo. Bounded, best-effort.
     */
    private suspend fun searchTweetUrls(query: String): List<String> {
        val found = LinkedHashSet<String>()
        try {
            found += googleNewsTweetUrls(query, maxItems = 4)
        } catch (e: Exception) {
            Log.w(TAG, "X google news \"$query\" failed (${e.message})")
        }
        if (found.isNotEmpty()) return found.toList()
        try {
            val html = httpGetString(
                url = "https://www.bing.com/search?q=" + ("site:x.com $query").encodeQuery(),
                connectTimeoutMs = 8_000,
                readTimeoutMs = 15_000,
            )
            found += extractTweetUrls(html)
        } catch (e: Exception) {
            Log.w(TAG, "X bing search \"$query\" failed (${e.message})")
        }
        if (found.isNotEmpty()) return found.toList()
        try {
            val serp = braveUrl("site:x.com \"$query\"")
            val html = httpGetString(
                url = serp,
                accept = "text/html",
                connectTimeoutMs = 8_000,
                readTimeoutMs = 15_000,
            )
            found += extractTweetUrls(html)
            for (wrapper in extractBraveGoLinks(html).take(MAX_GO_LINKS)) {
                try {
                    httpHeadLocation(wrapper, referer = serp)
                        ?.let { extractTweetUrls(it).firstOrNull() }
                        ?.let { found += it }
                } catch (e: Exception) {
                    Log.w(TAG, "X /go/v1 resolve failed (${e.message})")
                }
                delay(250)
            }
        } catch (e: Exception) {
            Log.w(TAG, "X brave search \"$query\" failed (${e.message})")
        }
        if (found.isNotEmpty()) return found.toList()
        try {
            val html = httpGetString(
                url = "https://html.duckduckgo.com/html/?q=" +
                    ("site:x.com $query").encodeQuery(),
                connectTimeoutMs = 8_000,
                readTimeoutMs = 15_000,
            )
            found += extractTweetUrls(html)
        } catch (e: Exception) {
            Log.w(TAG, "X ddg search \"$query\" failed (${e.message})")
        }
        return found.toList()
    }

    /**
     * Google News RSS indexes x.com posts and is server-rendered. Each item
     * link is a Google redirect, decoded through Google's batchexecute
     * endpoint into the original tweet URL (bounded to [maxItems] decodes).
     */
    private suspend fun googleNewsTweetUrls(query: String, maxItems: Int): List<String> {
        val rss = httpGetString(
            url = "https://news.google.com/rss/search?q=" + ("site:x.com $query").encodeQuery(),
            accept = "application/rss+xml, application/xml",
            connectTimeoutMs = 8_000,
            readTimeoutMs = 15_000,
        )
        val found = LinkedHashSet<String>()
        for (link in parseGoogleNewsLinks(rss).take(maxItems.coerceAtLeast(0))) {
            try {
                val article = httpGetString(
                    url = link,
                    accept = "text/html",
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 15_000,
                )
                val signature = Regex("""data-n-a-sg="([^"]+)"""")
                    .find(article)?.groupValues?.get(1)
                val timestamp = Regex("""data-n-a-ts="([^"]+)"""")
                    .find(article)?.groupValues?.get(1)
                val articleId = Regex("""/rss/articles/([^?"]+)""")
                    .find(link)?.groupValues?.get(1)
                if (signature == null || timestamp == null || articleId == null) continue
                val body = httpPostForm(
                    url = "https://news.google.com/_/DotsSplashUi/data/batchexecute",
                    form = "f.req=" +
                        googleNewsDecodeFreq(articleId, timestamp, signature).encodeQuery(),
                )
                parseBatchExecuteUrl(body)?.let { decoded ->
                    extractTweetUrls(decoded).firstOrNull()?.let { found += it }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Google News decode failed (${e.message})")
            }
            delay(200)
        }
        return found.toList()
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
                all.putIfAbsent(url, tiktokItem(url))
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
                    all.putIfAbsent(url, tiktokItem(url))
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
                    all.putIfAbsent(url, tiktokItem(url))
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
