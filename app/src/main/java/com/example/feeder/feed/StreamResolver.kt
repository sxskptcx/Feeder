package com.example.feeder.feed

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.text.Html
import android.util.Log
import com.example.feeder.R
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import com.example.feeder.discovery.FEEDER_HTTP_USER_AGENT
import com.example.feeder.discovery.XDiscoveryPolicy
import com.example.feeder.discovery.instagram.InstagramCookiePolicy
import com.example.feeder.discovery.instagram.InstagramSessionStore
import com.example.feeder.discovery.XResolverPolicy
import com.example.feeder.discovery.httpPostJson
import com.example.feeder.discovery.parseRedditEmbedPost
import com.example.feeder.discovery.readBoundedText
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
    /** Public view count when the source exposes one (0 = unknown). */
    val viewCount: Long = 0,
    /** Public like/upvote count when the source exposes one (0 = unknown). */
    val likeCount: Long = 0,
    /** Public release/publish timestamp (epoch ms; 0 = unknown). */
    val publishedAt: Long = 0L,
    /** Deterministic platform metadata flag for AI-generated media. */
    val isAiGenerated: Boolean = false,
    /** Deterministic platform metadata flag for Reddit NSFW media. */
    val isNsfw: Boolean = false,
    /** Caption/description text from the extractor (cleaned and bounded). */
    val description: String = "",
    /**
     * Extractor-provided keywords/tags (2.9a.1). Bounded later by
     * [com.example.feeder.storage.EvidencePolicy] before persistence.
     */
    val tags: List<String> = emptyList(),
    /** Extractor-provided categories/genres (2.9a.1). */
    val categories: List<String> = emptyList(),
    /** Bounded meaningful chapter titles when the extractor exposes them (6.5). */
    val chapters: List<String> = emptyList(),
    /** Bounded clean opening caption/transcript snippet (6.5; empty = unavailable). */
    val transcriptSnippet: String = "",
    /** Language when the extractor exposes it (empty = unknown). */
    val language: String = "",
    /** Origin/upload country code when exposed (e.g. TikWM region / TikTok locationCreated). */
    val region: String = "",
    /** Channel/creator subscriber count when exposed (0 = unknown). */
    val creatorSubscribers: Long = 0,
    val httpHeaders: Map<String, String> = emptyMap(),
    /**
     * Optional audio-only URL when [streamUrl] is a video-only adaptive stream
     * (e.g. YouTube DASH formats). ExoPlayer merges the two sources into one
     * playback session.
     */
    val audioStreamUrl: String? = null,
    /** Lifecycle diagnostics: time waiting for a resolver lane permit. */
    val resolveQueueWaitMs: Long = 0L,
    /** Lifecycle diagnostics: extractor + preflight execution time. */
    val resolveExecMs: Long = 0L,
    /** yt-dlp subprocess correlation id (empty for fast HTTP lane). */
    val subprocessId: String = "",
)

/** Thrown when one resolve exceeds its visible/prefetch hard timeout. */
class ResolveTimeoutException(
    val pageUrl: String,
    val timeoutMs: Long,
) : IOException("Resolve timeout after ${timeoutMs}ms for $pageUrl")

