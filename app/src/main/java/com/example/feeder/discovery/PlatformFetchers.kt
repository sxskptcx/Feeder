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
 * Randomness: with no user preferences yet, each run picks random entries
 * from [DiscoverySources] pools so the feed can show ANY video — shorts,
 * documentaries, lets-plays, vlogs — from each platform.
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

    // ------------------------------------------------------------------
    // YouTube
    // ------------------------------------------------------------------

    suspend fun fetchYouTube(limit: Int): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            val all = linkedMapOf<String, FeedItem>()
            // Phase 2.5c: primary discovery uses spontaneously generated random
            // queries (no hardcoded popularity bias). Curated YOUTUBE_QUERIES
            // supplement so the first run isn't purely abstract.
            val randomQueries = DiscoverySources.randomYouTubeQueries(2, Random)
            val curatedQueries = DiscoverySources.YOUTUBE_QUERIES.shuffled(Random).take(1)
            val queries = (randomQueries + curatedQueries).distinct()
            var lastError: Exception? = null
            for (query in queries) {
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

    suspend fun fetchReddit(limit: Int): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            // Phase 2.5c: primary discovery uses spontaneously generated random
            // community hints; curated REDDIT_SUBREDDITS supplement.
            val randomSubs = DiscoverySources.randomRedditSubreddits(2, Random)
            val curatedSubs = DiscoverySources.REDDIT_SUBREDDITS.shuffled(Random).take(2)
            val subs = (randomSubs + curatedSubs).distinct()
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
            for (sub in subs) {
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
                        Log.w(TAG, "Reddit r/$sub attempt $requestsForSub failed (${e.message})")
                        delay(700)
                    }
                    delay(250)
                }
            }
            all.values.shuffled(Random).take(limit).also {
                Log.i(
                    TAG,
                    "Reddit discovered ${it.size} candidates (asked $limit, subs=${subs.joinToString(",") { "r/$it" }})",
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

    suspend fun fetchX(limit: Int): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            // Phase 2.5c: primary discovery uses spontaneously generated random
            // account hints; curated X_ACCOUNTS supplement.
            val randomAccounts = DiscoverySources.randomXAccounts(1, Random)
            val curatedAccounts = DiscoverySources.X_ACCOUNTS.shuffled(Random).take(2)
            val accounts = (randomAccounts + curatedAccounts).distinct()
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

    suspend fun fetchInstagram(limit: Int): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            // Phase 2.5c: primary discovery uses spontaneously generated random
            // tags; curated INSTAGRAM_TAGS supplement.
            val randomTags = DiscoverySources.randomInstagramTags(1, Random)
            val curatedTags = DiscoverySources.INSTAGRAM_TAGS.shuffled(Random).take(1)
            val tags = (randomTags + curatedTags).distinct()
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

    suspend fun fetchTikTok(limit: Int): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val count = limit.coerceAtMost(TikTokCooldown.MAX_PER_BATCH)
        return try {
            // Phase 2.5c: primary discovery uses spontaneously generated random
            // creator hints; curated TIKTOK_USERS supplement.
            val randomUsers = DiscoverySources.randomTikTokUsers(1, Random)
            val curatedUsers = DiscoverySources.TIKTOK_USERS.shuffled(Random).take(1)
            val users = (randomUsers + curatedUsers).distinct()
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
}
