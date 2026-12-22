package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import com.example.feeder.feed.StreamResolver
import com.example.feeder.menu.ScopedThemePolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.ScopedTheme
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredMenuItem
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/**
 * Direct, zero-login, zero-cookie Creator / Subreddit fetchers.
 *
 * - YouTube:  @handle -> cached 24-char UC… channel ID; RSS + channel /videos
 *             (+ continuation pages) + channel-scoped search + InnerTube
 *             player descriptions for description-only theme matching.
 * - Reddit:   r/subreddit via Arctic Shift primary with `after=<cutoff>`,
 *             keyword-param fallback to paginated client-side scan; PullPush
 *             and embed feeds as keyless outage fallbacks. Subreddits only.
 * - X:        FxTwitter v2 /profile/{handle}/media with cursor pagination,
 *             own posts only, strict created_timestamp cutoff, search fallback.
 * - TikTok:   yt-dlp flat playlist (bounded process + timeout) with strict
 *             path-verified site:tiktok.com/@user/video search fallback.
 * - Instagram: anonymous yt-dlp profile attempt then strict
 *             instagram.com/{username}/reel|p owner-scoped search fallback.
 */
object CreatorFetcher {
    private const val TAG = "CreatorFetcher"
    private const val WORKER_UA = "Feeder/0.1.0 (+https://github.com/feeder)"
    private const val CHANNEL_CACHE_PREFS = "creator_channel_cache"
    private const val INNERTUBE_CLIENT_VERSION = "2.20250101.00.00"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var ytdlReady: Boolean = false

