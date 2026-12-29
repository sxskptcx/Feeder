package com.example.feeder.saved

import android.content.Context
import android.util.Log
import com.example.feeder.discovery.DESKTOP_SEARCH_UA
import com.example.feeder.discovery.httpGetString
import com.example.feeder.discovery.httpPostJson
import com.example.feeder.discovery.parseRedditEmbedPost
import com.example.feeder.discovery.parseFxTwitterPost
import com.example.feeder.discovery.parseOEmbedMetadata
import com.example.feeder.discovery.parseYouTubePlayerTitle
import com.example.feeder.feed.TikTokPagePolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.SavedLinkPolicy
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredSavedLink
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Saved Videos metadata/thumbnail service.
 *
 * Everything here is keyless, unauthenticated, best-effort and cancellation-
 * aware. It never creates EatEvents or touches the feed pool/pager: it
 * only reads/writes the saved row and pins a miniature under
 * `files/saved_thumbs/`.
 */
object SavedLinkMetadata {

    private const val TAG = "FeederSaved"
    const val THUMBS_DIR = "saved_thumbs"

    private const val MAX_IMAGE_BYTES = 6L * 1024L * 1024L
    private const val FETCH_TIMEOUT_MS = 14_000L
    private const val INSTAGRAM_PROBE_TIMEOUT_MS = 14_000L
    private const val INNERTUBE_CLIENT_VERSION = "2.20250101.00.00"

    private val instagramProbeMutex = Mutex()
    private val probeCounter = AtomicInteger(0)

    private data class FetchedMeta(
        val title: String = "",
        val creator: String = "",
        val creatorHandle: String? = null,
        val thumbnailUrl: String? = null,
        val durationMs: Long? = null,
        val viewCount: Long? = null,
        val likeCount: Long? = null,
    ) {
        val hasAny: Boolean
            get() = title.isNotBlank() || creator.isNotBlank() || creatorHandle != null ||
                !thumbnailUrl.isNullOrBlank() || durationMs != null ||
                viewCount != null || likeCount != null
    }

    // ------------------------------------------------------------------
    // Public helpers used by FeedRepository
    // ------------------------------------------------------------------

    fun platformFor(source: String, pageUrl: String): SourcePlatform? =
        SavedLinkFormat.inferPlatform(
            StoredSavedLink(
                pageUrl = pageUrl,
                title = "",
                creator = "",
                source = source,
            ),
        )

    fun sortForDisplay(links: List<StoredSavedLink>): List<StoredSavedLink> =
        SavedLinkPolicy.sortForDisplay(links)

    fun needsBackfill(link: StoredSavedLink): Boolean =
        SavedLinkPolicy.needsBackfill(link) ||
            (link.localThumbPath.isNullOrBlank() && !link.thumbnailUrl.isNullOrBlank())

    /**
     * Downloads and pins the miniature for [pageUrl] under `files/saved_thumbs/`.
     * Best-effort: network failures leave the row untouched.
     */
    suspend fun pinThumbnail(
        storage: FeedStorage,
        pageUrl: String,
        thumbUrl: String?,
    ) {
        val existing = storage.savedLinkFor(pageUrl) ?: return
        if (!existing.localThumbPath.isNullOrBlank()) {
            val pinned = File(File(storage.filesDirPath, THUMBS_DIR), existing.localThumbPath)
            if (pinned.isFile && pinned.length() > 0L) return
        }
        val fileName = downloadPinnedThumb(storage, pageUrl, thumbUrl) ?: return
        storage.updateSavedLinkMetadata(
            pageUrl = pageUrl,
            update = StoredSavedLink(
                pageUrl = pageUrl,
                title = "",
                creator = "",
                thumbnailUrl = thumbUrl?.takeIf { it.startsWith("http") },
                localThumbPath = fileName,
            ),
        )
    }

    /** Deletes the pinned miniature for [pageUrl]; missing files are a no-op. */
    suspend fun deletePinnedThumb(storage: FeedStorage, pageUrl: String) {
        withContext(Dispatchers.IO) {
            val file = File(
                File(storage.filesDirPath, THUMBS_DIR),
                SavedLinkFormat.thumbFileName(pageUrl),
            )
            deleteFileQuietly(file)
        }
    }

