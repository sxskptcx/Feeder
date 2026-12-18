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
            for ((sub, query) in jobs) {
                if (all.size >= limit || requests >= maxRequests) break
                var requestsForSub = 0
                while (requestsForSub < 2 && requests < maxRequests && all.size < limit) {
                    requestsForSub++
                    requests++
                    val (after, before) = DiscoveryPolicy.randomArchiveWindow(nowSec, Random)
                    try {
                        val body = httpGetString(
                            url = "https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=" +
                                sub.encodeQuery() +
                                (query?.let { "&query=" + it.encodeQuery() } ?: "") +
                                "&limit=100&sort_type=created_utc&sort=desc" +
                                "&after=$after&before=$before",
                            connectTimeoutMs = 8_000,
                            readTimeoutMs = 15_000,
                        )
                        val parsed = parseArcticShiftPosts(body)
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
                            "queries=${queries.take(4).joinToString(" | ")}"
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

    // ------------------------------------------------------------------
    // X — syndication embed-widget profile timelines (srv HTML variant with
    // __NEXT_DATA__, cdn JSON variant as fallback). A few random video-heavy
    // accounts per run; only tweets with video media are kept. Resolved later
    // via the existing FxTwitter path. Heavily rate-limited by X, so this is
    // best-effort and guarded by the 15-min platform cooldown.
    // ------------------------------------------------------------------

    suspend fun fetchX(
        limit: Int,
        taste: DiscoveryTaste = DiscoveryTaste.EMPTY,
        queries: List<String> = emptyList(),
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        if (queries.isNotEmpty()) return fetchXByQueries(limit, queries)
        return try {
            // Phase 3.0d: eaten handles first, then curated matches, with at
            // least one exploratory account per run.
            val accounts = DiscoveryQueryPolicy.xAccounts(taste, 3, Random)
            // One embed-widget request per account (the cdn JSON variant is
            // empty/dead in 2026 and doubling requests just triggers 429s).
            // Three accounts sequentially with a short gap stays under the
            // per-IP burst limit; stop as soon as we have enough videos.
            val all = linkedMapOf<String, FeedItem>()
            for (account in accounts) {
                if (all.size >= limit) break
                try {
                    val html = httpGetString(
                        url = "https://syndication.twitter.com/srv/timeline-profile/screen-name/" +
                            account.encodeQuery() +
                            "?lang=en&showReplies=false&showHeader=false&transparent=false",
                        accept = "text/html",
                        connectTimeoutMs = 5_000,
                        readTimeoutMs = 10_000,
                    )
                    for (item in parseSyndicationTimeline(html).shuffled(Random)) {
                        all.putIfAbsent(item.pageUrl, item)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "X srv timeline failed for @$account (${e.message})")
                    if (e.message?.contains("429") == true) break
                }
                delay(400)
            }
            all.values.shuffled(Random).take(limit).also {
                Log.i(
                    TAG,
                    "X discovered ${it.size} candidates (asked $limit, accounts=${accounts.size})",
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "X discovery failed", e)
            emptyList()
        }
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
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            // Phase 3.0d: topic phrases when available, one random tag always.
            val tags = DiscoveryQueryPolicy.instagramTags(taste, 2, Random)
            val all = linkedMapOf<String, FeedItem>()
            for (tag in tags) {
                if (all.size >= limit) break
                // Bing HTML is the reliable no-login source here (DDG often
                // answers 202 challenge pages from flagged IPs). Quote the
                // literal reel path so indexed reel URLs appear in results.
                val bingQuery = "%22instagram.com%2Freel%2F%22+${tag.encodeQuery()}"
                val ddgQuery = "site%3Ainstagram.com%2Freel+${tag.encodeQuery()}"
                var items = runCatching {
                    parseDuckDuckGoReelLinks(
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
                    // DDG lite then html as fallbacks when Bing yields little.
                    for (ddgBase in listOf(
                        "https://lite.duckduckgo.com/lite/?q=",
                        "https://html.duckduckgo.com/html/?q=",
                    )) {
                        if (items.size >= limit) break
                        items += runCatching {
                            parseDuckDuckGoReelLinks(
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
                    "Instagram discovered ${it.size} candidates (asked $limit, tags=${tags.joinToString(",")})",
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Instagram discovery failed", e)
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // TikTok — small batches from random public creator pages via
    // unauthenticated yt-dlp --flat-playlist. This is the rate-sensitive
    // source: the DiscoveryWorker only calls this at most once per 3h
    // (TikTokCooldown) and never more than MAX_PER_BATCH items.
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
     * C3 query path: no public X search exists, so the query goes through a web
     * search (`site:x.com`), and each tweet URL is resolved with FxTwitter.
     * Never derives anything from an account.
     */
    private suspend fun fetchXByQueries(limit: Int, queries: List<String>): List<FeedItem> {
        val all = linkedMapOf<String, FeedItem>()
        for (query in queries.take(3)) {
            if (all.size >= limit) break
            try {
                val html = httpGetString(
                    url = "https://www.bing.com/search?q=" +
                        ("site:x.com $query").encodeQuery(),
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 15_000,
                )
                for (tweetUrl in extractTweetUrls(html).take(4)) {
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
     * C5 query path: quoted dorks on Brave Search (the one engine that returned
     * real TikTok URLs in the probe), URL extraction, then just-in-time
     * resolution at playback. Never derives anything from a creator.
     */
    private suspend fun fetchTikTokByQueries(
        limit: Int,
        queries: List<String>,
    ): List<FeedItem> {
        val all = LinkedHashMap<String, FeedItem>()
        // Arctic Shift mirror first: TikTok content hosted natively on Reddit
        // costs zero TikTok requests and always plays through the Reddit path.
        var mirrored = 0
        try {
            for (item in fetchTikTokMirror(limit)) {
                if (all.putIfAbsent(item.pageUrl, item) == null) mirrored++
            }
        } catch (e: Exception) {
            Log.w(TAG, "TikTok mirror failed (${e.message})")
        }
        for (query in queries.take(3)) {
            if (all.size >= limit) break
            try {
                val dork = "\"tiktok.com/@\" \"video/\" $query"
                val html = httpGetString(
                    url = "https://search.brave.com/search?q=" + dork.encodeQuery(),
                    connectTimeoutMs = 8_000,
                    readTimeoutMs = 15_000,
                )
                for (url in extractTikTokUrls(html)) {
                    if (all.size >= limit) break
                    val handle = Regex("@([A-Za-z0-9_.]+)")
                        .find(url)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                    all.putIfAbsent(
                        url,
                        FeedItem(
                            id = 0L,
                            pageUrl = url,
                            source = "TIKTOK",
                            title = if (handle.isEmpty()) "TikTok video" else "TikTok by @$handle",
                            creator = if (handle.isEmpty()) "" else "@$handle",
                            durationSec = 0,
                        ),
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "TikTok dork \"$query\" failed (${e.message})")
                // A 429 is the engine's own backoff signal: stop this run
                // instead of hammering it with the next query.
                if (e.message?.contains("429") == true) break
            }
            delay(400)
        }
        Log.i(
            TAG,
            "TikTok discovered ${all.size} (asked $limit, mirror=$mirrored, " +
                "queries=${queries.take(3).joinToString(" | ")})",
        )
        return all.values.take(limit)
    }


    /**
     * C5 Arctic Shift mirror: TikTok clips re-posted to Reddit, played as
     * native Reddit video. The rows are tagged TIKTOK for the feed share while
     * the Reddit resolver handles playback. No creator/profile is searched.
     */
    private suspend fun fetchTikTokMirror(limit: Int): List<FeedItem> {
        val all = LinkedHashMap<String, FeedItem>()
        val nowSec = System.currentTimeMillis() / 1000L
        for (sub in listOf("TikTokCringe", "TikTok")) {
            if (all.size >= limit) break
            val (after, before) = DiscoveryPolicy.randomArchiveWindow(nowSec, Random)
            val body = httpGetString(
                url = "https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=" +
                    sub + "&limit=100&sort_type=created_utc&sort=desc" +
                    "&after=$after&before=$before",
                connectTimeoutMs = 8_000,
                readTimeoutMs = 15_000,
            )
            for (item in parseArcticShiftPosts(body)) {
                all.putIfAbsent(item.pageUrl, item.copy(source = "TIKTOK"))
            }
            delay(300)
        }
        return all.values.take(limit)
    }

}