    private val ytdlInitLock = Any()

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        prefs = app.getSharedPreferences(CHANNEL_CACHE_PREFS, Context.MODE_PRIVATE)
    }

    data class FetchSummary(
        val items: List<FeedItem> = emptyList(),
        val status: String = "",
        val matched: Int = 0,
        val other: Int = 0,
        val timestampKnown: Int = 0,
        val timestampUnknown: Int = 0,
    )

    /**
     * Fetches all direct Creator/Subreddit items of one platform within
     * [quota], fair-shared across items, and applies scoped-theme mixing.
     */
    suspend fun fetchForPlatform(
        platform: SourcePlatform,
        items: List<StoredMenuItem>,
        quota: Int,
        cutoffEpochMs: Long,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
    ): FetchSummary {
        if (items.isEmpty() || quota <= 0) return FetchSummary(status = "no creator items or quota")
        val usable = items.filter { it.kind != com.example.feeder.storage.MenuItemKind.TOPIC }
        val perItemBase = (quota / usable.size).coerceAtLeast(1)
        val remainder = (quota % usable.size).coerceAtLeast(0)
        val out = ArrayList<FeedItem>()
        val statuses = ArrayList<String>()
        var matchedTotal = 0
        var otherTotal = 0
        var knownTotal = 0
        var unknownTotal = 0
        for ((index, item) in usable.withIndex()) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) {
                statuses += "${item.topic}: deadline"
                break
            }
            val itemQuota = perItemBase + if (index < remainder) 1 else 0
            val fetchLimit = maxOf(itemQuota * 2 + 8, 18).coerceAtMost(90)
            val themes = item.scopedThemes
            val baseLabel = item.topic.ifBlank { item.targetHandle }
            val raw = try {
                when (platform) {
                    SourcePlatform.YOUTUBE -> fetchYouTubeCreator(
                        item = item,
                        limit = fetchLimit,
                        cutoffEpochMs = cutoffEpochMs,
                        deadlineAtMs = deadlineAtMs,
                        telemetry = telemetry,
                    )
                    SourcePlatform.REDDIT -> fetchRedditSubreddit(
                        subreddit = item.targetHandle.ifBlank { item.topic }.removePrefix("r/").removePrefix("R/"),
                        themes = themes,
                        limit = fetchLimit,
                        cutoffEpochMs = cutoffEpochMs,
                        deadlineAtMs = deadlineAtMs,
                        telemetry = telemetry,
                    )
                    SourcePlatform.X -> fetchXCreator(
                        handle = item.targetHandle.ifBlank { item.topic },
                        limit = fetchLimit,
                        cutoffEpochMs = cutoffEpochMs,
                        deadlineAtMs = deadlineAtMs,
                    )
                    SourcePlatform.TIKTOK -> fetchTikTokCreator(
                        username = item.targetHandle.ifBlank { item.topic },
                        limit = fetchLimit,
                        cutoffEpochMs = cutoffEpochMs,
                        deadlineAtMs = deadlineAtMs,
                    )
                    SourcePlatform.INSTAGRAM -> fetchInstagramCreator(
                        username = item.targetHandle.ifBlank { item.topic },
                        limit = fetchLimit,
                        cutoffEpochMs = cutoffEpochMs,
                        deadlineAtMs = deadlineAtMs,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Creator fetch failed for $baseLabel: ${error.message}")
                statuses += "$baseLabel: error ${error.message}"
                emptyList()
            }
            val windowed = TimeWindowPolicy.filterByCutoff(raw, cutoffEpochMs)
            knownTotal += windowed.kept.size
            unknownTotal += windowed.unknownAge
            if (cutoffEpochMs > 0L) {
                Log.i(
                    TAG,
                    "Creator time window $platform $baseLabel kept=${windowed.kept.size} " +
                        "droppedOlder=${windowed.droppedOlder} unknownAge=${windowed.unknownAge}",
                )
            }
            // Log exact titles + why they matched (title/description/hashtag/other)
            // so live T1/T2 checks are transparent in logcat.
            for (candidate in windowed.kept.take(140)) {
                val reason = themes.firstNotNullOfOrNull { theme ->
                    val m = ScopedThemePolicy.match(candidate, theme.query)
                    if (m.matched) "${theme.query}:${m.reason}" else null
                } ?: "none"
                Log.i(
                    TAG,
                    "Creator candidate $baseLabel | match=$reason | " +
                        "publishedAt=${candidate.publishedAt} | ${candidate.title}",
                )
            }
            val mixed = ScopedThemePolicy.apply(
                candidates = windowed.kept,
                scopedThemes = themes,
                baseLabel = baseLabel,
                limit = itemQuota,
                random = Random(item.id.hashCode()),
            )
            matchedTotal += mixed.matchedCount
            otherTotal += mixed.otherCount
            statuses += "$baseLabel: ${mixed.status}"
            Log.i(
                TAG,
                "Creator scoped mix $platform $baseLabel quota=$itemQuota " +
                    "themes=${themes.joinToString(",") { "${it.query}${if (it.onlyThisTheme) "(only)" else "(mostly)"}" }} " +
                    "status=${mixed.status}",
            )
            if (mixed.items.isEmpty()) {
                Log.w(TAG, "Creator scoped mix $baseLabel produced 0 items (${mixed.status})")
            }
            out += mixed.items
        }
        // Interleave multiple creator items fairly when there are several.
        val grouped = usable.mapNotNull { item ->
            val label = item.topic.ifBlank { item.targetHandle }
            val prefix = label
            out.filter { it.discoveryQuery == prefix || it.discoveryQuery.startsWith("$prefix · ") || it.sourceLabel == prefix || it.sourceLabel.startsWith("$prefix · ") }
        }.filter { it.isNotEmpty() }
        val interleaved = if (grouped.size > 1) interleave(grouped, quota) else out.take(quota)
        val finalList = if (grouped.size > 1) interleaved else out.take(quota)
        return FetchSummary(
            items = finalList,
            status = statuses.joinToString("; ").take(300),
            matched = matchedTotal,
            other = otherTotal,
            timestampKnown = knownTotal,
            timestampUnknown = unknownTotal,
        )
    }

    private fun interleave(buckets: List<List<FeedItem>>, limit: Int): List<FeedItem> {
        val out = ArrayList<FeedItem>()
        val seen = HashSet<String>()
        val max = buckets.maxOfOrNull { it.size } ?: 0
        for (i in 0 until max) {
            for (bucket in buckets) {
                val item = bucket.getOrNull(i) ?: continue
                if (seen.add(item.pageUrl)) out += item
                if (out.size >= limit) return out
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // YouTube
    // ------------------------------------------------------------------

    private suspend fun resolveYouTubeChannelId(
        handle: String,
        deadlineAtMs: Long?,
    ): String? {
        val clean = handle.trim()
        if (Regex("^UC[A-Za-z0-9_-]{22}$").matches(clean)) return clean
        val key = "yt_channel_${clean.lowercase()}"
        prefs?.getString(key, null)?.takeIf { it.matches(Regex("^UC[A-Za-z0-9_-]{22}$")) }
            ?.let { return it }
        // InnerTube WEB search avoids the EU consent HTML page that YouTube
        // serves to raw Android HttpURLConnection GETs for /@handle.
        val id = try {
            val budget = budgetMs(deadlineAtMs, 5_500L)
            if (budget <= 0L) return null
            val body = httpPostJson(
                url = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false",
                jsonBody = JSONObject().apply {
                    put(
                        "context",
                        JSONObject().put(
                            "client",
                            JSONObject()
                                .put("clientName", "WEB")
                                .put("clientVersion", INNERTUBE_CLIENT_VERSION)
                                .put("hl", "en")
                                .put("gl", "US"),
                        ),
                    )
                    put("query", clean.ifBlank { handle })
                }.toString(),
                connectTimeoutMs = minOf(3_000, budget.toInt()),
                readTimeoutMs = budget.toInt(),
                userAgent = DESKTOP_SEARCH_UA,
            )
            parseYouTubeChannelIdFromSearch(body, handle)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "YouTube channel resolve $handle failed: ${error.message}")
            null
        }
        if (id != null) {
            prefs?.edit()?.putString(key, id)?.apply()
            Log.i(TAG, "YouTube handle $handle -> $id (cached)")
        } else {
            Log.w(TAG, "YouTube handle $handle InnerTube resolve found no channelId")
        }
        return id
    }

    private suspend fun fetchYouTubeCreator(
        item: StoredMenuItem,
        limit: Int,
        cutoffEpochMs: Long,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): List<FeedItem> {
        val handle = item.targetHandle.ifBlank { item.topic }.trim().let {
            if (it.startsWith("UC")) it else "@${it.removePrefix("@")}"
        }
        val channelId = resolveYouTubeChannelId(handle, deadlineAtMs)
        Log.i(TAG, "YouTube creator fetch $handle channelId=${channelId ?: "unresolved"} themes=${item.scopedThemes.size}")
        if (channelId == null) return emptyList()
        val channelUrlHandle = handle.removePrefix("@")
        val byUrl = LinkedHashMap<String, FeedItem>()
        fun addAll(items: List<FeedItem>) {
            for (it in items) {
                val existing = byUrl[it.pageUrl]
                byUrl[it.pageUrl] = if (existing == null) it else {
                    // Prefer richer description/title/timestamp.
                    existing.copy(
                        title = existing.title.takeIf { t -> t.isNotBlank() && t != "(untitled)" } ?: it.title,
                        description = existing.description.ifBlank { it.description },
                        publishedAt = existing.publishedAt.takeIf { t -> t > 0L } ?: it.publishedAt,
                        durationSec = existing.durationSec.takeIf { d -> d > 0 } ?: it.durationSec,
                        viewCount = existing.viewCount.takeIf { v -> v > 0L } ?: it.viewCount,
                        thumbnailUrl = existing.thumbnailUrl.ifBlank { it.thumbnailUrl },
                    )
                }
            }
        }

        // 1. Atom RSS (~15 latest + media:description)
        try {
            val budget = budgetMs(deadlineAtMs, 5_000L)
            if (budget > 0) {
                val rss = httpGetString(
                    url = "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId",
                    accept = "application/atom+xml, application/xml, text/xml",
                    connectTimeoutMs = minOf(3_000, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = WORKER_UA,
                )
                addAll(parseYouTubeRssFeed(rss, handle, channelId))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "YouTube RSS $handle failed: ${error.message}")
        }

        // 2. InnerTube channel videos tab + 2 continuation pages (up to ~90
        // recent uploads, enough to include older description-only matches).
        var nextToken: String? = null
        try {
            val budget = budgetMs(deadlineAtMs, 6_000L)
            if (budget > 0) {
                val body = httpPostJson(
                    url = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
                    jsonBody = JSONObject().apply {
                        put(
                            "context",
                            JSONObject().put(
                                "client",
                                JSONObject()
                                    .put("clientName", "WEB")
                                    .put("clientVersion", INNERTUBE_CLIENT_VERSION)
                                    .put("hl", "en")
                                    .put("gl", "US"),
                            ),
                        )
                        put("browseId", channelId)
                        put("params", "EgZ2aWRlb3PyBgQKAjoA")
                    }.toString(),
                    connectTimeoutMs = minOf(3_000, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = DESKTOP_SEARCH_UA,
                )
                val page = parseYouTubeContinuationPage(body, handle)
                addAll(page.items)
                nextToken = page.continuationToken
                Log.i(TAG, "YouTube channel browse $handle items=${page.items.size} next=${!page.continuationToken.isNullOrBlank()}")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "YouTube channel browse $handle failed: ${error.message}")
        }
        var cont = 0
        while (!nextToken.isNullOrBlank() && cont < 3 &&
            (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)
        ) {
            cont++
            try {
                val budget = budgetMs(deadlineAtMs, 5_000L)
                if (budget <= 0) break
                val body = httpPostJson(
                    url = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
                    jsonBody = JSONObject().apply {
                        put(
                            "context",
                            JSONObject().put(
                                "client",
                                JSONObject()
                                    .put("clientName", "WEB")
                                    .put("clientVersion", INNERTUBE_CLIENT_VERSION)
                                    .put("hl", "en")
                                    .put("gl", "US"),
                            ),
                        )
                        put("continuation", nextToken)
                    }.toString(),
                    connectTimeoutMs = minOf(3_000, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = DESKTOP_SEARCH_UA,
                )
                val page = parseYouTubeContinuationPage(body, handle)
                addAll(page.items)
                Log.i(TAG, "YouTube channel continuation $handle #$cont items=${page.items.size}")
                nextToken = page.continuationToken?.takeIf { it != nextToken }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "YouTube channel continuation $handle failed: ${error.message}")
                break
            }
        }

        // 3. Channel-scoped InnerTube search for each scoped theme (title/description).
        for (theme in item.scopedThemes.map { it.query }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            try {
                val budget = budgetMs(deadlineAtMs, 5_500L)
                if (budget <= 0) break
                val body = httpPostJson(
                    url = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
                    jsonBody = JSONObject().apply {
                        put(
                            "context",
                            JSONObject().put(
                                "client",
                                JSONObject()
                                    .put("clientName", "WEB")
                                    .put("clientVersion", INNERTUBE_CLIENT_VERSION)
                                    .put("hl", "en")
                                    .put("gl", "US"),
                            ),
                        )
                        put("browseId", channelId)
                        put("params", "EgZzZWFyY2jyBgQKAloA")
                        put("query", theme)
                    }.toString(),
                    connectTimeoutMs = minOf(3_000, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = DESKTOP_SEARCH_UA,
                )
                val found = parseYouTubeInnerTubeSearch(body).items.map { it.copy(creator = handle) }
                addAll(found)
                Log.i(TAG, "YouTube channel search $handle q=\"$theme\" found=${found.size}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "YouTube channel search $handle \"$theme\" failed: ${error.message}")
            }
        }

        // 4. Fetch player descriptions for recent candidates that lacked one,
        // so description-only / hashtag-only theme matches are caught.
        val needDescriptions = byUrl.values
            .filter { it.description.isBlank() }
            .sortedByDescending { it.publishedAt }
            .take(140)
        if (needDescriptions.isNotEmpty() &&
            (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)
        ) {
            val semaphore = Semaphore(8)
            val enriched = coroutineScope {
                needDescriptions.map { candidate ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) {
                                return@withPermit candidate
                            }
                            val id = Regex("""[?&]v=([A-Za-z0-9_-]{11})""")
                                .find(candidate.pageUrl)?.groupValues?.get(1) ?: return@withPermit candidate
                            try {
                                val budget = budgetMs(deadlineAtMs, 1_800L)
                                if (budget <= 0) return@withPermit candidate
                                val body = withTimeoutOrNull(budget) {
                                    httpPostJson(
                                        url = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                                        jsonBody = JSONObject().apply {
                                            put(
                                                "context",
                                                JSONObject().put(
                                                    "client",
                                                    JSONObject()
                                                        .put("clientName", "WEB")
                                                        .put("clientVersion", INNERTUBE_CLIENT_VERSION),
                                                ),
                                            )
                                            put("videoId", id)
                                        }.toString(),
                                        connectTimeoutMs = 1_500,
                                        readTimeoutMs = budget.toInt(),
                                        userAgent = DESKTOP_SEARCH_UA,
                                    )
                                } ?: return@withPermit candidate
                                val desc = parseYouTubePlayerDescription(body).orEmpty()
                                if (desc.isBlank()) candidate else candidate.copy(description = desc)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                candidate
                            }
                        }
                    }
                }.awaitAll()
            }
            for (it in enriched) byUrl[it.pageUrl] = it
            Log.i(TAG, "YouTube descriptions $handle requested=${needDescriptions.size} enriched=${enriched.count { it.description.isNotBlank() }}")
        }
        val all = byUrl.values.toList()
        Log.i(
            TAG,
            "YouTube creator $handle id=$channelId raw=${all.size} windowed=" +
                "${TimeWindowPolicy.filterByCutoff(all, cutoffEpochMs).kept.size}/" +
                "${TimeWindowPolicy.filterByCutoff(all, cutoffEpochMs).droppedOlder} (cutoff=$cutoffEpochMs)",
        )
        return all
    }

    // ------------------------------------------------------------------
    // Reddit subreddit
    // ------------------------------------------------------------------

    private suspend fun fetchRedditSubreddit(
        subreddit: String,
        themes: List<ScopedTheme>,
        limit: Int,
        cutoffEpochMs: Long,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
    ): List<FeedItem> {
        if (subreddit.isBlank()) return emptyList()
        val found = LinkedHashMap<String, FeedItem>()
        fun addAll(items: List<FeedItem>, label: String): Int {
            var added = 0
            for (item in items) {
                if (item.pageUrl.isBlank()) continue
                val existing = found[item.pageUrl]
                val merged = if (existing == null) item else existing.copy(
                    description = existing.description.ifBlank { item.description },
                    publishedAt = existing.publishedAt.takeIf { it > 0 } ?: item.publishedAt,
                )
                if (found.put(item.pageUrl, merged) == null) added++
            }
            if (items.isNotEmpty()) {
                Log.i(TAG, "Reddit r/$subreddit via $label added=$added total=${found.size}")
            }
            return added
        }

        // 1. Arctic Shift primary. Try a keyword param first only when tiny
        // and fall back to paginated client-side scan on 400/422/timeout or
        // when the active sub's keyword search is unsupported (r/videos).
        val arcticUrl = "https://arctic-shift.photon-reddit.com/api/posts/search"
        val afterSec = if (cutoffEpochMs > 0) cutoffEpochMs / 1000L else 0L
        val maxPages = if (themes.isNotEmpty()) 4 else 2
        var before: Long? = null
        var arcticOk = false
        var keywordAttempted = false
        for (page in 1..maxPages) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            val url = buildString {
                append("$arcticUrl?subreddit=").append(subreddit.encodeQuery())
                append("&limit=100&sort=desc")
                if (afterSec > 0) append("&after=$afterSec")
                if (!keywordAttempted && page == 1 && themes.size == 1 && !subreddit.equals("videos", true)) {
                    append("&title=").append(themes[0].query.encodeQuery())
                }
                if (before != null) append("&before=$before")
            }
            try {
                val budget = budgetMs(deadlineAtMs, 6_000L)
                if (budget <= 0) break
                val body = httpGetString(
                    url = url,
                    accept = "application/json",
                    connectTimeoutMs = minOf(3_000, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = WORKER_UA,
                )
                val parsed = parseArcticShiftPosts(body)
                if (page == 1 && themes.size == 1 && !subreddit.equals("videos", true)) {
                    keywordAttempted = true
                    Log.i(TAG, "Reddit ArcticShift keyword probe r/$subreddit q=${themes[0].query} -> ${parsed.size}")
                }
                arcticOk = true
                addAll(parsed, "arctic page=$page")
                val oldest = oldestArcticShiftCreatedUtc(body)
                if (oldest == null || oldest == before || parsed.isEmpty()) break
                if (cutoffEpochMs > 0 && oldest * 1000L < cutoffEpochMs) break
                before = oldest
                if (found.size >= limit) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Reddit ArcticShift r/$subreddit page=$page failed: ${error.message}")
                if (error.isHttpThrottle()) telemetry.throttled(error.message.orEmpty())
                // If a keyword-param request 400/422s, retry immediately without
                // the keyword param (client-side filter handles the theme).
                if (page == 1 && themes.size == 1 && error is HttpStatusException &&
                    (error.status == 400 || error.status == 422) &&
                    !subreddit.equals("videos", true)
                ) {
                    keywordAttempted = true
                    before = null
                    continue
                }
                break
            }
        }

        // 2. PullPush fallback (keyless archive) when Arctic Shift is down or
        // empty. Uses subreddit + optional q, plus client-side filtering.
        if ((!arcticOk || found.isEmpty()) && (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)) {
            val maxPpPages = if (themes.isNotEmpty()) 3 else 2
            var ppBefore: Long? = null
            for (page in 1..maxPpPages) {
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                val url = buildString {
                    append("https://api.pullpush.io/reddit/search/submission/?subreddit=")
                    append(subreddit.encodeQuery())
                    append("&size=100&sort=desc&sort_type=created_utc")
                    if (themes.size == 1) append("&q=").append(themes[0].query.encodeQuery())
                    if (cutoffEpochMs > 0) append("&after=").append(afterSec)
                    if (ppBefore != null) append("&before=$ppBefore")
                }
                try {
                    val budget = budgetMs(deadlineAtMs, 8_000L)
                    if (budget <= 0) break
                    val body = httpGetString(
                        url = url,
                        accept = "application/json",
                        connectTimeoutMs = minOf(3_000, budget.toInt()),
                        readTimeoutMs = budget.toInt(),
                        userAgent = WORKER_UA,
                    )
                    val parsed = parseArcticShiftPosts(body)
                    addAll(parsed, "pullpush page=$page")
                    val oldest = oldestArcticShiftCreatedUtc(body)
                    if (oldest == null || oldest == ppBefore || parsed.isEmpty()) break
                    ppBefore = oldest
                    if (found.size >= limit) break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Reddit PullPush r/$subreddit page=$page failed: ${error.message}")
                    break
                }
            }
        }

        // 3. Embed feed fallback (keyless; provides recent post titles even
        // when media players are not server-rendered).
        if (found.isEmpty() && (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)) {
            try {
                val budget = budgetMs(deadlineAtMs, 6_500L)
                if (budget > 0) {
                    val html = httpGetString(
                        url = "https://embed.reddit.com/r/${subreddit.encodeQuery()}/?embed=true",
                        accept = "text/html",
                        connectTimeoutMs = minOf(3_000, budget.toInt()),
                        readTimeoutMs = budget.toInt(),
                        userAgent = DESKTOP_SEARCH_UA,
                    )
                    val parsed = parseRedditEmbedFeed(html, subreddit)
                    addAll(parsed, "embed")
                    if (parsed.isEmpty()) {
                        // Embedv2 may render native/external video posts with
                        // only a thumbnail block (no <shreddit-player>), e.g.
                        // r/videos link posts. Verify candidates via their
                        // embed post page (native player or external video).
                        val candidates = parseRedditEmbedFeedCandidates(html, subreddit)
                        val cap = minOf(limit, 6)
                        var checked = 0
                        for (candidate in candidates) {
                            if (found.size >= cap || checked >= 8) break
                            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                            val postId = Regex("""/comments/([a-z0-9]{5,8})""", RegexOption.IGNORE_CASE)
                                .find(candidate.pageUrl)?.groupValues?.getOrNull(1)
                                ?.lowercase()
                                .orEmpty()
                            if (postId.isEmpty()) continue
                            checked++
                            try {
                                val postBudget = budgetMs(deadlineAtMs, 4_000L)
                                if (postBudget <= 0) break
                                val postHtml = httpGetString(
                                    url = "https://embed.reddit.com/r/${subreddit.encodeQuery()}/comments/$postId/?embed=true",
                                    accept = "text/html",
                                    connectTimeoutMs = minOf(2_500, postBudget.toInt()),
                                    readTimeoutMs = postBudget.toInt(),
                                    userAgent = DESKTOP_SEARCH_UA,
                                )
                                val post = parseRedditEmbedPost(postHtml) ?: continue
                                if (post.streamUrl.isBlank() && post.externalUrl.isBlank()) continue
                                val merged = candidate.copy(
                                    title = candidate.title.takeIf { it.isNotBlank() && it != "(Reddit video)" }
                                        ?: post.title,
                                    durationSec = post.durationSec.takeIf { it > 0 } ?: candidate.durationSec,
                                    thumbnailUrl = candidate.thumbnailUrl.ifBlank { post.thumbnailUrl },
                                    isNsfw = candidate.isNsfw || post.nsfw,
                                    description = candidate.description.ifBlank {
                                        if (post.nsfw) "nsfw" else ""
                                    },
                                )
                                addAll(listOf(merged), "embed-verified")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                Log.w(TAG, "Reddit embed post r/$subreddit/$postId failed: ${error.message}")
                            }
                        }
                    }
                    if (found.isEmpty()) {
                        Log.w(TAG, "Reddit embed r/$subreddit returned 0 verified video posts (HTTP blocked/JS-rendered)")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Reddit embed r/$subreddit failed: ${error.message}")
            }
        }
        return found.values.toList()
    }

    // ------------------------------------------------------------------
    // X / FxTwitter
    // ------------------------------------------------------------------

    private suspend fun fetchXCreator(
        handle: String,
        limit: Int,
        cutoffEpochMs: Long,
        deadlineAtMs: Long?,
    ): List<FeedItem> {
        val clean = handle.trim().removePrefix("@")
        if (clean.isEmpty()) return emptyList()
        val found = LinkedHashMap<String, FeedItem>()
        var cursor: String? = null
        var pages = 0
        var lastError: Throwable? = null
        while (pages < 4 && found.size < limit &&
            (deadlineAtMs == null || System.currentTimeMillis() < deadlineAtMs)
        ) {
            pages++
            val url = buildString {
                append("https://api.fxtwitter.com/2/profile/")
                append(clean)
                append("/media?count=50")
                if (!cursor.isNullOrBlank()) append("&cursor=").append(cursor.encodeQuery())
            }
            try {
                val budget = budgetMs(deadlineAtMs, 7_000L)
                if (budget <= 0) break
                val body = httpGetString(
                    url = url,
                    accept = "application/json",
                    connectTimeoutMs = minOf(3_000, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = WORKER_UA,
                )
                val page = parseFxTwitterProfilePage(body, clean)
                // Stop paging once the timeline passes the cutoff.
                val oldest = page.items.minOfOrNull { it.publishedAt } ?: 0L
                for (item in page.items) {
                    if (item.publishedAt > 0 && cutoffEpochMs > 0 && item.publishedAt < cutoffEpochMs) continue
                    found.putIfAbsent(item.pageUrl, item)
                }
                Log.i(
                    TAG,
                    "X creator @$clean /media page=$pages items=${page.items.size} " +
                        "videos=${found.size} repostsSkipped=${page.skippedReposts} " +
                        "tombstones=${page.skippedTombstones} cursor=${!page.bottomCursor.isNullOrBlank()}",
                )
                if (oldest > 0 && cutoffEpochMs > 0 && oldest < cutoffEpochMs) break
                cursor = page.bottomCursor
                if (cursor.isNullOrBlank()) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                Log.w(TAG, "X creator @$clean /media page=$pages failed: ${error.message}")
                break
            }
        }
        if (found.isEmpty() && lastError != null) {
            // Fall back to search only when /2/profile errors/429s.
            val reason = lastError.message.orEmpty()
            Log.i(TAG, "X creator @$clean /profile failed ($reason); trying strict site search")
            val searched = fetchXCreatorViaSearch(clean, limit, cutoffEpochMs, deadlineAtMs)
            if (searched.isNotEmpty()) return searched
        }
        return found.values.toList()
    }

    private suspend fun fetchXCreatorViaSearch(
        handle: String,
        limit: Int,
        cutoffEpochMs: Long,
        deadlineAtMs: Long?,
    ): List<FeedItem> {
        val out = LinkedHashMap<String, FeedItem>()
        val urls = LinkedHashSet<String>()
        for (query in listOf("site:x.com/$handle/status", "site:x.com/$handle status")) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            try {
                val budget = budgetMs(deadlineAtMs, 5_000L)
                if (budget <= 0) break
                val html = httpGetString(
                    url = "https://www.bing.com/search?q=" + query.encodeQuery(),
                    accept = "text/html",
                    connectTimeoutMs = minOf(2_500, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = DESKTOP_SEARCH_UA,
                )
                urls += extractTweetUrls(html).filter {
                    it.contains("/$handle/status/", ignoreCase = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // try next query
            }
        }
        val semaphore = Semaphore(6)
        val resolved = coroutineScope {
            urls.take(limit + 8).map { url ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) return@withPermit null
                        val id = Regex("""/status/(\d+)""").find(url)?.groupValues?.get(1) ?: return@withPermit null
                        try {
                            val budget = budgetMs(deadlineAtMs, 2_500L)
                            if (budget <= 0) return@withPermit null
                            val body = httpGetString(
                                url = "https://api.fxtwitter.com/2/status/$id",
                                accept = "application/json",
                                connectTimeoutMs = 2_000,
                                readTimeoutMs = budget.toInt(),
                                userAgent = WORKER_UA,
                            )
                            val item = parseFxTwitterPost(body, url)
                            if (item != null && item.publishedAt > 0 && cutoffEpochMs > 0 &&
                                item.publishedAt < cutoffEpochMs
                            ) null else item
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        for (item in resolved) out.putIfAbsent(item.pageUrl, item)
        return out.values.toList()
    }

    // ------------------------------------------------------------------
    // TikTok
    // ------------------------------------------------------------------

    private suspend fun fetchTikTokCreator(
        username: String,
        limit: Int,
        cutoffEpochMs: Long,
        deadlineAtMs: Long?,
    ): List<FeedItem> {
        val clean = username.trim().removePrefix("@")
        if (clean.isEmpty()) return emptyList()
        // 1. yt-dlp flat listing (bounded process + timeout).
        val flat = try {
            val timeout = budgetMs(deadlineAtMs, 12_000L).coerceAtLeast(4_000L).coerceAtMost(15_000L)
            val body = withTimeoutOrNull(timeout) {
                runYtDlp("https://www.tiktok.com/@$clean", flat = true)
            }
            if (body.isNullOrBlank()) emptyList() else parseFlatPlaylist(body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "TikTok creator @$clean yt-dlp failed: ${error.message}")
            emptyList()
        }
        val owned = flat.filter {
            it.source == "TIKTOK" &&
                (it.pageUrl.contains("/@$clean/", ignoreCase = true) ||
                    it.creator.equals("@$clean", ignoreCase = true) ||
                    it.creator.equals(clean, ignoreCase = true))
        }
        if (owned.isNotEmpty()) {
            Log.i(TAG, "TikTok creator @$clean yt-dlp flat=${owned.size}")
            return owned.take(limit)
        }
        // 2. Strict path-verified search fallback. Never return other users.
        Log.w(TAG, "TikTok creator @$clean yt-dlp returned 0; strict path-verified search fallback")
        val urls = LinkedHashSet<String>()
        for (engine in listOf("bing", "yahoo")) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            val query = "site:tiktok.com/@" + clean + "/video"
            val url = if (engine == "bing") {
                "https://www.bing.com/search?q=" + query.encodeQuery()
            } else {
                "https://search.yahoo.com/search?p=" + query.encodeQuery()
            }
            try {
                val budget = budgetMs(deadlineAtMs, 5_000L)
                if (budget <= 0) break
                val html = httpGetString(
                    url = url,
                    accept = "text/html",
                    connectTimeoutMs = minOf(2_500, budget.toInt()),
                    readTimeoutMs = budget.toInt(),
                    userAgent = DESKTOP_SEARCH_UA,
                )
                urls += extractTikTokUrls(html).filter {
                    it.contains("/@$clean/video/", ignoreCase = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "TikTok creator @$clean $engine search failed: ${error.message}")
            }
        }
        if (urls.isEmpty()) {
            Log.w(TAG, "TikTok creator @$clean path-verified search yielded 0 (blocked/rate-limited)")
            return emptyList()
        }
        return urls.take(limit).map { url ->
            FeedItem(
                id = 0L,
                pageUrl = url,
                source = "TIKTOK",
                title = "TikTok by @$clean",
                creator = "@$clean",
                durationSec = 0,
            )
        }
    }

    // ------------------------------------------------------------------
    // Instagram
    // ------------------------------------------------------------------

    private suspend fun fetchInstagramCreator(
        username: String,
        limit: Int,
        cutoffEpochMs: Long,
        deadlineAtMs: Long?,
    ): List<FeedItem> {
        val clean = username.trim().removePrefix("@")
        if (clean.isEmpty()) return emptyList()
        // 1. Anonymous yt-dlp profile attempt (no cookies).
        val flat = try {
            val timeout = budgetMs(deadlineAtMs, 10_000L).coerceAtLeast(3_500L).coerceAtMost(12_000L)
            val body = withTimeoutOrNull(timeout) {
                runYtDlp("https://www.instagram.com/$clean/", flat = true)
            }
            if (body.isNullOrBlank()) emptyList() else parseFlatPlaylist(body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Instagram creator @$clean yt-dlp failed: ${error.message}")
            emptyList()
        }
        val ownedFlat = flat.filter {
            it.source == "INSTAGRAM" &&
                (it.pageUrl.contains("/$clean/", ignoreCase = true) ||
                    it.creator.equals("@$clean", ignoreCase = true))
        }
        if (ownedFlat.isNotEmpty()) {
            Log.i(TAG, "Instagram creator @$clean yt-dlp flat=${ownedFlat.size}")
            return ownedFlat.take(limit)
        }
        Log.w(TAG, "Instagram creator @$clean anonymous profile returned 0; strict search fallback (limited without login)")
        // 2. Strict owner-scoped Yahoo/Bing fallback.
        val items = LinkedHashMap<String, FeedItem>()
        val queries = listOf(
            "site:instagram.com/$clean/reel",
            "site:instagram.com/$clean/p",
        )
        for (query in queries) {
            if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
            val engines = listOf(
                "https://video.search.yahoo.com/search/video?p=" + query.encodeQuery(),
                "https://www.bing.com/search?q=" + query.encodeQuery(),
            )
            for (url in engines) {
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) break
                try {
                    val budget = budgetMs(deadlineAtMs, 4_500L)
                    if (budget <= 0) break
                    val html = httpGetString(
                        url = url,
                        accept = "text/html",
                        connectTimeoutMs = minOf(2_500, budget.toInt()),
                        readTimeoutMs = budget.toInt(),
                        userAgent = DESKTOP_SEARCH_UA,
                    )
                    for (item in parseInstagramOwnerLinks(html, clean, limit)) {
                        items.putIfAbsent(item.pageUrl, item)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Instagram creator @$clean search failed: ${error.message}")
                }
                if (items.size >= limit) break
            }
            if (items.size >= limit) break
        }
        Log.i(TAG, "Instagram creator @$clean owner-scoped search candidates=${items.size} (limited without login)")
        return items.values.take(limit)
    }

    // ------------------------------------------------------------------
    // yt-dlp bridge (bounded, cancellable)
    // ------------------------------------------------------------------

    private fun ensureYoutubeDl(): Boolean {
        if (ytdlReady) return true
        val ctx = appContext ?: return false
        synchronized(ytdlInitLock) {
            if (ytdlReady) return true
            return try {
                YoutubeDL.getInstance().init(ctx)
                ytdlReady = true
                true
            } catch (error: Throwable) {
                Log.w(TAG, "yt-dlp init failed: ${error.message}")
                false
            }
        }
    }

    private suspend fun runYtDlp(pageUrl: String, flat: Boolean): String? {
        if (!ensureYoutubeDl()) return null
        val request = YoutubeDLRequest(pageUrl).apply {
            addOption("--ignore-config")
            addOption("--no-warnings")
            addOption("--no-playlist")
            addOption("--socket-timeout", "8")
            addOption("--retries", "1")
            addOption("--extractor-retries", "1")
            if (flat) {
                addOption("--flat-playlist")
                addOption("--dump-single-json")
                addOption("--playlist-end", "50")
            } else {
                addOption("--dump-json")
            }
            val cacheDir = appContext?.let { java.io.File(it.filesDir, "ytdlp_cache") }
            if (cacheDir != null) {
                cacheDir.mkdirs()
                addOption("--cache-dir", cacheDir.absolutePath)
            }
        }
        val requestId = "creator-${SystemClock.elapsedRealtime()}-${AtomicInteger().incrementAndGet()}"
        val response = suspendCancellableCoroutine<com.yausername.youtubedl_android.YoutubeDLResponse> { continuation ->
            val worker = Thread({
                try {
                    val r = YoutubeDL.getInstance().execute(request, requestId, null)
                    if (continuation.isActive) continuation.resume(r)
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }, "feeder-creator-ytdlp-$requestId").apply { isDaemon = true }
            continuation.invokeOnCancellation {
                Thread({
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (System.currentTimeMillis() < deadline && worker.isAlive) {
                        val destroyed = runCatching {
                            YoutubeDL.getInstance().destroyProcessById(requestId)
                        }.getOrDefault(false)
                        if (destroyed) break
                        try {
                            Thread.sleep(80L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }, "feeder-creator-ytdlp-kill-$requestId").apply { isDaemon = true }.start()
            }
            worker.start()
        }
        return response.out.trim().orEmpty().takeIf { it.isNotBlank() }
    }

    private fun budgetMs(deadlineAtMs: Long?, capMs: Long): Long {
        if (deadlineAtMs == null) return capMs
        return (deadlineAtMs - System.currentTimeMillis()).coerceIn(0L, capMs)
    }
}
