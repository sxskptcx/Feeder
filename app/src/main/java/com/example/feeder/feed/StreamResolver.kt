package com.example.feeder.feed

import android.content.Context
import android.net.Uri
import android.text.Html
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * A video/post page resolved to a direct playable stream.
 *
 * [streamUrl] is a short-lived CDN URL (mp4/m3u8) — it expires within hours, so
 * it is never persisted. [httpHeaders] are the headers ExoPlayer must send with
 * every request for this stream (User-Agent, Referer, Cookie, ... as reported by
 * yt-dlp or set for Reddit), otherwise CDNs like X reject the requests.
 */
data class ResolvedStream(
    val pageUrl: String,
    val streamUrl: String,
    val title: String,
    val creator: String,
    val durationSec: Int,
    val httpHeaders: Map<String, String> = emptyMap(),
)

/**
 * Application-scoped stream resolver and extraction cache.
 *
 * Extraction runs in [scope], which is intentionally independent of any
 * composition. A page swipe can stop a UI coroutine waiting for a result, but
 * it cannot cancel the shared [Deferred] doing the extraction. Concurrent
 * requests for the same URL also share one extraction through [cache].
 */
object StreamResolver {
    private val scope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.IO +
            CoroutineExceptionHandler { _, throwable ->
                // Never let an unhandled resolver coroutine reach the process's
                // default uncaught-exception handler.
                Log.e(RESOLVER_TAG, "Unhandled stream resolver exception", throwable)
            },
    )
    private val cache = ConcurrentHashMap<String, Deferred<ResolvedStream>>()
    private val initMutex = Mutex()
    private val startupLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var startup: Deferred<Result<Unit>>? = null

    /**
     * Starts the one-time startup initialization: initialize the bundled
     * yt-dlp/FFmpeg runtimes, then attempt one NIGHTLY yt-dlp update. The
     * update is best-effort, but extraction waits for the attempt to finish so
     * YouTube/Instagram/X never race the startup update.
     */
    fun initialize(context: Context) {
        val applicationContext = context.applicationContext
        synchronized(startupLock) {
            if (startup == null) {
                startup = scope.async {
                    initializeInternal(applicationContext)
                }
            }
        }
    }

    /** Suspends until the one-time startup initialization has completed. */
    suspend fun awaitInitialization(): Result<Unit> {
        val deferred = startup
            ?: error("StreamResolver.initialize(context) must be called before resolving")
        return deferred.await()
    }

    /**
     * Resolve a video/post page URL to a direct playable stream + metadata.
     * Repeated calls share the same app-scoped extraction.
     */
    suspend fun resolve(pageUrl: String): ResolvedStream {
        var key = ""
        var deferred: Deferred<ResolvedStream>? = null

        return try {
            key = pageUrl.trim()
            require(key.isNotEmpty()) { "Page URL must not be blank" }

            deferred = cache.computeIfAbsent(key) { url ->
                scope.async {
                    resolveUncached(url)
                }
            }
            deferred.await()
        } catch (cancelled: CancellationException) {
            // Cancelling this waiter must not cancel an active shared extraction.
            // A Deferred that was itself cancelled is safe to evict.
            deferred?.takeIf { it.isCancelled }?.let { cache.remove(key, it) }
            throw cancelled
        } catch (error: Throwable) {
            // This is the top-level safety boundary for every extractor and
            // fallback. Convert even Error subclasses into a normal exception
            // so a failed extractor cannot crash the app.
            deferred?.let { cache.remove(key, it) }
            throw IOException(
                "Unable to resolve media URL: ${error.message ?: error::class.java.simpleName}",
                error,
            )
        }
    }

    private suspend fun initializeInternal(context: Context): Result<Unit> =
        initMutex.withLock {
            if (initialized) return@withLock Result.success(Unit)

            runCatching {
                // Blocking native init (unzips python/ffmpeg/yt-dlp payloads):
                // both must complete before executing any request.
                YoutubeDL.getInstance().init(context)
                FFmpeg.getInstance().init(context)

                // This startup deferred is created only once, so the NIGHTLY
                // update runs exactly once per process and extraction waits for
                // its result. A failed update is non-fatal because the bundled
                // yt-dlp remains usable.
                runCatching {
                    YoutubeDL.getInstance().updateYoutubeDL(
                        context,
                        YoutubeDL.UpdateChannel.NIGHTLY,
                    )
                }.onFailure { error ->
                    Log.w(RESOLVER_TAG, "yt-dlp NIGHTLY update failed", error)
                }
                initialized = true
                Unit
            }
        }

    private suspend fun resolveUncached(pageUrl: String): ResolvedStream =
        withContext(Dispatchers.IO) {
            when (val reddit = RedditUrl.parse(pageUrl)) {
                is RedditUrl.Post -> resolveRedditPost(reddit.postId)
                is RedditUrl.Video -> resolveRedditVideo(reddit.videoId)
                null -> {
                    if (isTikTokUrl(pageUrl)) {
                        // TikTok bypasses yt-dlp entirely and uses the direct API.
                        resolveTikTokViaTikwm(pageUrl)
                    } else {
                        awaitInitialization().getOrThrow()
                        resolveViaYoutubeDL(pageUrl)
                    }
                }
            }
        }

    // ------------------------------------------------------------------
    // YoutubeDL (yt-dlp) path — YouTube, X, Instagram, ...
    // ------------------------------------------------------------------

    private fun resolveViaYoutubeDL(pageUrl: String): ResolvedStream {
        // Keep the existing format selection unchanged for every non-TikTok source.
        return extractWithYoutubeDL(
            pageUrl = pageUrl,
            formatSelector = "best[ext=mp4]/best",
        )
    }

    /** Resolves TikTok directly through TikWM without invoking yt-dlp. */
    private fun resolveTikTokViaTikwm(pageUrl: String): ResolvedStream {
        val encodedUrl = URLEncoder.encode(pageUrl, "UTF-8")
        val apiUrl = "https://www.tikwm.com/api/?url=$encodedUrl&hd=1"
        val responseBody = fetchTikwmJson(apiUrl)
        val root = try {
            JSONObject(responseBody)
        } catch (error: Exception) {
            throw IOException("TikWM returned invalid JSON", error)
        }
        if (root.optInt("code", -1) != 0) {
            throw IOException(
                "TikWM API failed (code ${root.optInt("code", -1)}): " +
                    root.optString("msg", "unknown error"),
            )
        }
        val data = root.optJSONObject("data")
            ?: throw IOException("TikWM response contains no data object")
        val hdPlay = data.optNonEmptyString("hdplay")
        val regularPlay = data.optNonEmptyString("play")
        val returnedUrl = hdPlay.ifBlank { regularPlay }
        if (returnedUrl.isBlank()) {
            throw IOException("TikWM response contains no playable video URL")
        }
        val streamUrl = if (returnedUrl.startsWith("/")) {
            "https://www.tikwm.com$returnedUrl"
        } else {
            returnedUrl
        }
        val title = data.optNonEmptyString("title").ifBlank { "(untitled)" }
        val duration = data.optInt("duration", 0)
        val author = data.optJSONObject("author")
            ?.optNonEmptyString("nickname")
            .orEmpty()

        return createResolvedStream(
            pageUrl = pageUrl,
            streamUrl = streamUrl,
            title = title,
            creator = author.ifBlank { "TikTok" },
            durationSec = duration,
            // TikWM returns direct CDN URLs that must not carry TikTok's
            // rejected User-Agent/Cookie/Referer headers.
            httpHeaders = emptyMap(),
        )
    }

    private fun fetchTikwmJson(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", TIKTOK_DESKTOP_USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code for TikWM API")
            }
            connection.inputStream.use { it.bufferedReader().readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun extractWithYoutubeDL(
        pageUrl: String,
        formatSelector: String,
    ): ResolvedStream {
        val request = YoutubeDLRequest(pageUrl).apply {
            // Never resolve whole playlists/profiles, only the single item.
            addOption("--no-playlist")
            addOption("-f", formatSelector)
        }
        // Blocking call — safe here because we are already on Dispatchers.IO.
        val info = YoutubeDL.getInstance().getInfo(request)
        val direct = info.url
        val manifest = info.manifestUrl
        val streamUrl = when {
            !direct.isNullOrBlank() -> direct
            !manifest.isNullOrBlank() -> manifest // HLS/DASH manifest
            else -> throw IOException("Extractor returned no stream URL for $pageUrl")
        }
        val extractedHeaders = info.httpHeaders ?: emptyMap()
        return createResolvedStream(
            pageUrl = info.webpageUrl ?: pageUrl,
            streamUrl = streamUrl,
            title = info.title ?: info.fulltitle ?: "(untitled)",
            creator = info.uploader ?: info.uploaderId ?: "Unknown creator",
            durationSec = info.duration,
            // Forward yt-dlp's headers so User-Agent/Referer/Cookie survive and
            // CDNs (X, Instagram) accept ExoPlayer's requests.
            httpHeaders = extractedHeaders,
        )
    }

    // ------------------------------------------------------------------
    // Reddit path — Arctic Shift + rxddit fallback, no authentication
    // ------------------------------------------------------------------

    /**
     * Resolve a Reddit post without reddit.com's authenticated JSON endpoint.
     * Arctic Shift is tried first; rxddit's public Open Graph metadata is the
     * zero-auth fallback.
     */
    private fun resolveRedditPost(postId: String): ResolvedStream {
        try {
            return resolveArcticShiftPost(postId)
        } catch (arcticError: Exception) {
            try {
                return resolveRxdditPost(postId)
            } catch (rxdditError: Exception) {
                rxdditError.addSuppressed(arcticError)
                throw IOException(
                    "Unable to resolve Reddit post $postId via Arctic Shift or rxddit",
                    rxdditError,
                )
            }
        }
    }

    /** Fetch Arctic Shift's public post archive and pull out reddit_video. */
    private fun resolveArcticShiftPost(postId: String): ResolvedStream {
        val apiUrl =
            "https://arctic-shift.photon-reddit.com/api/posts/ids?ids=$postId"
        val post = parseFirstJsonObject(httpGetString(apiUrl, accept = "application/json"))

        val video = post.optJSONObject("media")?.optJSONObject("reddit_video")
            ?: post.optJSONObject("secure_media")?.optJSONObject("reddit_video")
            ?: throw IOException(
                "Arctic Shift post $postId has no media.reddit_video",
            )

        // hls_url (m3u8, includes audio) first, progressive mp4 as fallback.
        val hlsUrl = video.optNonEmptyString("hls_url")
        val fallbackUrl = video.optNonEmptyString("fallback_url")
        val streamUrl = hlsUrl.ifBlank { fallbackUrl }
        if (streamUrl.isBlank()) {
            throw IOException(
                "Arctic Shift post $postId has no media.reddit_video.hls_url/fallback_url",
            )
        }

        val title = post.optNonEmptyString("title").ifBlank { "(untitled)" }
        val author = post.optNonEmptyString("author").ifBlank { "?" }
        val duration = video.optDouble("duration", 0.0).toInt()

        return createResolvedStream(
            pageUrl = "https://www.reddit.com/comments/$postId",
            streamUrl = streamUrl,
            title = title,
            creator = "u/$author",
            durationSec = duration,
            httpHeaders = REDDIT_MEDIA_HEADERS,
        )
    }

    /** Parse the public rxddit mirror and read its og:video metadata. */
    private fun resolveRxdditPost(postId: String): ResolvedStream {
        val html = httpGetString(
            "https://rxddit.com/comments/$postId",
            accept = "text/html",
        )
        val streamUrl = findMetaContent(html, "property", "og:video")
            ?: findMetaContent(html, "property", "og:video:secure_url")
            ?: findMetaContent(html, "name", "og:video")
            ?: throw IOException("rxddit post $postId has no og:video metadata")

        val title = findMetaContent(html, "property", "og:title")
            ?: findMetaContent(html, "name", "title")
            ?: "(untitled)"
        val author = findMetaContent(html, "name", "author")
            ?: findMetaContent(html, "property", "author")
            ?: "?"

        return createResolvedStream(
            pageUrl = "https://www.reddit.com/comments/$postId",
            streamUrl = streamUrl,
            title = title,
            creator = "u/${author.removePrefix("u/")}",
            durationSec = 0,
            httpHeaders = REDDIT_MEDIA_HEADERS,
        )
    }

    /** v.redd.it/<id> serves HLS (with audio) and progressive mp4s directly. */
    private fun resolveRedditVideo(videoId: String): ResolvedStream {
        val candidates = listOf(
            "HLSPlaylist.m3u8", // includes audio
            "DASH_1080.mp4", "DASH_720.mp4", "DASH_480.mp4",
            "DASH_360.mp4", "DASH_240.mp4",
        )
        for (file in candidates) {
            val url = "https://v.redd.it/$videoId/$file"
            if (httpProbe(url)) {
                return createResolvedStream(
                    pageUrl = "https://v.redd.it/$videoId",
                    streamUrl = url,
                    title = "(Reddit video)",
                    creator = "v.redd.it",
                    durationSec = 0,
                    httpHeaders = REDDIT_MEDIA_HEADERS,
                )
            }
        }
        throw IOException("v.redd.it/$videoId: no playable stream found")
    }

    // ------------------------------------------------------------------
    // HTTP and metadata helpers (called from the IO dispatcher only)
    // ------------------------------------------------------------------

    private fun createResolvedStream(
        pageUrl: String,
        streamUrl: String,
        title: String,
        creator: String,
        durationSec: Int,
        httpHeaders: Map<String, String>,
    ): ResolvedStream {
        val safeStreamUrl = streamUrl.trim()
        if (!isSafeHttpUrl(safeStreamUrl)) {
            throw IOException("Extractor returned an invalid media URL for $pageUrl")
        }
        return ResolvedStream(
            pageUrl = pageUrl,
            streamUrl = safeStreamUrl,
            title = title,
            creator = creator,
            durationSec = durationSec,
            httpHeaders = sanitizeHttpHeaders(httpHeaders),
        )
    }

    private fun isSafeHttpUrl(url: String): Boolean =
        url.isNotBlank() &&
            url.startsWith("http", ignoreCase = true) &&
            url.none { character ->
                character.code < 0x20 || character.code == 0x7F
            }

    private fun sanitizeHttpHeaders(headers: Map<String, String>): Map<String, String> {
        val sanitized = linkedMapOf<String, String>()
        headers.forEach { (name, value) ->
            val safeName = sanitizeHeaderText(name)
            val safeValue = sanitizeHeaderText(value)
            if (safeName.isNotEmpty() && safeValue.isNotEmpty()) {
                sanitized[safeName] = safeValue
            }
        }
        return sanitized
    }

    /** Remove CR/LF and non-printable ASCII control characters. */
    private fun sanitizeHeaderText(value: String?): String =
        value
            ?.filter { character ->
                character.code > 0x1F && character.code != 0x7F
            }
            ?.trim()
            .orEmpty()

    private fun JSONObject.optNonEmptyString(name: String): String =
        if (isNull(name)) "" else optString(name).trim()

    private fun parseFirstJsonObject(body: String): JSONObject {
        val trimmed = body.trim()
        return when {
            trimmed.startsWith("[") -> {
                JSONArray(trimmed).optJSONObject(0)
                    ?: throw IOException("Arctic Shift returned an empty post array")
            }
            trimmed.startsWith("{") -> {
                val root = JSONObject(trimmed)
                root.optJSONArray("data")?.optJSONObject(0)
                    ?: root.optJSONArray("posts")?.optJSONObject(0)
                    ?: root.optJSONObject("data")
                    ?: root
            }
            else -> throw IOException("Unexpected JSON response from Arctic Shift")
        }
    }

    private fun httpGetString(url: String, accept: String): String {
        val conn = openConnection(url, accept)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $url")
            return conn.inputStream.use { it.bufferedReader().readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpProbe(url: String): Boolean = try {
        val conn = openConnection(url, accept = "*/*")
        conn.setRequestProperty("Range", "bytes=0-0")
        val code = conn.responseCode
        conn.disconnect()
        code == 200 || code == 206
    } catch (_: Exception) {
        false
    }

    private fun openConnection(
        url: String,
        accept: String,
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            REDDIT_MEDIA_HEADERS.forEach { (name, value) ->
                setRequestProperty(name, value)
            }
            setRequestProperty("Accept", accept)
        }

    private fun findMetaContent(
        html: String,
        attributeName: String,
        expectedValue: String,
    ): String? {
        META_TAG_REGEX.findAll(html).forEach { match ->
            val tag = match.value
            val attributeValue = readHtmlAttribute(tag, attributeName)
            if (attributeValue.equals(expectedValue, ignoreCase = true)) {
                val content = readHtmlAttribute(tag, "content")
                if (!content.isNullOrBlank()) {
                    return decodeHtmlEntities(content)
                }
            }
        }
        return null
    }

    private fun readHtmlAttribute(tag: String, attributeName: String): String? {
        val pattern = Regex(
            """\b""" + Regex.escape(attributeName) +
                """\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
            RegexOption.IGNORE_CASE,
        )
        val match = pattern.find(tag) ?: return null
        return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
    }

    private fun decodeHtmlEntities(value: String): String =
        Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString().trim()

    /** Classifies a URL as a Reddit post or a v.redd.it video. */
    private sealed interface RedditUrl {
        data class Post(val postId: String) : RedditUrl
        data class Video(val videoId: String) : RedditUrl

        companion object {
            fun parse(url: String): RedditUrl? {
                val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
                val host = uri.host?.lowercase() ?: return null
                val segments = uri.pathSegments
                return when {
                    host == "v.redd.it" && segments.isNotEmpty() -> Video(segments[0])
                    host == "reddit.com" || host.endsWith(".reddit.com") || host == "redd.it" -> {
                        val idx = segments.indexOf("comments")
                        when {
                            idx >= 0 && idx + 1 < segments.size -> Post(segments[idx + 1])
                            host == "redd.it" && segments.isNotEmpty() -> Post(segments[0])
                            else -> null
                        }
                    }
                    else -> null
                }
            }
        }
    }

    private const val RESOLVER_TAG = "StreamResolver"
    private const val TIKTOK_DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun isTikTokUrl(url: String): Boolean =
        url.contains("tiktok.com", ignoreCase = true)

    private val REDDIT_MEDIA_HEADERS = mapOf(
        "User-Agent" to "android:com.example.feeder:v0.1.0",
        "Accept" to "*/*",
    )

    private val META_TAG_REGEX = Regex(
        """<meta\s+[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
}