    /** Pinned thumbnail file for a saved row when it exists on disk. */
    fun pinnedThumbFile(storage: FeedStorage, link: StoredSavedLink): File? {
        val name = link.localThumbPath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(File(storage.filesDirPath, THUMBS_DIR), name)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    /**
     * Bounded concurrent backfill for rows missing metadata/thumbnails.
     * Cancellation stops all in-flight fetches; [maxConcurrent] is clamped to
     * at least 1.
     */
    suspend fun backfill(
        storage: FeedStorage,
        links: List<StoredSavedLink>,
        maxConcurrent: Int = 3,
    ) {
        if (links.isEmpty()) return
        val permits = Semaphore(maxConcurrent.coerceAtLeast(1))
        coroutineScope {
            links.map { link ->
                async(Dispatchers.IO) {
                    permits.withPermit {
                        if (!isActive) return@withPermit
                        try {
                            backfillOne(storage, link)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            // Discovery APIs are flaky by nature; backfill must
                            // never crash the Saved page or spam errors.
                            Log.d(TAG, "Backfill failed for ${link.pageUrl}: ${error.message}")
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun backfillOne(storage: FeedStorage, link: StoredSavedLink) {
        val platform = SavedLinkFormat.inferPlatform(link) ?: return
        val meta = try {
            withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                when (platform) {
                    SourcePlatform.YOUTUBE -> fetchYouTube(link)
                    SourcePlatform.X -> fetchX(link)
                    SourcePlatform.REDDIT -> fetchReddit(link)
                    SourcePlatform.TIKTOK -> fetchTikTok(link)
                    SourcePlatform.INSTAGRAM -> fetchInstagram(storage, link)
                }
            } ?: FetchedMeta()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.d(TAG, "Metadata fetch failed for ${link.pageUrl}: ${error.message}")
            FetchedMeta()
        }

        val desiredThumb = meta.thumbnailUrl?.takeIf { it.startsWith("http") }
            ?: link.thumbnailUrl?.takeIf { it.startsWith("http") }
        val existingPinned = link.localThumbPath?.let {
            File(File(storage.filesDirPath, THUMBS_DIR), it)
        }
        val needsPin = existingPinned == null || !existingPinned.isFile ||
            existingPinned.length() <= 0L
        val pinnedName = if (needsPin) {
            downloadPinnedThumb(storage, link.pageUrl, desiredThumb)
        } else {
            link.localThumbPath
        }

        if (!meta.hasAny && pinnedName == null) return

        val update = StoredSavedLink(
            pageUrl = link.pageUrl,
            title = meta.title,
            creator = meta.creator,
            source = if (link.source.isBlank()) platform.name else link.source,
            platform = platform,
            thumbnailUrl = desiredThumb,
            localThumbPath = pinnedName,
            durationMs = meta.durationMs,
            viewCount = meta.viewCount,
            likeCount = meta.likeCount,
            creatorHandle = meta.creatorHandle,
            metadataFetchedAt = if (meta.hasAny) System.currentTimeMillis() else 0L,
        )
        val updated = storage.updateSavedLinkMetadata(link.pageUrl, update)
        if (!updated && needsPin && pinnedName != null && storage.savedLinkFor(link.pageUrl) == null) {
            // The row was removed while the download was in flight; don't
            // leave an unreferenced pinned file behind.
            deleteFileQuietly(File(File(storage.filesDirPath, THUMBS_DIR), pinnedName))
        }
    }

    // ------------------------------------------------------------------
    // Per-platform metadata
    // ------------------------------------------------------------------

    private suspend fun fetchYouTube(link: StoredSavedLink): FetchedMeta {
        val id = youtubeVideoId(link.pageUrl) ?: return FetchedMeta()
        val pageThumb = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        val body = httpPostJson(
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
            connectTimeoutMs = 3_000,
            readTimeoutMs = 6_000,
            userAgent = DESKTOP_SEARCH_UA,
        )
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return FetchedMeta(thumbnailUrl = pageThumb)
        val details = root.optJSONObject("videoDetails")
        val title = details?.optString("title").orEmpty()
            .ifBlank { parseYouTubePlayerTitle(body).orEmpty() }
            .takeIf { it.isNotBlank() && it != "(untitled)" }
            .orEmpty()
        val creator = details?.optString("author").orEmpty()
            .takeIf { it.isNotBlank() }
            .orEmpty()
        val durationMs = details?.optString("lengthSeconds")
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?.times(1000L)
        val viewCount = details?.optString("viewCount")
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
        return FetchedMeta(
            title = title,
            creator = creator,
            thumbnailUrl = pageThumb,
            durationMs = durationMs,
            viewCount = viewCount,
        )
    }

    private suspend fun fetchX(link: StoredSavedLink): FetchedMeta {
        val id = Regex("""(?:x\.com|twitter\.com)/[^/]+/status(?:es)?/(\d+)""", RegexOption.IGNORE_CASE)
            .find(link.pageUrl)
            ?.groupValues?.getOrNull(1)
            ?: return FetchedMeta()
        val body = httpGetString(
            url = "https://api.fxtwitter.com/2/status/$id",
            accept = "application/json",
            connectTimeoutMs = 4_000,
            readTimeoutMs = 6_000,
        )
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return FetchedMeta()
        val tweet = root.optJSONObject("status") ?: root.optJSONObject("tweet") ?: return FetchedMeta()
        val author = tweet.optJSONObject("author")
        val video = tweet.optJSONObject("media")?.optJSONArray("videos")?.optJSONObject(0)
        val parsed = parseFxTwitterPost(body, link.pageUrl)
        val text = parsed?.title?.takeIf { it.isNotBlank() && it != "(untitled)" }
            ?: tweet.optString("text").trim().takeIf { it.isNotBlank() }
        val screenName = author?.optString("screen_name").orEmpty().takeIf { it.isNotBlank() }
        val creator = parsed?.creator?.takeIf { it.isNotBlank() }
            ?: author?.optString("name").orEmpty().takeIf { it.isNotBlank() }
            ?: screenName?.let { "@$it" }.orEmpty()
        val thumb = parsed?.thumbnailUrl?.takeIf { it.startsWith("http") }
            ?: video?.optString("thumbnail_url")?.takeIf { it.startsWith("http") }
        val durationMs = video?.optDouble("duration", 0.0)
            ?.takeIf { it > 0.0 }
            ?.let { (it * 1000.0).toLong() }
            ?: parsed?.durationSec?.takeIf { it > 0 }?.times(1000L)
        val viewCount = tweet.optLong("views", 0L).takeIf { it > 0L }
            ?: tweet.optLong("view_count", 0L).takeIf { it > 0L }
            ?: parsed?.viewCount?.takeIf { it > 0L }
        val likeCount = tweet.optLong("likes", 0L).takeIf { it > 0L }
            ?: tweet.optLong("like_count", 0L).takeIf { it > 0L }
            ?: parsed?.likeCount?.takeIf { it > 0L }
        return FetchedMeta(
            title = text.orEmpty(),
            creator = creator,
            creatorHandle = screenName?.let { if (it.startsWith("@")) it else "@$it" },
            thumbnailUrl = thumb,
            durationMs = durationMs,
            viewCount = viewCount,
            likeCount = likeCount,
        )
    }

    private suspend fun fetchReddit(link: StoredSavedLink): FetchedMeta {
        val id = Regex("""/comments/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(link.pageUrl)
            ?.groupValues?.getOrNull(1)
            ?: Regex("""redd\.it/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
                .find(link.pageUrl)
                ?.groupValues?.getOrNull(1)
            ?: return FetchedMeta()
        val sub = Regex("""/r/([A-Za-z0-9_]+)/comments/""", RegexOption.IGNORE_CASE)
            .find(link.pageUrl)
            ?.groupValues?.getOrNull(1).orEmpty()
        val url = if (sub.isNotBlank()) {
            "https://embed.reddit.com/r/$sub/comments/$id/?embed=true"
        } else {
            "https://embed.reddit.com/comments/$id/?embed=true"
        }
        val body = try {
            httpGetString(
                url = url,
                accept = "text/html",
                connectTimeoutMs = 4_000,
                readTimeoutMs = 6_000,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.d(TAG, "Reddit metadata unavailable for $id: ${error.message}")
            return FetchedMeta()
        }
        val post = parseRedditEmbedPost(body) ?: return FetchedMeta()
        return FetchedMeta(
            title = post.title.takeIf { it.isNotBlank() && it != "(untitled)" }.orEmpty(),
            creator = post.author.takeIf { it.isNotBlank() }?.let { "u/$it" }.orEmpty(),
            creatorHandle = post.author.takeIf { it.isNotBlank() }?.let { "u/$it" },
            thumbnailUrl = post.thumbnailUrl.takeIf { it.startsWith("http") },
            durationMs = post.durationSec.takeIf { it > 0 }?.times(1000L),
            likeCount = post.score.takeIf { it > 0L },
        )
    }

    private suspend fun fetchTikTok(link: StoredSavedLink): FetchedMeta {
        val oembedBody = try {
            httpGetString(
                url = "https://www.tiktok.com/oembed?url=" +
                    URLEncoder.encode(link.pageUrl, "UTF-8"),
                accept = "application/json",
                connectTimeoutMs = 4_000,
                readTimeoutMs = 6_000,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.d(TAG, "TikTok oEmbed unavailable for ${link.pageUrl}: ${error.message}")
            null
        }
        val oembedJson = oembedBody?.let { runCatching { JSONObject(it) }.getOrNull() }
        val oembedItem = oembedBody?.let { parseOEmbedMetadata(it, "TIKTOK", link.pageUrl) }
        val oTitle = oembedItem?.title
            ?.takeIf { it.isNotBlank() && it != "TikTok video" }
            .orEmpty()
        val oCreator = oembedJson?.optString("author_name").orEmpty()
            .takeIf { it.isNotBlank() }
            ?: oembedItem?.creator?.takeIf { it.isNotBlank() && it != "TikTok" }.orEmpty()
        val oThumb = oembedItem?.thumbnailUrl?.takeIf { it.startsWith("http") }
        val oAuthorUrl = oembedJson?.optString("author_url").orEmpty()
        val oHandle = oembedJson?.optString("author_unique_id")
            ?.takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("@")) it else "@$it" }
            ?: Regex("""tiktok\.com/@([A-Za-z0-9._]+)""")
                .find(oAuthorUrl)
                ?.groupValues
                ?.getOrNull(1)
                ?.let { "@$it" }

        // Existing hydration parser: read the video page's itemStruct for
        // duration/counts/creator when TikTok serves the page HTML.
        val hydration = try {
            val html = httpGetString(
                url = link.pageUrl,
                accept = "text/html",
                connectTimeoutMs = 4_000,
                readTimeoutMs = 6_000,
                userAgent = DESKTOP_SEARCH_UA,
            )
            TikTokPagePolicy.parseVideoPage(html)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.d(TAG, "TikTok hydration unavailable for ${link.pageUrl}: ${error.message}")
            null
        }
        val title = oTitle.ifBlank { hydration?.title.orEmpty() }
        val creator = oCreator.ifBlank { hydration?.creator.orEmpty() }
        val handle = oHandle ?: hydration?.creator?.takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("@")) it else "@$it" }
        var meta = FetchedMeta(
            title = title,
            creator = creator,
            creatorHandle = handle,
            thumbnailUrl = oThumb,
            durationMs = hydration?.durationSec?.takeIf { it > 0 }?.times(1000L),
            viewCount = hydration?.viewCount?.takeIf { it > 0L },
            likeCount = hydration?.likeCount?.takeIf { it > 0L },
        )
        // TikTok's public oEmbed often carries only embed HTML and the video
        // page is intermittently login-walled, leaving no cover URL. Fall back
        // to the same keyless TikWM endpoint the feed resolver already uses so
        // the saved row can still pin a durable miniature.
        if (meta.thumbnailUrl.isNullOrBlank() || meta.durationMs == null || meta.likeCount == null) {
            val tikwm = fetchTikwmMeta(link.pageUrl)
            if (tikwm != null) {
                meta = FetchedMeta(
                    title = meta.title.ifBlank { tikwm.title },
                    creator = meta.creator.ifBlank { tikwm.creator },
                    creatorHandle = meta.creatorHandle ?: tikwm.creatorHandle,
                    thumbnailUrl = meta.thumbnailUrl?.takeIf { it.isNotBlank() }
                        ?: tikwm.thumbnailUrl,
                    durationMs = meta.durationMs ?: tikwm.durationMs,
                    viewCount = meta.viewCount ?: tikwm.viewCount,
                    likeCount = meta.likeCount ?: tikwm.likeCount,
                )
            }
        }
        return meta
    }

    private suspend fun fetchTikwmMeta(pageUrl: String): FetchedMeta? {
        val body = try {
            httpGetString(
                url = "https://www.tikwm.com/api/?url=" +
                    URLEncoder.encode(pageUrl, "UTF-8") + "&hd=1",
                accept = "application/json",
                connectTimeoutMs = 4_000,
                readTimeoutMs = 6_000,
                userAgent = DESKTOP_SEARCH_UA,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.d(TAG, "TikWM metadata unavailable for $pageUrl: ${error.message}")
            return null
        }
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val data = root.optJSONObject("data") ?: return null
        val author = data.optJSONObject("author")
        val uniqueId = author?.optString("unique_id").orEmpty().takeIf { it.isNotBlank() }
        val cover = sequenceOf("cover", "origin_cover", "ai_dynamic_cover")
            .map { data.optString(it).orEmpty() }
            .firstOrNull { it.startsWith("http") }
        return FetchedMeta(
            title = data.optString("title").orEmpty().takeIf { it.isNotBlank() }.orEmpty(),
            creator = author?.optString("nickname").orEmpty().takeIf { it.isNotBlank() }.orEmpty(),
            creatorHandle = uniqueId?.let { if (it.startsWith("@")) it else "@$it" },
            thumbnailUrl = cover,
            durationMs = data.optInt("duration", 0).takeIf { it > 0 }?.times(1000L),
            viewCount = data.optLong("play_count", 0L).takeIf { it > 0L },
            likeCount = data.optLong("digg_count", 0L).takeIf { it > 0L },
        )
    }

    private suspend fun fetchInstagram(
        storage: FeedStorage,
        link: StoredSavedLink,
    ): FetchedMeta {
        // 1. Cached local metadata: the feed row (if it still exists) already
        // carries the discovery snapshot for this URL.
        val cached = runCatching {
            storage.loadCandidates().firstOrNull { it.pageUrl == link.pageUrl }
        }.getOrNull()
        if (cached != null) {
            val cachedMeta = cached.toFetchedMeta()
            if (cachedMeta.title.isNotBlank() && !cachedMeta.thumbnailUrl.isNullOrBlank() &&
                (cachedMeta.durationMs != null || cachedMeta.viewCount != null)
            ) {
                return cachedMeta
            }
            if (cachedMeta.hasAny && cachedMeta.thumbnailUrl.isNullOrBlank()) {
                // Still try one bounded probe for a thumbnail, but keep the cached text.
                val probed = probeInstagram(storage.appContextRef, link.pageUrl)
                if (probed != null) {
                    val probedMeta = probed.toFetchedMeta()
                    return FetchedMeta(
                        title = cachedMeta.title.ifBlank { probedMeta.title },
                        creator = cachedMeta.creator.ifBlank { probedMeta.creator },
                        creatorHandle = cachedMeta.creatorHandle ?: probedMeta.creatorHandle,
                        thumbnailUrl = cachedMeta.thumbnailUrl ?: probedMeta.thumbnailUrl,
                        durationMs = cachedMeta.durationMs ?: probedMeta.durationMs,
                        viewCount = cachedMeta.viewCount ?: probedMeta.viewCount,
                        likeCount = cachedMeta.likeCount ?: probedMeta.likeCount,
                    )
                }
                return cachedMeta
            }
        }
        // 2. Bounded single yt-dlp metadata probe (never plays/records an eat).
        val probed = probeInstagram(storage.appContextRef, link.pageUrl) ?: return FetchedMeta()
        return probed.toFetchedMeta()
    }

    private fun FeedItem.toFetchedMeta(): FetchedMeta {
        val title = title.takeIf { it.isNotBlank() && it != "(untitled)" }.orEmpty()
        val creatorName = creator.takeIf { it.isNotBlank() }.orEmpty()
        return FetchedMeta(
            title = title,
            creator = creatorName,
            creatorHandle = creatorName.takeIf { it.startsWith("@") || it.startsWith("u/") },
            thumbnailUrl = thumbnailUrl.takeIf { it.startsWith("http") },
            durationMs = durationSec.takeIf { it > 0 }?.times(1000L),
            viewCount = viewCount.takeIf { it > 0L },
            likeCount = likeCount.takeIf { it > 0L },
        )
    }

    private fun JSONObject.toFetchedMeta(): FetchedMeta {
        val uploader = optString("uploader").ifBlank {
            optString("channel").ifBlank { optString("uploader_id") }
        }
        val uploaderId = optString("uploader_id").takeIf {
            it.isNotBlank() && !it.all(Char::isDigit)
        }
        val durationSec = optDouble("duration", 0.0).takeIf { it.isFinite() && it > 0.0 }
        return FetchedMeta(
            title = optString("title").takeIf { it.isNotBlank() && it != "(untitled)" }.orEmpty(),
            creator = uploader.takeIf { it.isNotBlank() }.orEmpty(),
            creatorHandle = uploaderId?.let { if (it.startsWith("@")) it else "@$it" },
            thumbnailUrl = optString("thumbnail").takeIf { it.startsWith("http") },
            durationMs = durationSec?.let { (it * 1000.0).toLong() },
            viewCount = optLong("view_count", 0L).takeIf { it > 0L },
            likeCount = optLong("like_count", 0L).takeIf { it > 0L },
        )
    }

    private suspend fun probeInstagram(context: Context, pageUrl: String): JSONObject? =
        instagramProbeMutex.withLock {
            withTimeoutOrNull(INSTAGRAM_PROBE_TIMEOUT_MS) {
                try {
                    if (!runCatching { YoutubeDL.getInstance().init(context) }.isSuccess) {
                        return@withTimeoutOrNull null
                    }
                    val request = YoutubeDLRequest(pageUrl).apply {
                        addOption("--skip-download")
                        addOption("--dump-json")
                        addOption("--no-playlist")
                        addOption("--ignore-config")
                        addOption("--no-warnings")
                        addOption("--socket-timeout", "7")
                        addOption("--retries", "0")
                        addOption("--extractor-retries", "0")
                    }
                    val requestId = "saved-ig-${probeCounter.incrementAndGet()}-${System.currentTimeMillis()}"
                    val response = executeYoutubeDlCancellable(request, requestId, pageUrl)
                    val line = response.out.trim().lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("{") }
                        ?: return@withTimeoutOrNull null
                    runCatching { JSONObject(line) }.getOrNull()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.d(TAG, "Instagram probe failed for $pageUrl: ${error.message}")
                    null
                }
            }
        }

    private suspend fun executeYoutubeDlCancellable(
        request: YoutubeDLRequest,
        requestId: String,
        pageUrl: String,
    ): YoutubeDLResponse = suspendCancellableCoroutine { continuation ->
        val worker = Thread({
            try {
                val response = YoutubeDL.getInstance().execute(request, requestId, null)
                if (continuation.isActive) continuation.resume(response)
            } catch (error: Throwable) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }, "feeder-saved-ytdlp-$requestId").apply { isDaemon = true }
        continuation.invokeOnCancellation {
            Log.d(TAG, "Cancelling saved IG probe pid=$requestId url=$pageUrl")
            val killer = Thread({
                val deadline = System.currentTimeMillis() + 4_000L
                while (System.currentTimeMillis() < deadline) {
                    if (runCatching {
                            YoutubeDL.getInstance().destroyProcessById(requestId)
                        }.getOrDefault(false)
                    ) {
                        return@Thread
                    }
                    if (!worker.isAlive) return@Thread
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }, "feeder-saved-ytdlp-kill-$requestId").apply { isDaemon = true }
            killer.start()
        }
        worker.start()
    }

    // ------------------------------------------------------------------
    // Thumbnail downloads + pinning
    // ------------------------------------------------------------------

    private suspend fun downloadPinnedThumb(
        storage: FeedStorage,
        pageUrl: String,
        thumbUrl: String?,
    ): String? = withContext(Dispatchers.IO) {
        val dir = File(storage.filesDirPath, THUMBS_DIR)
        if (!dir.exists() && !dir.mkdirs()) return@withContext null
        val fileName = SavedLinkFormat.thumbFileName(pageUrl)
        val target = File(dir, fileName)
        if (target.isFile && target.length() > 0L) return@withContext fileName

        val candidates = thumbnailCandidates(pageUrl, thumbUrl)
        for (candidate in candidates) {
            if (!isActive) return@withContext null
            val temp = File(dir, "$fileName.tmp")
            val ok = runCatching { downloadImage(candidate, temp) }.getOrDefault(false)
            if (ok && temp.isFile && temp.length() > 0L) {
                val moved = temp.renameTo(target) ||
                    runCatching {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                        true
                    }.getOrDefault(false)
                if (moved) return@withContext fileName
            }
            deleteFileQuietly(temp)
        }
        null
    }

    private fun thumbnailCandidates(pageUrl: String, thumbUrl: String?): List<String> {
        val out = ArrayList<String>()
        thumbUrl?.takeIf { it.startsWith("http") }?.let { out += it }
        val ytId = youtubeVideoId(pageUrl)
        if (ytId != null) {
            out += "https://i.ytimg.com/vi/$ytId/hqdefault.jpg"
            out += "https://i.ytimg.com/vi/$ytId/mqdefault.jpg"
        }
        return out.distinct()
    }

    private fun youtubeVideoId(pageUrl: String): String? {
        val patterns = listOf(
            Regex("""(?:youtube\.com/watch\?[^#]*\bv=|youtu\.be/|youtube\.com/shorts/|youtube\.com/embed/|youtube\.com/live/)([A-Za-z0-9_-]{11})""", RegexOption.IGNORE_CASE),
        )
        for (pattern in patterns) {
            val id = pattern.find(pageUrl)?.groupValues?.getOrNull(1)
            if (id != null) return id
        }
        return null
    }

    private fun downloadImage(url: String, dest: File): Boolean {
        val conn = URL(url).openConnection() as? HttpURLConnection ?: return false
        conn.requestMethod = "GET"
        conn.connectTimeout = 4_000
        conn.readTimeout = 8_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", DESKTOP_SEARCH_UA)
        conn.setRequestProperty("Accept", "image/avif,image/webp,image/jpeg,image/png,image/*;q=0.8,*/*;q=0.5")
        try {
            val code = conn.responseCode
            if (code !in 200..299) return false
            var header = ByteArray(0)
            var total = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var first = true
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        if (first) {
                            header = buffer.copyOfRange(0, minOf(read, 12))
                            first = false
                        }
                        total += read
                        if (total > MAX_IMAGE_BYTES) throw IOException("Thumbnail too large")
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (total < 100L || !isImageMagic(header)) {
                deleteFileQuietly(dest)
                return false
            }
            return true
        } catch (error: Exception) {
            deleteFileQuietly(dest)
            throw error
        } finally {
            conn.disconnect()
        }
    }

    private fun deleteFileQuietly(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {
            // Best-effort cleanup: a missing or locked temp file is harmless.
        }
    }

    private fun isImageMagic(header: ByteArray): Boolean {
        fun at(index: Int): Int = header.getOrNull(index)?.toInt()?.and(0xFF) ?: -1
        val jpeg = at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF
        val png = at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47
        val webp = at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50
        val gif = at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46
        return jpeg || png || webp || gif
    }
}
