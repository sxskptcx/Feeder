package com.example.feeder.discovery

import android.util.Log
import com.example.feeder.feed.StreamResolver
import com.example.feeder.storage.FeedItem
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
 *  - Instagram: DuckDuckGo lite "site:instagram.com/reel <tag>" for reel URL
 *               discovery (yt-dlp profile pages are login-gated now); single
 *               reels resolve via yt-dlp at playback.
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
            val query = DiscoverySources.YOUTUBE_QUERIES.random(Random)
            val duration = listOf("short", "medium", "long", "").random(Random)
            val sort = listOf("relevance", "views", "date").random(Random)
            val page = 1 + Random.nextInt(3)
            val q = buildString {
                append("q=").append(query.encodeQuery())
                append("&type=video")
                if (duration.isNotEmpty()) append("&duration=").append(duration)
                // Invidious versions differ: docs say `sort`, some builds read `sort_by`.
                append("&sort=").append(sort).append("&sort_by=").append(sort)
                append("&page=").append(page)
                append("&region=US")
            }
            var lastError: Exception? = null
            var parsed = emptyList<FeedItem>()
            for (base in DiscoverySources.INVIDIOUS_BASES) {
                try {
                    val body = httpGetString(
                        url = "$base/api/v1/search?$q",
                        connectTimeoutMs = 4_000,
                        readTimeoutMs = 8_000,
                    )
                    parsed = parseInvidiousVideoArray(body)
                    if (parsed.isNotEmpty()) break
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (parsed.isEmpty()) {
                throw lastError ?: Exception("All Invidious instances returned no videos for '$query'")
            }
            parsed.shuffled(Random).take(limit).also {
                Log.i(TAG, "YouTube discovered ${it.size} candidates (asked $limit, q='$query', duration='$duration')")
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
            // Random video-heavy subreddits; two per run for variety.
            // Note: Arctic Shift rejects `query=` without author/subreddit and
            // only supports sort_type=default|created_utc, so keep params plain.
            val subs = DiscoverySources.REDDIT_SUBREDDITS.shuffled(Random).take(2)
            val all = mutableListOf<FeedItem>()
            for (sub in subs) {
                try {
                    val body = httpGetString(
                        url = "https://arctic-shift.photon-reddit.com/api/posts/search?subreddit=" +
                            sub.encodeQuery() + "&limit=100",
                        connectTimeoutMs = 8_000,
                        readTimeoutMs = 15_000,
                    )
                    all += parseArcticShiftPosts(body)
                } catch (e: Exception) {
                    Log.w(TAG, "Reddit subreddit r/$sub failed (${e.message})")
                }
                if (all.size >= limit * 2) break
            }
            all.distinctBy { it.pageUrl }.shuffled(Random).take(limit).also {
                Log.i(TAG, "Reddit discovered ${it.size} candidates (asked $limit, subs=${subs.joinToString(",") { "r/$it" }})")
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
            val accounts = DiscoverySources.X_ACCOUNTS.shuffled(Random).take(2 + Random.nextInt(3))
            val all = mutableListOf<FeedItem>()
            for (account in accounts) {
                // HTML variant (powers embedded profile timelines on blogs).
                try {
                    val html = httpGetString(
                        url = "https://syndication.twitter.com/srv/timeline-profile/screen-name/" +
                            account.encodeQuery() +
                            "?lang=en&showReplies=false&showHeader=false&transparent=false",
                        accept = "text/html",
                        connectTimeoutMs = 5_000,
                        readTimeoutMs = 10_000,
                    )
                    all += parseSyndicationTimeline(html)
                } catch (e: Exception) {
                    Log.w(TAG, "X srv timeline failed for @$account (${e.message})")
                }
                // JSON variant fallback.
                if (all.size < limit) {
                    try {
                        val json = httpGetString(
                            url = "https://cdn.syndication.twimg.com/timeline/profile?screen_name=" +
                                account.encodeQuery() + "&lang=en",
                            accept = "application/json, text/plain, */*",
                            connectTimeoutMs = 5_000,
                            readTimeoutMs = 10_000,
                        )
                        all += parseSyndicationTimeline(json)
                    } catch (e: Exception) {
                        Log.w(TAG, "X cdn timeline failed for @$account (${e.message})")
                    }
                }
                if (all.size >= limit * 2) break
            }
            all.distinctBy { it.pageUrl }.shuffled(Random).take(limit).also {
                Log.i(TAG, "X discovered ${it.size} candidates (asked $limit, accounts=${accounts.size})")
            }
        } catch (e: Exception) {
            Log.w(TAG, "X discovery failed", e)
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Instagram — discover reel URLs via DuckDuckGo lite HTML search over a
    // random tag (yt-dlp profile enumeration is login-gated in 2026). Single
    // reels are resolved at playback via the working yt-dlp path. Best-effort
    // with the 30-min platform cooldown.
    // ------------------------------------------------------------------

    suspend fun fetchInstagram(limit: Int): List<FeedItem> {
        if (limit <= 0) return emptyList()
        return try {
            val tag = DiscoverySources.INSTAGRAM_TAGS.random(Random)
            val q = "site%3Ainstagram.com%2Freel+${tag.encodeQuery()}"
            // DDG lite first; the html. endpoint as a second chance (DDG
            // occasionally answers 202 challenge pages from flagged IPs).
            var items = runCatching {
                parseDuckDuckGoReelLinks(
                    httpGetString(
                        url = "https://lite.duckduckgo.com/lite/?q=$q",
                        accept = "text/html",
                        connectTimeoutMs = 6_000,
                        readTimeoutMs = 10_000,
                    ),
                    limit * 3,
                )
            }.getOrElse { emptyList() }
            if (items.size < limit) {
                items += runCatching {
                    parseDuckDuckGoReelLinks(
                        httpGetString(
                            url = "https://html.duckduckgo.com/html/?q=$q",
                            accept = "text/html",
                            connectTimeoutMs = 6_000,
                            readTimeoutMs = 10_000,
                        ),
                        limit * 3,
                    )
                }.getOrElse { emptyList() }
            }
            items.distinctBy { it.pageUrl }.shuffled(Random).take(limit).also {
                Log.i(TAG, "Instagram discovered ${it.size} candidates (asked $limit, tag='$tag')")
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
        val count = limit.coerceIn(1, TikTokCooldown.MAX_PER_BATCH)
        if (count <= 0) return emptyList()
        return try {
            val users = DiscoverySources.TIKTOK_USERS.shuffled(Random).take(1 + Random.nextInt(2))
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