private fun isExternalVideoPageUrl(url: String): Boolean {
    val lower = url.lowercase()
    if (!lower.startsWith("http")) return false
    val host = runCatching { java.net.URI(url).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()
    return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") ||
        host == "vimeo.com" || host == "streamable.com" || host == "dailymotion.com" ||
        host == "clips.twitch.tv" || host == "twitch.tv"
}

/** Internal signal: a Reddit link post points at an external video page. */
private class RedditExternalVideoException(val url: String) :
    IOException("Reddit post links to external video $url")

/**
 * Application-scoped stream resolver and extraction cache.
 *
 * Extraction runs in [scope], which is intentionally independent of any
 * composition. A page swipe can stop a UI coroutine waiting for a result, but
 * it cannot cancel the shared [Deferred] doing the extraction. Concurrent
 * requests for the same URL also share one extraction through [cache].
 */
private val HTTP_STATUS_IN_MESSAGE = Regex("""\bHTTP (\d{3})\b""")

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
    private data class ResolveJob(
        val deferred: Deferred<ResolvedStream>,
        val waiters: AtomicInteger = AtomicInteger(0),
    )

    private val jobs = ConcurrentHashMap<String, ResolveJob>()
    private val initMutex = Mutex()
    private val startupLock = Any()

    /**
     * Physically isolated resolver lanes (no cross-blocking):
     *  - Fast HTTP lane: TikTok/TikWM, X/FxTwitter, Reddit v.redd.it HLS
     *    (concurrency 4) — NEVER waits on a Python process.
     *  - yt-dlp lane: YouTube, Instagram, rare fallbacks (concurrency 2),
     *    each process tracked by id and killed on cancel/timeout.
     */
    private val fastLane = PriorityPermitLane(ResolverLanePolicy.FAST_CONCURRENCY, "fast")
    private val ytdlpLane = PriorityPermitLane(ResolverLanePolicy.YTDLP_CONCURRENCY, "ytdlp")
    private val submitCounter = AtomicInteger(0)
    private val activeExtractions = AtomicInteger(0)
    private val updateStarted = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var ytdlpCacheDir: String? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var startup: Deferred<Result<Unit>>? = null

    /**
     * Starts the one-time startup initialization of the bundled yt-dlp/FFmpeg
     * runtimes. The (network-bound) yt-dlp update is deliberately NOT part of
     * this: it runs in the background at most once a week and never blocks
     * resolving a video.
     */
    fun initialize(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        ensureStartup(applicationContext)
    }

    private fun ensureStartup(context: Context) {
        synchronized(startupLock) {
            if (startup == null) {
                startup = scope.async {
                    initializeInternal(context)
                }
            }
        }
    }

    /** Suspends until the one-time startup initialization has completed. */
    suspend fun awaitInitialization(): Result<Unit> {
        val context = appContext
            ?: error("StreamResolver.initialize(context) must be called before resolving")
        ensureStartup(context)
        val deferred = synchronized(startupLock) { startup }
            ?: error("StreamResolver initialization is unavailable")
        return deferred.await()
    }

    /**
     * Resolve a video/post page URL to a direct playable stream + metadata.
     * Repeated calls share the same app-scoped extraction. [priority] selects
     * the hard timeout and lane-queue priority; cancelling/timing out the last
     * waiter cancels the underlying extraction (killing yt-dlp's subprocess).
     */
    suspend fun resolve(
        pageUrl: String,
        priority: ResolvePriority = ResolvePriority.NEXT,
    ): ResolvedStream = resolveInternal(pageUrl, priority, null)

    /**
     * Resolve for a concrete [FeedItem], carrying rich discovery metadata
     * (e.g. Shreddit selftext/score/flair/mediaUrl) into playback so thin
     * embed-only data never overwrites it.
     */
    suspend fun resolve(
        feedItem: FeedItem,
        priority: ResolvePriority = ResolvePriority.NEXT,
    ): ResolvedStream = resolveInternal(feedItem.pageUrl, priority, feedItem)

    private suspend fun resolveInternal(
        pageUrl: String,
        priority: ResolvePriority,
        feedItem: FeedItem?,
    ): ResolvedStream {
        val key = pageUrl.trim()
        require(key.isNotEmpty()) { "Page URL must not be blank" }
        val lane = ResolverLanePolicy.laneFor(key)
        val job = jobs.computeIfAbsent(key) { url ->
            ResolveJob(scope.async { resolveOnLane(url, lane, priority, feedItem) })
        }
        job.waiters.incrementAndGet()
        val timeoutMs = ResolverLanePolicy.timeoutFor(priority, key)
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val result = withTimeoutOrNull(timeoutMs) { job.deferred.await() }
            if (result == null) {
                Log.w(
                    RESOLVER_TAG,
                    "RESOLVE_TIMEOUT lane=$lane priority=$priority url=$key timeoutMs=$timeoutMs " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
                )
                throw ResolveTimeoutException(key, timeoutMs)
            }
            return result
        } catch (cancelled: CancellationException) {
            Log.w(RESOLVER_TAG, "RESOLVE_CANCELLED lane=$lane url=$key")
            throw cancelled
        } catch (timeout: ResolveTimeoutException) {
            if (job.deferred.isCompleted) jobs.remove(key, job)
            throw timeout
        } catch (error: Throwable) {
            jobs.remove(key, job)
            throw IOException(
                "Unable to resolve media URL: ${error.message ?: error::class.java.simpleName}",
                error,
            )
        } finally {
            val left = job.waiters.decrementAndGet()
            if (left <= 0) {
                if (!job.deferred.isCompleted) {
                    // Timeout/cancel with no remaining waiters: cancel the
                    // extractor; yt-dlp cancellation destroys its subprocess.
                    job.deferred.cancel(CancellationException("No waiters remain for $key"))
                    jobs.remove(key, job)
                } else if (job.deferred.isCancelled) {
                    jobs.remove(key, job)
                }
            }
        }
    }

    /** Cancel an in-flight extraction (swipe-away / outside priority window). */
    fun cancel(pageUrl: String) {
        val key = pageUrl.trim()
        val job = jobs.remove(key) ?: return
        if (!job.deferred.isCompleted) {
            Log.i(RESOLVER_TAG, "RESOLVE_CANCEL_REQUEST url=$key")
            job.deferred.cancel(CancellationException("Cancelled by feed window"))
        }
    }

    /** Cancel every extraction that is not in [keepUrls] (Refeed/window trim). */
    fun retainOnly(keepUrls: Set<String>) {
        for (key in jobs.keys.toList()) {
            if (key !in keepUrls) cancel(key)
        }
    }

    private suspend fun resolveOnLane(
        pageUrl: String,
        lane: ResolverLane,
        priority: ResolvePriority,
        feedItem: FeedItem?,
    ): ResolvedStream = resolveUncached(pageUrl, priority, feedItem)

    private suspend fun withLane(
        gate: PriorityPermitLane,
        lane: ResolverLane,
        priority: ResolvePriority,
        block: suspend () -> ResolvedStream,
    ): ResolvedStream {
        val waitStart = SystemClock.elapsedRealtime()
        return gate.withPermit(priority.rank) {
            val waitMs = (SystemClock.elapsedRealtime() - waitStart).coerceAtLeast(0L)
            val execStart = SystemClock.elapsedRealtime()
            val stream = block()
            val execMs = (SystemClock.elapsedRealtime() - execStart).coerceAtLeast(0L)
            val measured = stream.copy(
                resolveQueueWaitMs = waitMs,
                resolveExecMs = if (stream.resolveExecMs > 0) stream.resolveExecMs else execMs,
            )
            Log.d(
                RESOLVER_TAG,
                "LANE lane=$lane priority=$priority queueWaitMs=$waitMs execMs=$execMs url=${measured.pageUrl}",
            )
            measured
        }
    }

    private suspend fun withYtdlpLane(
        priority: ResolvePriority,
        block: suspend () -> ResolvedStream,
    ): ResolvedStream = withLane(ytdlpLane, ResolverLane.YTDLP, priority, block)

    private suspend fun initializeInternal(context: Context): Result<Unit> =
        initMutex.withLock {
            if (initialized) return@withLock Result.success(Unit)

            val result = runCatching {
                // Ensure an outdated extracted yt-dlp (e.g. the stale
                // 2025.11.12 bundled in youtubedl-android 0.18.1, whose
                // Instagram extractor fails every reel with a login-wall
                // error) is replaced by the bundled current release before the
                // library initializes. Newer runtime updates are preserved.
                syncBundledYoutubeDl(context)
                // Blocking native init (unzips python/ffmpeg/yt-dlp payloads):
                // both must complete before executing any request. This is a
                // local, one-time cost and stays off the main thread.
                YoutubeDL.getInstance().init(context)
                FFmpeg.getInstance().init(context)

                // Persistent yt-dlp cache (player JS / signature caches).
                // The library disables caching unless a cache dir is supplied,
                // which forces YouTube extraction to redo expensive work on
                // every call. Keep it inside filesDir so it survives reboots.
                ytdlpCacheDir = File(context.filesDir, YTDLP_CACHE_DIR)
                    .apply { mkdirs() }
                    .absolutePath
                initialized = true
                Unit
            }

            if (result.isFailure) {
                // Allow a later resolve() to retry initialization instead of
                // latching a failed startup forever.
                synchronized(startupLock) { startup = null }
            } else {
                scheduleYoutubeDlUpdate(context)
            }
            result
        }

    /**
     * Best-effort weekly yt-dlp update.
     *
     * The bundled yt-dlp always works, so extraction must never wait for this.
     * The update is throttled, delayed until extraction is idle, and only
     * recorded as attempted after it succeeds. A failed or skipped update
     * simply retries next process start.
     */
    private fun scheduleYoutubeDlUpdate(context: Context) {
        if (!updateStarted.compareAndSet(false, true)) return
        scope.launch {
            try {
                val prefs = context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                val lastAttempt = prefs.getLong(KEY_LAST_UPDATE_ATTEMPT, 0L)
                if (System.currentTimeMillis() - lastAttempt < UPDATE_INTERVAL_MS) return@launch

                // Give the first video a head start so the update's short
                // binary swap window cannot race the initial extraction.
                delay(UPDATE_GRACE_MS)
                var waitedMs = 0L
                while (activeExtractions.get() > 0 && waitedMs < UPDATE_MAX_WAIT_MS) {
                    delay(2_000)
                    waitedMs += 2_000
                }
                if (activeExtractions.get() > 0) return@launch

                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    context,
                    YoutubeDL.UpdateChannel.STABLE,
                )
                // Only successful attempts are throttled; offline/null/failed
                // runs retry on a later process start.
                when (status) {
                    YoutubeDL.UpdateStatus.DONE, YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> {
                        prefs.edit()
                            .putLong(KEY_LAST_UPDATE_ATTEMPT, System.currentTimeMillis())
                            .apply()
                        Log.i(RESOLVER_TAG, "yt-dlp update finished: $status")
                    }
                    null -> Log.w(
                        RESOLVER_TAG,
                        "yt-dlp update returned no status; will retry later",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // Offline devices, GitHub outages, ... are all non-fatal.
                Log.w(RESOLVER_TAG, "Background yt-dlp update failed", error)
            }
        }
    }

    /**
     * Keeps the extracted yt-dlp at least as new as the release bundled in
     * this APK. Older yt-dlp builds can break extractors (Instagram returned
     * "rate-limit reached or login required" for every reel on 2025.11.12);
     * newer runtime updates written by [scheduleYoutubeDlUpdate] are kept.
     */
    private fun syncBundledYoutubeDl(context: Context) {
        val prefs = context.getSharedPreferences(YOUTUBEDL_PREFS, Context.MODE_PRIVATE)
        val targetDir = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp")
        val target = File(targetDir, "yt-dlp")
        // Android's libcore ZipFile can reject the shebang-prefixed zipapp;
        // fall back to the library/persisted version marker when extraction
        // probe fails so we do not rewrite the 3 MB runtime on every start.
        val installedVersion = runCatching { readYoutubeDlVersion(target) }.getOrNull()
            ?: prefs.getString("dlpVersion", null)
                ?.takeIf { target.exists() && target.length() > 100_000L }
        val needsCopy = installedVersion == null ||
            compareVersions(installedVersion, BUNDLED_YTDLP_VERSION) < 0
        if (needsCopy) {
            targetDir.mkdirs()
            context.resources.openRawResource(R.raw.ytdlp).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            // Keep the library's updater pref in sync so it does not re-download
            // the same release on the next app start.
            prefs.edit()
                .putString("dlpVersion", BUNDLED_YTDLP_VERSION)
                .putString("dlpVersionName", "yt-dlp $BUNDLED_YTDLP_VERSION")
                .apply()
            Log.i(
                RESOLVER_TAG,
                "yt-dlp synced: installed=${installedVersion ?: "missing"} -> bundled=$BUNDLED_YTDLP_VERSION",
            )
        }
        // A newly bundled extractor invalidates old login-wall/timeout
        // failures (the stale 2025.11.12 build reported false login walls for
        // every reel): clear any persisted Instagram pause once per bundled
        // release so the fixed extractor is probed again.
        val acknowledged = prefs.getString(KEY_BUNDLED_YTDLP_ACK, null)
        if (needsCopy || acknowledged != BUNDLED_YTDLP_VERSION) {
            runCatching {
                com.example.feeder.discovery.DiscoveryTelemetry.requestInstagramProbe(context)
            }
            prefs.edit().putString(KEY_BUNDLED_YTDLP_ACK, BUNDLED_YTDLP_VERSION).apply()
        }
    }

    private fun readYoutubeDlVersion(file: File): String? {
        if (!file.exists() || file.length() < 100_000L) return null
        return java.util.zip.ZipFile(file).use { zip ->
            val entry = zip.getEntry("yt_dlp/version.py") ?: return null
            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            Regex("__version__\\s*=\\s*'([^']+)'").find(text)?.groupValues?.get(1)
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').mapNotNull { it.toIntOrNull() }
        val pb = b.split('.').mapNotNull { it.toIntOrNull() }
        for (index in 0 until maxOf(pa.size, pb.size)) {
            val left = pa.getOrElse(index) { 0 }
            val right = pb.getOrElse(index) { 0 }
            if (left != right) return left.compareTo(right)
        }
        return 0
    }

    private suspend fun resolveUncached(
        pageUrl: String,
        priority: ResolvePriority,
        feedItem: FeedItem? = null,
    ): ResolvedStream = withContext(Dispatchers.IO) {
        when (val reddit = RedditUrl.parse(pageUrl)) {
            is RedditUrl.Post -> try {
                withLane(fastLane, ResolverLane.FAST, priority) {
                    resolveRedditPost(reddit.postId, reddit.subreddit, feedItem)
                }
            } catch (external: RedditExternalVideoException) {
                // Link posts (e.g. r/videos -> YouTube) resolve through the
                // same keyless external resolver after the fast lane releases.
                resolveUncached(external.url, priority, null).copy(pageUrl = pageUrl)
            }
            is RedditUrl.Video -> withLane(fastLane, ResolverLane.FAST, priority) {
                resolveRedditVideo(reddit.videoId)
            }
            null -> {
                val xStatus = XUrl.parse(pageUrl)
                val youtube = YoutubeUrl.parse(pageUrl)
                when {
                    // TikTok: TikWM first, then the video page itself (fast lane).
                    isTikTokUrl(pageUrl) -> withLane(fastLane, ResolverLane.FAST, priority) {
                        resolveTikTok(pageUrl)
                    }
                    // YouTube: yt-dlp lane (cancellable subprocess).
                    youtube is YoutubeUrl.Video -> resolveYouTube(pageUrl, youtube.videoId, priority)
                    // X: FxTwitter fast lane, yt-dlp fallback on separate lane.
                    xStatus is XUrl.Status -> resolveXPost(pageUrl, xStatus.statusId, priority)
                    // Instagram: yt-dlp lane with explicit failure classification.
                    isInstagramUrl(pageUrl) -> resolveInstagram(pageUrl, priority, feedItem)
                    else -> {
                        awaitInitialization().getOrThrow()
                        resolveViaYoutubeDL(pageUrl, priority)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // YoutubeDL (yt-dlp) path — YouTube, X, Instagram, ...
    // ------------------------------------------------------------------

    private suspend fun resolveViaYoutubeDL(
        pageUrl: String,
        priority: ResolvePriority = ResolvePriority.NEXT,
        netscapeCookieContent: String? = null,
    ): ResolvedStream {
        // Request a single progressive stream that already contains both video
        // and audio. This avoids FFmpeg merging of separate DASH tracks (which
        // returns no single playable URL on YouTube) and avoids the DASH
        // demuxer entirely. best[ext=mp4] is widely supported by YouTube, X,
        // and Instagram; /best is the fallback for anything else.
        return withYtdlpLane(priority) {
            extractWithYoutubeDL(
                pageUrl = pageUrl,
                formatSelector = "best[ext=mp4][height<=1920]/best[ext=mp4]/best",
                netscapeCookieContent = netscapeCookieContent,
            )
        }
    }

    /**
     * Resolves an Instagram reel/post via yt-dlp with clear failure
     * classification so login-walled posts, photo carousels, and 403s are
     * logged accurately before silent quarantine.
     */
    private suspend fun resolveInstagram(
        pageUrl: String,
        priority: ResolvePriority = ResolvePriority.NEXT,
        feedItem: FeedItem? = null,
    ): ResolvedStream {
        // Prefer the direct playable MP4 URL captured by authenticated discovery
        // (video_versions). This is a fast HTTP preflight on the fast lane and
        // never waits on or starts a yt-dlp process.
        val directUrl = feedItem?.mediaUrl?.trim().orEmpty()
        if (directUrl.isNotBlank() && isSafeHttpUrl(directUrl)) {
            try {
                return withLane(fastLane, ResolverLane.FAST, priority) {
                    createResolvedStream(
                        pageUrl = pageUrl,
                        streamUrl = directUrl,
                        title = feedItem?.title?.takeIf { it.isNotBlank() } ?: "(untitled)",
                        creator = feedItem?.creator?.takeIf { it.isNotBlank() } ?: "Instagram",
                        durationSec = feedItem?.durationSec ?: 0,
                        httpHeaders = emptyMap(),
                        viewCount = feedItem?.viewCount ?: 0L,
                        likeCount = feedItem?.likeCount ?: 0L,
                        description = feedItem?.description.orEmpty(),
                        publishedAt = feedItem?.publishedAt ?: 0L,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.i(
                    RESOLVER_TAG,
                    "Instagram direct media unavailable for $pageUrl: " +
                        error.message.orEmpty().take(120),
                )
            }
        }
        awaitInitialization().getOrThrow()
        val jar = InstagramSessionStore.currentJar()
        val netscape = if (InstagramSessionStore.isConnectedNow() &&
            InstagramCookiePolicy.isComplete(jar)
        ) {
            runCatching { InstagramCookiePolicy.netscapeCookieFile(jar) }.getOrNull()
        } else {
            null
        }
        try {
            return resolveViaYoutubeDL(pageUrl, priority, netscapeCookieContent = netscape)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val raw = (error.message ?: error.cause?.message).orEmpty()
            val lower = raw.lowercase()
            val classification = when {
                lower.contains("login") || lower.contains("cookies") ||
                    lower.contains("rate-limit") || lower.contains("sign in") ||
                    lower.contains("empty media response") || lower.contains("401") ->
                    "instagram-login-wall"
                lower.contains("no video formats") || lower.contains("there is no video") ||
                    lower.contains("photo") || lower.contains("carousel") ->
                    "instagram-photo-or-carousel"
                lower.contains("403") -> "instagram-http-403"
                lower.contains("404") || lower.contains("not found") -> "instagram-not-found"
                else -> "instagram-extract-failed"
            }
            Log.w(RESOLVER_TAG, "Instagram resolution failed ($classification) for $pageUrl: $raw")
            throw IOException("$classification: $raw", error)
        }
    }

    /** Resolves TikTok directly through TikWM without invoking yt-dlp. */
    private suspend fun resolveTikTokViaTikwm(pageUrl: String): ResolvedStream {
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
        val publishedAt = com.example.feeder.discovery.TimeWindowPolicy.epochSecondsToMs(
            data.opt("create_time"),
        ).takeIf { it > 0L } ?: 0L
        val isAiGenerated = data.optBoolean("is_aigc", false) ||
            data.optBoolean("aigc", false) ||
            data.optBoolean("isAiGenerated", false) ||
            data.optBoolean("ai_generated", false)

        return createResolvedStream(
            pageUrl = pageUrl,
            streamUrl = streamUrl,
            title = title,
            creator = author.ifBlank { "TikTok" },
            durationSec = duration,
            // TikWM returns direct CDN URLs that must not carry TikTok's
            // rejected User-Agent/Cookie/Referer headers.
            httpHeaders = emptyMap(),
            viewCount = data.optLong("play_count", 0L),
            likeCount = data.optLong("digg_count", 0L),
            categories = listOfNotNull(
                data.optJSONObject("music_info")
                    ?.optNonEmptyString("title")
                    ?.takeIf { it.isNotBlank() },
            ),
            region = data.optNonEmptyString("region"),
            creatorSubscribers = data.optJSONObject("author")
                ?.optLong("follower_count", 0L) ?: 0L,
            publishedAt = publishedAt,
            isAiGenerated = isAiGenerated,
        )
    }

    /**
     * TikTok: TikWM first, then the video page's own signed playAddr, both
     * preflight-validated. yt-dlp is deliberately not used: its TikTok
     * extractor needs browser impersonation that is unavailable on Android.
     */
    private suspend fun resolveTikTok(pageUrl: String): ResolvedStream {
        if (forcedTikTokPage()) {
            Log.i(RESOLVER_TAG, "TikTok page tier forced for $pageUrl")
            return resolveTikTokVideoPage(pageUrl)
        }
        try {
            return resolveTikTokViaTikwm(pageUrl)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fastError: Exception) {
            Log.w(RESOLVER_TAG, "TikWM failed for $pageUrl; trying the video page", fastError)
        }
        return resolveTikTokVideoPage(pageUrl)
    }

    /**
     * The video page's own itemStruct.playAddr, preflight-validated and
     * armored: cookies are primed first, and one retry with a different
     * browser identity covers a stale page or an expired signed URL (the
     * URL is short-lived by design, so a retry re-reads a fresh one).
     */
    private suspend fun resolveTikTokVideoPage(pageUrl: String): ResolvedStream {
        TikTokCookiePrimer.primeIfNeeded()
        var lastError: Exception? = null
        for (attempt in 0 until 2) {
            try {
                val (html, headers) = fetchTikTokPageWithCookies(
                    pageUrl,
                    userAgent = if (attempt == 0) DEFAULT_HTTP_UA else TIKTOK_DESKTOP_USER_AGENT,
                )
                val parsed = TikTokPagePolicy.parseVideoPage(html)
                    ?: throw IOException("TikTok page exposes no playable video for $pageUrl")
                return createResolvedStream(
                    pageUrl = pageUrl,
                    streamUrl = parsed.playUrl,
                    title = parsed.title.ifBlank { "(untitled)" },
                    creator = parsed.creator.ifBlank { "TikTok" },
                    durationSec = parsed.durationSec,
                    httpHeaders = headers,
                    viewCount = parsed.viewCount,
                    likeCount = parsed.likeCount,
                    description = parsed.description,
                    language = parsed.language,
                    region = parsed.region,
                    publishedAt = parsed.publishedAt,
                    isAiGenerated = parsed.isAiGenerated,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                Log.w(
                    RESOLVER_TAG,
                    "TikTok page attempt ${attempt + 1} failed for $pageUrl: ${error.message}",
                )
            }
        }
        throw lastError ?: IOException("TikTok page resolution failed for $pageUrl")
    }

    /**
     * Fetches a TikTok video page and keeps the cookies its CDN requires.
     * Measured Dec 2026: the signed playAddr answers 403 without them and
     * 206 video/mp4 with the page's cookies plus a tiktok.com Referer (the
     * User-Agent does not matter for playback).
     */
    private fun fetchTikTokPageWithCookies(
        pageUrl: String,
        userAgent: String,
    ): Pair<String, Map<String, String>> {
        val conn = openConnection(
            url = pageUrl,
            accept = "text/html",
            connectTimeoutMs = 15_000,
            readTimeoutMs = 20_000,
            headers = mapOf("User-Agent" to userAgent),
        )
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $pageUrl")
            val body = conn.inputStream.use { stream -> stream.bufferedReader().use { readBoundedText(it) } }
            val cookies = conn.headerFields
                ?.filterKeys { it?.equals("Set-Cookie", ignoreCase = true) == true }
                ?.values
                ?.flatten()
                .orEmpty()
                .map { it.substringBefore(';').trim() }
                .filter { it.contains('=') && it.none { c -> c == '\r' || c == '\n' } }
                .distinct()
                .joinToString("; ")
                .take(MAX_COOKIE_CHARS)
            val headers = buildMap {
                put("User-Agent", userAgent)
                put("Referer", "https://www.tiktok.com/")
                if (cookies.isNotBlank()) put("Cookie", cookies)
            }
            return body to headers
        } finally {
            conn.disconnect()
        }
    }

    /** Debug-only test switch; a release build always returns false. */
    private fun forcedTikTokPage(): Boolean {
        val context = appContext ?: return false
        return FeedDebug.forceTikTokPage(context)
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
            connection.inputStream.use { stream -> stream.bufferedReader().use { readBoundedText(it) } }
        } finally {
            connection.disconnect()
        }
    }

    // ------------------------------------------------------------------
    // YouTube fast path — direct InnerTube/player resolve + yt-dlp fallback
    // ------------------------------------------------------------------

    /**
     * Resolves YouTube through the keyless iOS InnerTube player first. That
     * endpoint returns direct H.264/AAC URLs without the player-JS challenge
     * which made the Android-VR/yt-dlp chain exceed the 12 s resolver budget.
     * The response remains bounded by DiscoveryHttp's 2 MB cap and both
     * adaptive legs are preflighted before the card enters the visible feed.
     */
    private suspend fun resolveYouTube(
        pageUrl: String,
        videoId: String,
        priority: ResolvePriority = ResolvePriority.NEXT,
    ): ResolvedStream {
        val startedAt = SystemClock.elapsedRealtime()
        val payload = JSONObject().apply {
            put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "IOS")
                        .put("clientVersion", YoutubePlayerPolicy.IOS_CLIENT_VERSION)
                        .put("hl", "en")
                        .put("gl", "US"),
                ),
            )
            put("videoId", videoId)
        }.toString()
        val headers = mapOf(
            "User-Agent" to YoutubePlayerPolicy.IOS_USER_AGENT,
            "Accept" to "*/*",
        )
        var directError: Exception? = null
        // Bug 3: interactive cards cap 403/preflight retries so the initial
        // card swap never waits on 10 sequential truncated-URL retries.
        val maxAttempts = ResolverLanePolicy.maxPlayerUrlAttempts(priority)
        for (attempt in 1..maxAttempts) {
            try {
                val body = httpPostJson(
                    url = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                    jsonBody = payload,
                    connectTimeoutMs = 3_500,
                    readTimeoutMs = 6_000,
                    userAgent = YoutubePlayerPolicy.IOS_USER_AGENT,
                )
                val parsed = YoutubePlayerPolicy.parse(body)
                val resolved = createResolvedStream(
                    pageUrl = pageUrl,
                    streamUrl = parsed.videoUrl,
                    audioStreamUrl = parsed.audioUrl,
                    title = parsed.title,
                    creator = parsed.creator,
                    durationSec = parsed.durationSec,
                    httpHeaders = headers,
                    viewCount = parsed.viewCount,
                    description = parsed.description,
                    language = parsed.language,
                    publishedAt = com.example.feeder.discovery.TimeWindowPolicy.parseIso8601Ms(
                        parsed.publishedAtIso,
                    ) ?: 0L,
                )
                Log.i(
                    RESOLVER_TAG,
                    "YouTube InnerTube resolved $videoId in " +
                        "${SystemClock.elapsedRealtime() - startedAt} ms " +
                        "(adaptive=${parsed.audioUrl != null}, attempt=$attempt)",
                )
                return resolved
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                directError = error
                if (!isRetryablePlayerUrlError(error)) break
                Log.w(
                    RESOLVER_TAG,
                    "YouTube InnerTube attempt $attempt/$maxAttempts " +
                        "returned a truncated media URL for $videoId: " +
                        error.message.orEmpty().take(160),
                )
            }
        }

        Log.w(
            RESOLVER_TAG,
            "YouTube InnerTube failed for $pageUrl; trying yt-dlp: ${directError?.message}",
        )
        awaitInitialization().getOrThrow()
        return resolveViaYoutubeDL(pageUrl, priority)
    }

    /**
     * Some player responses carry CDN URLs whose signed range is capped to the
     * first minute; retrying the player endpoint yields a full-file URL.
     */
    private fun isRetryablePlayerUrlError(error: Exception): Boolean =
        error.message.orEmpty().contains("preflight failed")

    // ------------------------------------------------------------------
    // X path — FxTwitter metadata + progressive MP4, yt-dlp fallback
    // ------------------------------------------------------------------

    /** Resolves an X/Twitter status via FxTwitter, vxTwitter, then yt-dlp inside a bounded budget. */
    private suspend fun resolveXPost(
        pageUrl: String,
        statusId: String,
        priority: ResolvePriority = ResolvePriority.NEXT,
    ): ResolvedStream {
        val startedAt = SystemClock.elapsedRealtime()
        val totalBudgetMs = ResolverLanePolicy.timeoutFor(priority)
        val deadlineAt = startedAt + totalBudgetMs
        try {
            return withLane(fastLane, ResolverLane.FAST, priority) {
                resolveXStatusWithFallback(statusId, pageUrl, deadlineAt)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (xError: Exception) {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val remaining = (totalBudgetMs - elapsed).coerceAtLeast(0L)
            val status = HTTP_STATUS_IN_MESSAGE
                .find(xError.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            val definitiveMissing = status == 401 || status == 403 || status == 404 || status == 410
            if (definitiveMissing || !XResolverPolicy.shouldFallbackToYtDlp(remaining)) {
                Log.w(
                    RESOLVER_TAG,
                    "X yt-dlp fallback skipped for $pageUrl " +
                        "(remaining=${remaining}ms, definitiveMissing=$definitiveMissing)",
                )
                throw xError
            }
            Log.w(
                RESOLVER_TAG,
                "FxTwitter/vxTwitter resolution failed for $pageUrl, falling back to yt-dlp " +
                    "(remaining=${remaining}ms)",
                xError,
            )
            awaitInitialization().getOrThrow()
            // Separate lane: the fast HTTP permit is already released here.
            return resolveViaYoutubeDL(pageUrl, priority)
        }
    }

    private suspend fun resolveXStatusWithFallback(
        statusId: String,
        pageUrl: String,
        deadlineAtMs: Long,
    ): ResolvedStream {
        val fxError = try {
            return resolveXStatus(statusId, pageUrl, deadlineAtMs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error
        }
        val status = HTTP_STATUS_IN_MESSAGE
            .find(fxError.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        val definitiveNoMedia = status == 401 || status == 403 || status == 404 || status == 410 ||
            fxError.message?.contains("has no video", ignoreCase = true) == true ||
            fxError.message?.contains("no progressive MP4", ignoreCase = true) == true
        val remaining = (deadlineAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        if (!definitiveNoMedia && XResolverPolicy.shouldTryVxFallback(remaining)) {
            try {
                return resolveXStatusViaVx(statusId, pageUrl, deadlineAtMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vxError: Exception) {
                Log.w(
                    RESOLVER_TAG,
                    "vxTwitter fallback failed for $pageUrl (${vxError.message})",
                )
            }
        }
        throw fxError
    }

    private suspend fun resolveXStatus(
        statusId: String,
        pageUrl: String,
        deadlineAtMs: Long,
    ): ResolvedStream {
        val now = SystemClock.elapsedRealtime()
        val remaining = (deadlineAtMs - now).coerceIn(0L, 8_000L)
        if (remaining <= 0L) throw IOException("X resolve budget exhausted for $pageUrl")
        val body = httpGetString(
            "https://api.fxtwitter.com/2/status/$statusId",
            accept = "application/json",
            connectTimeoutMs = minOf(4_000, remaining.toInt().coerceAtLeast(100)),
            readTimeoutMs = minOf(6_000, remaining.toInt().coerceAtLeast(100)),
            userAgent = FEEDER_HTTP_USER_AGENT,
        )
        val root = try {
            JSONObject(body)
        } catch (error: Exception) {
            throw IOException("FxTwitter returned invalid JSON", error)
        }
        val code = root.optInt("code", 200)
        if (code != 200) {
            throw IOException("FxTwitter API failed (code $code)")
        }
        val tweet = root.optJSONObject("status")
            ?: root.optJSONObject("tweet")
            ?: throw IOException("FxTwitter response has no status")
        val videos = tweet.optJSONObject("media")?.optJSONArray("videos")
        val video = videos?.optJSONObject(0)
            ?: throw IOException("X status $statusId has no video")
        val streamUrl = selectXVideoStream(video)
        if (streamUrl.isBlank()) {
            throw IOException("X status $statusId has no progressive MP4 variant")
        }
        val author = tweet.optJSONObject("author")
        val creator = author?.optNonEmptyString("name").orEmpty().ifBlank {
            author?.optNonEmptyString("screen_name")?.let { "@$it" }.orEmpty()
        }.ifBlank { "X" }
        val title = tweet.optNonEmptyString("text")
            .replace(TCO_URL_REGEX, "")
            .trim()
            .ifBlank { "(untitled)" }
        val duration = video.optDouble("duration", 0.0).toInt()
        val likeCount = tweet.optLong("likes", 0L)
            .takeIf { it > 0 }
            ?: tweet.optLong("like_count", 0L)
        val viewCount = tweet.optLong("views", 0L)
            .takeIf { it > 0 }
            ?: tweet.optLong("view_count", 0L)
        val publishedAt = listOf(
            com.example.feeder.discovery.TimeWindowPolicy.epochSecondsToMs(
                tweet.opt("created_timestamp"),
            ),
            com.example.feeder.discovery.TimeWindowPolicy.parseIso8601Ms(
                tweet.optNonEmptyString("created_at"),
            ) ?: 0L,
        ).firstOrNull { it > 0L } ?: 0L

        return createResolvedStream(
            pageUrl = pageUrl,
            streamUrl = streamUrl,
            title = title,
            creator = creator,
            durationSec = duration,
            httpHeaders = X_MEDIA_HEADERS,
            viewCount = viewCount,
            likeCount = likeCount,
            // The tweet text is already the title; no separate description exists.
            description = "",
            language = tweet.optNonEmptyString("lang"),
            creatorSubscribers = author?.optLong("followers", 0L) ?: 0L,
            publishedAt = publishedAt,
        )
    }

    /**
     * Lightweight vxTwitter fallback (live-probed HTTP 200 JSON). vxTwitter
     * omits view/follower counts: leave them at the unknown sentinel (0) rather
     * than fabricating zeros.
     */
    private suspend fun resolveXStatusViaVx(
        statusId: String,
        pageUrl: String,
        deadlineAtMs: Long,
    ): ResolvedStream {
        val now = SystemClock.elapsedRealtime()
        val remaining = (deadlineAtMs - now).coerceIn(0L, 5_000L)
        if (remaining <= 0L) throw IOException("X vxTwitter budget exhausted for $pageUrl")
        val body = httpGetString(
            XDiscoveryPolicy.vxTwitterStatusUrl(statusId),
            accept = "application/json",
            connectTimeoutMs = minOf(2_000, remaining.toInt().coerceAtLeast(100)),
            readTimeoutMs = minOf(3_500, remaining.toInt().coerceAtLeast(100)),
            userAgent = FEEDER_HTTP_USER_AGENT,
        )
        val root = try {
            JSONObject(body)
        } catch (error: Exception) {
            throw IOException("vxTwitter returned invalid JSON", error)
        }
        val extended = root.optJSONArray("media_extended")
        var streamUrl = ""
        var durationSec = 0
        if (extended != null) {
            for (i in 0 until extended.length()) {
                val media = extended.optJSONObject(i) ?: continue
                val url = media.optNonEmptyString("url")
                val type = media.optNonEmptyString("type").lowercase()
                if (url.isBlank()) continue
                if (type == "video" || type == "gif" || url.contains(".mp4", true)) {
                    streamUrl = url
                    durationSec = (media.optLong("duration_millis", 0L) / 1000L).toInt()
                    break
                }
            }
        }
        if (streamUrl.isBlank()) {
            val urls = root.optJSONArray("mediaURLs")
            if (urls != null) {
                for (i in 0 until urls.length()) {
                    val url = urls.optString(i).trim()
                    if (url.startsWith("http") && (
                            url.contains(".mp4", true) || url.contains(".m3u8", true)
                            )
                    ) {
                        streamUrl = url
                        break
                    }
                }
            }
        }
        if (streamUrl.isBlank()) throw IOException("vxTwitter status $statusId has no video")
        val title = root.optNonEmptyString("text")
            .replace(TCO_URL_REGEX, "")
            .trim()
            .ifBlank { "(untitled)" }
        val displayName = root.optNonEmptyString("user_name")
        val screenName = root.optNonEmptyString("user_screen_name")
        val creator = displayName.ifBlank {
            screenName.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty()
        }.ifBlank { "X" }
        val publishedAt = com.example.feeder.discovery.TimeWindowPolicy.epochSecondsToMs(
            root.opt("date_epoch"),
        ).takeIf { it > 0L } ?: 0L
        return createResolvedStream(
            pageUrl = pageUrl,
            streamUrl = streamUrl,
            title = title,
            creator = creator,
            durationSec = durationSec,
            httpHeaders = X_MEDIA_HEADERS,
            // vxTwitter has no views/followers: preserve unknown (0), never fake zeros.
            viewCount = 0L,
            likeCount = root.optLong("likes", 0L).coerceAtLeast(0L),
            description = "",
            language = root.optNonEmptyString("lang"),
            creatorSubscribers = 0L,
            publishedAt = publishedAt,
        )
    }

    /**
     * Picks the best progressive H.264 MP4 capped at 1920 px so X clips decode
     * smoothly while scrolling instead of forcing a 4K/HLS stream.
     *
     * Supports both FxTwitter API v1 (`media.videos[].variants[]` with
     * `content_type`) and API v2 (`media.videos[].formats[]` container/codec +
     * top-level `url`).
     */
    private fun selectXVideoStream(video: JSONObject): String {
        val candidates = ArrayList<Pair<String, Long>>()
        val variants = video.optJSONArray("variants")
        if (variants != null) {
            for (index in 0 until variants.length()) {
                val variant = variants.optJSONObject(index) ?: continue
                val url = variant.optNonEmptyString("url")
                if (url.isBlank()) continue
                if (!variant.optNonEmptyString("content_type").equals("video/mp4", ignoreCase = true)) {
                    continue
                }
                candidates += url to variant.optLong("bitrate", 0L)
            }
        }
        val formats = video.optJSONArray("formats")
        if (formats != null) {
            for (index in 0 until formats.length()) {
                val fmt = formats.optJSONObject(index) ?: continue
                val url = fmt.optNonEmptyString("url")
                if (url.isBlank()) continue
                val container = fmt.optNonEmptyString("container").lowercase()
                if (container != "mp4" && !url.contains(".mp4", ignoreCase = true)) continue
                val codec = fmt.optNonEmptyString("codec").lowercase()
                if (codec.isNotEmpty() && !codec.contains("h264") && !codec.contains("avc")) continue
                candidates += url to fmt.optLong("bitrate", 0L)
            }
        }
        if (candidates.isEmpty()) {
            val direct = video.optNonEmptyString("url")
            val type = video.optNonEmptyString("format").ifBlank {
                video.optNonEmptyString("content_type")
            }
            if (direct.isNotBlank() &&
                (type.equals("video/mp4", ignoreCase = true) || direct.contains(".mp4", ignoreCase = true))
            ) {
                candidates += direct to video.optLong("bitrate", 0L)
            }
        }
        if (candidates.isEmpty()) return ""

        var bestUrl = ""
        var bestArea = -1L
        var bestBitrate = -1L
        var smallestUrl = ""
        var smallestArea = Long.MAX_VALUE
        var smallestBitrate = Long.MAX_VALUE
        for ((url, bitrate) in candidates) {
            val resolution = X_RESOLUTION_REGEX.find(url)
            val width = resolution?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: video.optInt("width", 0).takeIf { it > 0 }
                ?: continue
            val height = resolution?.groupValues?.getOrNull(2)?.toIntOrNull()
                ?: video.optInt("height", 0).takeIf { it > 0 }
                ?: continue
            if (width <= 0 || height <= 0) continue
            val area = width.toLong() * height.toLong()
            if (area < smallestArea || (area == smallestArea && bitrate < smallestBitrate)) {
                smallestUrl = url
                smallestArea = area
                smallestBitrate = bitrate
            }
            if (width > X_MAX_VIDEO_DIMENSION || height > X_MAX_VIDEO_DIMENSION) continue
            if (area > bestArea || (area == bestArea && bitrate > bestBitrate)) {
                bestUrl = url
                bestArea = area
                bestBitrate = bitrate
            }
        }
        return bestUrl.ifBlank { smallestUrl }.ifBlank {
            // tweet_video GIFs may omit width/height; any MP4 candidate is better
            // than rejecting a valid video tweet.
            candidates.firstOrNull()?.first.orEmpty()
        }
    }

    private suspend fun extractWithYoutubeDL(
        pageUrl: String,
        formatSelector: String,
        netscapeCookieContent: String? = null,
    ): ResolvedStream {
        awaitInitialization().getOrThrow()
        val cacheDir = ytdlpCacheDir
        val cookieFile: File? = netscapeCookieContent?.takeIf { it.isNotBlank() }?.let { content ->
            runCatching {
                val dir = File(requireNotNull(appContext).cacheDir, "ytdlp-cookies").apply { mkdirs() }
                val file = File.createTempFile("ig-", ".txt", dir)
                file.setReadable(false, false)
                file.setWritable(false, false)
                file.setReadable(true, true)
                file.setWritable(true, true)
                file.writeBytes(content.toByteArray(Charsets.UTF_8))
                file
            }.onFailure {
                Log.w(RESOLVER_TAG, "Instagram cookie file create failed: ${it.javaClass.simpleName}")
            }.getOrNull()
        }
        val request = YoutubeDLRequest(pageUrl).apply {
            // Never resolve whole playlists/profiles, only the single item.
            addOption("--no-playlist")
            addOption("--ignore-config")
            addOption("--no-warnings")
            addOption("--dump-json")
            // Bound network stalls so a flaky CDN cannot hold a swipe hostage.
            addOption("--socket-timeout", "10")
            addOption("--retries", "1")
            addOption("--extractor-retries", "1")
            // Passing an explicit cache dir prevents youtubedl-android from
            // forcing --no-cache-dir, so YouTube player JS and signatures are
            // cached and subsequent extractions skip the expensive work.
            if (!cacheDir.isNullOrBlank()) {
                addOption("--cache-dir", cacheDir)
            }
            // Private per-invocation Netscape cookie file for opt-in IG session.
            if (cookieFile != null) {
                addOption("--cookies", cookieFile.absolutePath)
            }
            // yt-dlp 2026.12.12: tv_samsung is the live-verified client that
            // returns playable progressive MP4 URLs; it solves its JS challenge
            // through the bundled QuickJS runtime (added by youtubedl-android)
            // and bundled EJS solver. The retired iOS client returned no video
            // formats on live device tests.
            if (isYouTubePageUrl(pageUrl)) {
                addOption("--extractor-args", "youtube:player_client=tv_samsung")
            }
            addOption("-f", formatSelector)
        }

        activeExtractions.incrementAndGet()
        val startedAt = SystemClock.elapsedRealtime()
        val requestId = "feeder-${submitCounter.incrementAndGet()}-$startedAt"
        try {
            // Cancellable blocking call: we are on Dispatchers.IO, the yt-dlp
            // lane caps concurrency at 2, and cancellation kills the child
            // process tree via destroyProcessById(requestId).
            val response = executeYoutubeDlCancellable(request, requestId, pageUrl)
            val rawOut = response.out.trim()
            val jsonLine = rawOut.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("{") }
                ?: throw IOException("Extractor returned no JSON for $pageUrl")
            val json = JSONObject(jsonLine)
            val direct = json.optNonEmptyString("url")
            val manifest = json.optNonEmptyString("manifest_url")
            val streamUrl = when {
                direct.isNotBlank() -> direct
                manifest.isNotBlank() -> manifest // HLS/DASH manifest
                else -> throw IOException("Extractor returned no stream URL for $pageUrl")
            }
            val extractedHeaders = LinkedHashMap<String, String>()
            json.optJSONObject("http_headers")?.let { hdr ->
                val keys = hdr.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = hdr.optNonEmptyString(k)
                    if (v.isNotBlank()) extractedHeaders[k] = v
                }
            }
            val youtubePage = isYouTubePageUrl(pageUrl)
            val ytdlpMetadata = if (youtubePage) {
                YoutubeDlMetadataParser.parse(jsonLine)
            } else {
                null
            }
            val detectedAudioLang = ytdlpMetadata?.language
                ?.ifBlank { null }
                ?: extractYoutubeDlLanguage(json)
            val creatorSubscribers = ytdlpMetadata?.creatorSubscribers
                ?: json.optLong("channel_follower_count", 0L)
            val baseResolveMs = SystemClock.elapsedRealtime() - startedAt
            val transcriptSnippet = if (youtubePage && !ytdlpMetadata?.captionUrl.isNullOrBlank()) {
                val captionStartedAt = SystemClock.elapsedRealtime()
                val snippet = withTimeoutOrNull(CAPTION_FETCH_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        CaptionSnippetPolicy.fetch(
                            url = ytdlpMetadata!!.captionUrl,
                            timeoutMs = CAPTION_FETCH_TIMEOUT_MS.toInt(),
                        )
                    }
                }.orEmpty()
                val captionMs = SystemClock.elapsedRealtime() - captionStartedAt
                Log.i(
                    RESOLVER_TAG,
                    "yt-dlp captions $pageUrl source=${ytdlpMetadata!!.captionSource.ifBlank { "-" }} " +
                        "lang=${ytdlpMetadata.captionLanguage.ifBlank { "und" }} " +
                        "chars=${snippet.length} captionMs=$captionMs baseResolveMs=$baseResolveMs",
                )
                snippet
            } else {
                ""
            }
            val publishedAt = listOf(
                com.example.feeder.discovery.TimeWindowPolicy.epochSecondsToMs(
                    json.opt("timestamp"),
                ),
                com.example.feeder.discovery.TimeWindowPolicy.parseIso8601Ms(
                    json.optNonEmptyString("upload_date"),
                ) ?: 0L,
                com.example.feeder.discovery.TimeWindowPolicy.parseIso8601Ms(
                    json.optNonEmptyString("release_date"),
                ) ?: 0L,
            ).firstOrNull { it > 0L } ?: 0L
            Log.i(
                RESOLVER_TAG,
                "yt-dlp resolved $pageUrl in ${SystemClock.elapsedRealtime() - startedAt} ms " +
                    "(lang=${detectedAudioLang.ifBlank { "und" }}, pid=$requestId, " +
                    "subs=$creatorSubscribers, chapters=${ytdlpMetadata?.chapters?.size ?: 0}, " +
                    "transcriptChars=${transcriptSnippet.length}, baseMs=$baseResolveMs)",
            )
            return createResolvedStream(
                pageUrl = json.optNonEmptyString("webpage_url").ifBlank { pageUrl },
                streamUrl = streamUrl,
                title = json.optNonEmptyString("title")
                    .ifBlank { json.optNonEmptyString("fulltitle") }
                    .ifBlank { "(untitled)" },
                creator = json.optNonEmptyString("uploader")
                    .ifBlank { json.optNonEmptyString("uploader_id") }
                    .ifBlank { "Unknown creator" },
                durationSec = json.optDouble("duration", 0.0).toInt().coerceAtLeast(0),
                // Forward yt-dlp's headers so User-Agent/Referer/Cookie survive and
                // CDNs (X, Instagram) accept ExoPlayer's requests.
                httpHeaders = extractedHeaders,
                viewCount = json.optLong("view_count", 0L),
                likeCount = json.optLong("like_count", 0L),
                description = json.optNonEmptyString("description"),
                tags = json.optJSONArray("tags").optStringList(),
                categories = json.optJSONArray("categories").optStringList(),
                chapters = ytdlpMetadata?.chapters.orEmpty(),
                transcriptSnippet = transcriptSnippet,
                language = detectedAudioLang,
                creatorSubscribers = creatorSubscribers,
                publishedAt = publishedAt,
            ).copy(subprocessId = requestId)
        } finally {
            activeExtractions.decrementAndGet()
            runCatching { cookieFile?.delete() }
        }
    }

    /**
     * Runs the blocking YoutubeDL.execute on a dedicated daemon thread while
     * wiring coroutine cancellation to destroyProcessById(requestId). The
     * killer also retries briefly for the race where cancellation happens
     * before youtubedl-android inserts the process into its id->Process map.
     */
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
        }, "feeder-ytdlp-$requestId").apply { isDaemon = true }
        continuation.invokeOnCancellation {
            Log.w(
                RESOLVER_TAG,
                "yt-dlp CANCELLED pid=$requestId url=$pageUrl; destroying subprocess",
            )
            // Do NOT interrupt the worker first: that races youtubedl-android's
            // InterruptedException handler (plain process.destroy). Calling
            // destroyProcessById kills the process tree and removes its id
            // entry, so execute() cleanly throws CanceledException.
            val killer = Thread({
                val deadline = System.currentTimeMillis() + 4_000L
                while (System.currentTimeMillis() < deadline) {
                    val destroyed = runCatching {
                        YoutubeDL.getInstance().destroyProcessById(requestId)
                    }.getOrDefault(false)
                    if (destroyed) {
                        Log.i(
                            RESOLVER_TAG,
                            "yt-dlp destroyProcessById($requestId)=true url=$pageUrl",
                        )
                        return@Thread
                    }
                    if (!worker.isAlive) {
                        Log.i(
                            RESOLVER_TAG,
                            "yt-dlp worker already exited pid=$requestId url=$pageUrl",
                        )
                        return@Thread
                    }
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
                Log.w(RESOLVER_TAG, "yt-dlp destroyProcessById($requestId) gave up url=$pageUrl")
            }, "feeder-ytdlp-kill-$requestId").apply { isDaemon = true }
            killer.start()
        }
        worker.start()
    }

    /**
     * Extracts real spoken/original caption language from yt-dlp's raw JSON:
     *  1. top-level `language` (YouTube's `defaultAudioLanguage`)
     *  2. audio track `language` in `requested_formats` / `formats`
     *  3. original (non-`tlang=` auto-translated) track in `automatic_captions`
     *     (preferring `*-orig` keys that YouTube marks as the spoken track)
     */
    private fun extractYoutubeDlLanguage(json: JSONObject): String {
        val top = com.example.feeder.language.LanguagePolicy.normalizeCode(
            json.optNonEmptyString("language"),
        )
        if (top.isNotEmpty()) return top

        for (arrayKey in listOf("requested_formats", "formats")) {
            val arr = json.optJSONArray(arrayKey) ?: continue
            for (i in 0 until arr.length()) {
                val fmt = arr.optJSONObject(i) ?: continue
                val acodec = fmt.optNonEmptyString("acodec")
                if (acodec == "none") continue
                val lang = com.example.feeder.language.LanguagePolicy.normalizeCode(
                    fmt.optNonEmptyString("language"),
                )
                if (lang.isNotEmpty()) return lang
            }
        }

        // YouTube puts ALL auto-translated languages in `automatic_captions`,
        // but marks the original spoken ASR track with `-orig` (e.g. `cs-orig`,
        // `en-orig`) or omits `tlang=` from its track URLs.
        val autoCaps = json.optJSONObject("automatic_captions")
        if (autoCaps != null) {
            val keys = autoCaps.keys()
            var fallbackNonTranslated = ""
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.endsWith("-orig", ignoreCase = true)) {
                    val code = com.example.feeder.language.LanguagePolicy.normalizeCode(
                        key.removeSuffix("-orig"),
                    )
                    if (code.isNotEmpty()) return code
                }
                if (fallbackNonTranslated.isEmpty()) {
                    val tracks = autoCaps.optJSONArray(key)
                    val firstUrl = tracks?.optJSONObject(0)?.optNonEmptyString("url").orEmpty()
                    if (firstUrl.isNotBlank() && !firstUrl.contains("tlang=", ignoreCase = true)) {
                        val code = com.example.feeder.language.LanguagePolicy.normalizeCode(key)
                        if (code.isNotEmpty()) fallbackNonTranslated = code
                    }
                }
            }
            if (fallbackNonTranslated.isNotEmpty()) return fallbackNonTranslated
        }
        return ""
    }

    // ------------------------------------------------------------------
    // Reddit path — rich Shreddit metadata + official embed / rxddit
    // ------------------------------------------------------------------

    /**
     * Resolve a Reddit post without reddit.com's authenticated JSON endpoint:
     * Shreddit mediaUrl when present, then the official keyless embed post
     * page, then rxddit Open Graph.
     */
    private suspend fun resolveRedditPost(
        postId: String,
        subreddit: String = "",
        feedItem: FeedItem? = null,
    ): ResolvedStream {
        val rich = feedItem?.takeIf {
            it.source.equals("REDDIT", ignoreCase = true) && it.pageUrl.contains(postId)
        } ?: feedItem?.takeIf { it.source.equals("REDDIT", ignoreCase = true) }
        if (rich != null && rich.mediaUrl.isNotBlank()) {
            // External video link posts (e.g. r/videos -> YouTube/youtu.be)
            // carry the external page URL in mediaUrl; resolve it through the
            // dedicated keyless external resolver instead of treating it as a
            // direct media stream.
            val externalMedia = rich.mediaUrl.trim()
            if (isExternalVideoPageUrl(externalMedia)) {
                throw RedditExternalVideoException(externalMedia)
            }
            try {
                return createResolvedStream(
                    pageUrl = rich.pageUrl,
                    streamUrl = rich.mediaUrl,
                    title = rich.title.ifBlank { "(untitled)" },
                    creator = rich.creator.ifBlank { "u/?" },
                    durationSec = rich.durationSec,
                    httpHeaders = REDDIT_MEDIA_HEADERS,
                    viewCount = rich.viewCount,
                    likeCount = rich.likeCount,
                    description = rich.description,
                    categories = rich.categories,
                    language = rich.videoLanguage,
                    publishedAt = rich.publishedAt,
                    isNsfw = rich.isNsfw,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Fall through to embed/rxddit resolution below.
            }
        }
        try {
            return mergeRichMetadata(resolveRedditEmbedPost(postId, subreddit, rich), rich)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (external: RedditExternalVideoException) {
            throw external
        } catch (embedError: Exception) {
            try {
                return mergeRichMetadata(resolveRxdditPost(postId), rich)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rxdditError: Exception) {
                rxdditError.addSuppressed(embedError)
                throw IOException(
                    "Unable to resolve Reddit post $postId via embed or rxddit",
                    rxdditError,
                )
            }
        }
    }

    private fun mergeRichMetadata(stream: ResolvedStream, item: FeedItem?): ResolvedStream {
        if (item == null) return stream
        val streamDescription = stream.description.trim()
        val description = when {
            item.description.isNotBlank() &&
                (streamDescription.isBlank() ||
                    streamDescription.equals("nsfw", ignoreCase = true)) ->
                item.description
            streamDescription.isNotEmpty() -> streamDescription
            else -> item.description
        }
        val categories = (stream.categories + item.categories)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("nsfw", ignoreCase = true) }
            .distinctBy { it.lowercase() }
        return stream.copy(
            title = item.title.takeIf { it.isNotBlank() && it != "(Reddit video)" } ?: stream.title,
            creator = item.creator.takeIf { it.isNotBlank() && it != "u/unknown" } ?: stream.creator,
            durationSec = stream.durationSec.takeIf { it > 0 } ?: item.durationSec,
            viewCount = item.viewCount.takeIf { it > 0 } ?: stream.viewCount,
            likeCount = item.likeCount.takeIf { it > 0 } ?: stream.likeCount,
            description = description,
            categories = categories,
            language = stream.language.ifBlank { item.videoLanguage },
            publishedAt = stream.publishedAt.takeIf { it > 0L } ?: item.publishedAt,
            isNsfw = stream.isNsfw || item.isNsfw,
        )
    }

    /** Official keyless embed page fallback for a Reddit video post. */
    private suspend fun resolveRedditEmbedPost(
        postId: String,
        subreddit: String,
        feedItem: FeedItem? = null,
    ): ResolvedStream {
        val url = if (subreddit.isNotBlank()) {
            "https://embed.reddit.com/r/$subreddit/comments/$postId/?embed=true"
        } else {
            "https://embed.reddit.com/comments/$postId/?embed=true"
        }
        val html = httpGetString(
            url = url,
            accept = "text/html",
            connectTimeoutMs = 4_000,
            readTimeoutMs = 6_000,
            userAgent = EMBED_UA,
        )
        val post = parseRedditEmbedPost(html)
            ?: throw IOException("Reddit embed post $postId exposes no player media")
        if (post.streamUrl.isBlank()) {
            if (post.externalUrl.isNotBlank()) {
                throw RedditExternalVideoException(post.externalUrl)
            }
            throw IOException("Reddit embed post $postId exposes no player media")
        }
        val ownerSub = post.subreddit.ifBlank { subreddit }
        val rich = feedItem?.takeIf { it.source.equals("REDDIT", ignoreCase = true) }
        val categories = rich?.categories?.takeIf { it.isNotEmpty() }
            ?: post.flair.trim().takeIf { it.isNotEmpty() }?.let { listOf(it.take(40)) }.orEmpty()
        val description = rich?.description?.takeIf { it.isNotBlank() }
            ?: post.selftext.ifBlank { if (post.nsfw) "nsfw" else "" }
        return createResolvedStream(
            pageUrl = if (ownerSub.isNotBlank()) {
                "https://www.reddit.com/r/$ownerSub/comments/$postId/"
            } else {
                "https://www.reddit.com/comments/$postId/"
            },
            streamUrl = post.streamUrl,
            title = rich?.title?.takeIf { it.isNotBlank() } ?: post.title,
            creator = rich?.creator?.takeIf { it.isNotBlank() && it != "u/unknown" } ?: "u/${post.author}",
            durationSec = post.durationSec.takeIf { it > 0 } ?: rich?.durationSec ?: 0,
            httpHeaders = REDDIT_MEDIA_HEADERS,
            viewCount = rich?.viewCount ?: 0L,
            likeCount = rich?.likeCount?.takeIf { it > 0 } ?: post.score,
            description = description,
            categories = categories,
            language = rich?.videoLanguage.orEmpty(),
            publishedAt = rich?.publishedAt ?: 0L,
            isNsfw = post.nsfw || (rich?.isNsfw == true),
        )
    }

    /** Parse the public rxddit mirror and read its og:video metadata. */
    private suspend fun resolveRxdditPost(postId: String): ResolvedStream {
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
        val description = findMetaContent(html, "property", "og:description")
            ?: findMetaContent(html, "name", "description")
            ?: ""

        return createResolvedStream(
            pageUrl = "https://www.reddit.com/comments/$postId",
            streamUrl = streamUrl,
            title = title,
            creator = "u/${author.removePrefix("u/")}",
            durationSec = 0,
            httpHeaders = REDDIT_MEDIA_HEADERS,
            description = description,
        )
    }

    /** v.redd.it/<id> serves HLS (with audio) and progressive mp4s directly. */
    private suspend fun resolveRedditVideo(videoId: String): ResolvedStream {
        val candidates = listOf(
            "HLSPlaylist.m3u8", // includes audio
            "DASH_1080.mp4", "DASH_720.mp4", "DASH_480.mp4",
            "DASH_360.mp4", "DASH_240.mp4",
        )
        var lastError: Exception? = null
        for (file in candidates) {
            val url = "https://v.redd.it/$videoId/$file"
            try {
                return createResolvedStream(
                    pageUrl = "https://v.redd.it/$videoId",
                    streamUrl = url,
                    title = "(Reddit video)",
                    creator = "v.redd.it",
                    durationSec = 0,
                    httpHeaders = REDDIT_MEDIA_HEADERS,
                )
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw IOException("v.redd.it/$videoId: no playable stream found", lastError)
    }

    // ------------------------------------------------------------------
    // HTTP and metadata helpers (called from the IO dispatcher only)
    // ------------------------------------------------------------------

    private suspend fun createResolvedStream(
        pageUrl: String,
        streamUrl: String,
        title: String,
        creator: String,
        durationSec: Int,
        httpHeaders: Map<String, String>,
        audioStreamUrl: String? = null,
        viewCount: Long = 0,
        likeCount: Long = 0,
        description: String = "",
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
        chapters: List<String> = emptyList(),
        transcriptSnippet: String = "",
        language: String = "",
        region: String = "",
        creatorSubscribers: Long = 0,
        publishedAt: Long = 0L,
        isAiGenerated: Boolean = false,
        isNsfw: Boolean = false,
    ): ResolvedStream {
        val safeStreamUrl = streamUrl.trim()
        if (!isSafeHttpUrl(safeStreamUrl)) {
            throw IOException("Extractor returned an invalid media URL for $pageUrl")
        }
        val safeAudioUrl = audioStreamUrl?.trim()?.takeIf { it.isNotEmpty() }?.also {
            if (!isSafeHttpUrl(it)) {
                throw IOException("Extractor returned an invalid audio URL for $pageUrl")
            }
        }
        val safeHeaders = sanitizeHttpHeaders(httpHeaders)
        // Preflight every resolved stream URL before it can reach ExoPlayer.
        // A dead/expired/HTML error URL throws here so the caller can fall
        // through to another mirror or quarantine the candidate silently.
        // YouTube's separate video/audio probes run in parallel so their
        // round-trips don't add serially to every resolution.
        if (safeAudioUrl == null) {
            probeStream(safeStreamUrl, safeHeaders, "video")
        } else {
            coroutineScope {
                val probes = listOf(
                    async { runCatching { probeStream(safeStreamUrl, safeHeaders, "video") } },
                    async { runCatching { probeStream(safeAudioUrl, safeHeaders, "audio") } },
                )
                probes.awaitAll().forEach { it.getOrThrow() }
            }
        }
        return ResolvedStream(
            pageUrl = pageUrl,
            streamUrl = safeStreamUrl,
            title = title,
            creator = creator,
            durationSec = durationSec.coerceAtLeast(0),
            viewCount = viewCount.coerceAtLeast(0),
            likeCount = likeCount.coerceAtLeast(0),
            publishedAt = publishedAt.coerceAtLeast(0L),
            isAiGenerated = isAiGenerated,
            isNsfw = isNsfw,
            description = VideoMetadata.cleanDescription(description),
            tags = tags.filter { it.isNotBlank() }.distinct().take(MAX_METADATA_LIST_ITEMS),
            categories = categories.filter { it.isNotBlank() }.distinct()
                .take(MAX_METADATA_LIST_ITEMS),
            chapters = chapters.map { it.trim() }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .take(8),
            transcriptSnippet = com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(transcriptSnippet).trim().take(500),
            language = language.trim().take(MAX_METADATA_LANGUAGE_CHARS),
            region = region.trim().uppercase().take(8),
            creatorSubscribers = creatorSubscribers.coerceAtLeast(0),
            httpHeaders = safeHeaders,
            audioStreamUrl = safeAudioUrl,
        )
    }

    /**
     * Lightweight HTTP preflight: GET with Range 0-0, follow redirects, verify
     * a 200/206 media response (not a 403/404/5xx or HTML error page).
     */
    private suspend fun probeStream(
        url: String,
        headers: Map<String, String>,
        label: String,
    ) {
        val conn = openConnection(
            url = url,
            accept = "*/*",
            connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS,
            readTimeoutMs = PROBE_READ_TIMEOUT_MS,
            headers = headers,
        )
        val probeRange = if (
            RangeRequestPolicy.requiresBoundedRange(conn.url.host, conn.url.query)
        ) {
            RangeRequestPolicy.fullFileProbeRange(conn.url.query) ?: "0-0"
        } else {
            "0-0"
        }
        conn.setRequestProperty("Range", "bytes=$probeRange")
        try {
            val (code, contentType) = suspendCancellableCoroutine<Pair<Int, String?>> { cont ->
                val worker = Thread({
                    try {
                        val responseCode = conn.responseCode
                        val responseType = conn.contentType
                        if (cont.isActive) cont.resume(responseCode to responseType)
                    } catch (error: Throwable) {
                        if (cont.isActive) cont.resumeWithException(error)
                    }
                }, "feeder-stream-probe").apply {
                    isDaemon = true
                    start()
                }
                cont.invokeOnCancellation {
                    try {
                        conn.disconnect()
                    } catch (_: Exception) {
                        // Best-effort probe cancellation.
                    }
                    worker.interrupt()
                }
            }
            if (!StreamValidation.isPlayableProbeResponse(code, contentType, url)) {
                throw IOException(
                    "$label preflight failed: HTTP $code (${contentType ?: "no content-type"}) " +
                        "for ${url.take(140)}",
                )
            }
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
                // Best-effort probe cleanup.
            }
        }
    }

    private fun isSafeHttpUrl(url: String): Boolean = StreamValidation.isSafeHttpUrl(url)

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

    /** Bounded string list from a JSON array (missing/null array -> empty). */
    private fun JSONArray?.optStringList(
        limit: Int = MAX_METADATA_LIST_ITEMS,
    ): List<String> {
        if (this == null) return emptyList()
        val result = ArrayList<String>(minOf(length(), limit))
        for (index in 0 until length()) {
            if (result.size >= limit) break
            val value = optString(index).trim()
            if (value.isNotEmpty()) result += value
        }
        return result
    }

    private fun httpGetString(url: String, accept: String): String =
        httpGetString(url, accept, connectTimeoutMs = 15_000, readTimeoutMs = 15_000)

    private fun httpGetString(
        url: String,
        accept: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        userAgent: String = DEFAULT_HTTP_UA,
    ): String {
        val conn = openConnection(url, accept, connectTimeoutMs, readTimeoutMs, userAgent = userAgent)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $url")
            return conn.inputStream.use { stream -> stream.bufferedReader().use { readBoundedText(it) } }
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(
        url: String,
        accept: String,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 15_000,
        headers: Map<String, String> = emptyMap(),
        userAgent: String = DEFAULT_HTTP_UA,
    ): HttpURLConnection {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
        }
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Accept", accept)
        // Per-call headers (Reddit media headers, yt-dlp headers, ...) must
        // only apply to the request they were resolved for — never globally.
        headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
        return conn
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
        var from = 0
        while (true) {
            val idx = tag.indexOf(attributeName, from, ignoreCase = true)
            if (idx < 0) return null
            val before = if (idx == 0) ' ' else tag[idx - 1]
            if (before.isLetterOrDigit() || before == '_' || before == '-') {
                from = idx + attributeName.length
                continue
            }
            var i = idx + attributeName.length
            while (i < tag.length && tag[i].isWhitespace()) i++
            if (i >= tag.length || tag[i] != '=') {
                from = idx + attributeName.length
                continue
            }
            i++
            while (i < tag.length && tag[i].isWhitespace()) i++
            if (i >= tag.length) return null
            val quote = tag[i]
            if (quote == '"' || quote == '\'') {
                val end = tag.indexOf(quote, i + 1)
                return if (end < 0) null else tag.substring(i + 1, end)
            }
            var end = i
            while (end < tag.length && !tag[end].isWhitespace() && tag[end] != '>') end++
            return tag.substring(i, end)
        }
    }

    private fun decodeHtmlEntities(value: String): String =
        Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString().trim()

    /** Classifies a URL as a Reddit post or a v.redd.it video. */
    private sealed interface RedditUrl {
        data class Post(val postId: String, val subreddit: String = "") : RedditUrl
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
                        val sub = if (idx >= 2 && segments.getOrNull(idx - 2).equals("r", ignoreCase = true)) {
                            segments[idx - 1]
                        } else {
                            ""
                        }
                        when {
                            idx >= 0 && idx + 1 < segments.size -> Post(segments[idx + 1], sub)
                            host == "redd.it" && segments.isNotEmpty() -> Post(segments[0])
                            else -> null
                        }
                    }
                    else -> null
                }
            }
        }
    }

    /** Classifies a URL as an X/Twitter status. */
    private sealed interface XUrl {
        data class Status(val statusId: String) : XUrl

        companion object {
            fun parse(url: String): XUrl? {
                val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
                val host = uri.host?.lowercase() ?: return null
                val isXHost = host == "x.com" || host.endsWith(".x.com") ||
                    host == "twitter.com" || host.endsWith(".twitter.com")
                if (!isXHost) return null
                val segments = uri.pathSegments
                val statusIndex = segments.indexOf("status")
                if (statusIndex < 0) return null
                val statusId = segments.getOrNull(statusIndex + 1) ?: return null
                if (statusId.isEmpty() || !statusId.all(Char::isDigit)) return null
                return Status(statusId)
            }
        }
    }

    /** Classifies a URL as a YouTube video and extracts its 11-char video ID. */
    private sealed interface YoutubeUrl {
        data class Video(val videoId: String) : YoutubeUrl

        companion object {
            private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

            fun parse(url: String): YoutubeUrl? {
                val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
                val host = uri.host?.lowercase() ?: return null
                val candidate = when {
                    host == "youtu.be" || host == "www.youtu.be" ->
                        uri.pathSegments.firstOrNull()
                    host == "youtube.com" || host.endsWith(".youtube.com") -> {
                        uri.getQueryParameter("v") ?: run {
                            val segments = uri.pathSegments
                            when {
                                segments.firstOrNull() == "shorts" ->
                                    segments.getOrNull(1)
                                segments.firstOrNull() == "embed" ->
                                    segments.getOrNull(1)
                                segments.firstOrNull() == "live" ->
                                    segments.getOrNull(1)
                                else -> null
                            }
                        }
                    }
                    else -> null
                }
                if (candidate.isNullOrBlank() || !VIDEO_ID_REGEX.matches(candidate)) return null
                return Video(candidate)
            }
        }
    }

    private const val RESOLVER_TAG = "StreamResolver"
    private const val DEFAULT_HTTP_UA =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 Feeder/0.1.0"
    private const val YTDLP_CACHE_DIR = "yt-dlp-cache"
    private const val CAPTION_FETCH_TIMEOUT_MS = 1_500L
    private const val EMBED_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val UPDATE_PREFS = "stream_resolver"
    private const val KEY_LAST_UPDATE_ATTEMPT = "ytdlp_last_update_attempt_ms"

    /** yt-dlp releases are checked at most once a week, never before a video. */
    /** Release bundled in app/src/main/res/raw/ytdlp (overrides the library's). */
    private const val BUNDLED_YTDLP_VERSION = "2026.12.12"
    private const val KEY_BUNDLED_YTDLP_ACK = "bundledYtdlpAcknowledged"
    private const val YOUTUBEDL_PREFS = "youtubedl-android"
    private const val UPDATE_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val UPDATE_GRACE_MS = 15_000L
    private const val UPDATE_MAX_WAIT_MS = 120_000L
    /**
     * Caps X videos at 1080p progressive H.264 MP4 so phones get crisp
     * playback without pulling 4K/HLS variants.
     */
    private const val X_MAX_VIDEO_DIMENSION = 1080

    /** Raw extractor metadata is bounded before it can reach storage. */
    private const val MAX_METADATA_LIST_ITEMS = 32
    private const val MAX_METADATA_LANGUAGE_CHARS = 16
    private const val PROBE_CONNECT_TIMEOUT_MS = 3_000
    private const val PROBE_READ_TIMEOUT_MS = 5_000
    private const val TIKTOK_DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Bound for the forwarded TikTok page cookies. */
    private const val MAX_COOKIE_CHARS = 4_096

    private fun isTikTokUrl(url: String): Boolean =
        url.contains("tiktok.com", ignoreCase = true)

    private fun isYouTubePageUrl(url: String): Boolean =
        url.contains("youtube.com/", ignoreCase = true) ||
            url.contains("youtu.be/", ignoreCase = true)

    private fun isInstagramUrl(url: String): Boolean =
        url.contains("instagram.com", ignoreCase = true)

    private val REDDIT_MEDIA_HEADERS = mapOf(
        "User-Agent" to "android:com.example.feeder:v0.1.0",
        "Accept" to "*/*",
    )

    /** Direct video.twimg.com URLs accept plain requests; keep headers minimal. */
    private val X_MEDIA_HEADERS = mapOf(
        "User-Agent" to TIKTOK_DESKTOP_USER_AGENT,
        "Accept" to "*/*",
    )

    private val X_RESOLUTION_REGEX = Regex("""/(\d{2,5})x(\d{2,5})/""")
    private val TCO_URL_REGEX = Regex("""https?://t\.co/\S+""")

    private val META_TAG_REGEX = Regex(
        """<meta\s+[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
}
