package com.example.feeder.feed

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.view.LayoutInflater
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import com.example.feeder.R
import com.example.feeder.cache.PreCacheManager
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.util.concurrent.atomic.AtomicBoolean

/** Streaming targets a stable 10-30 s forward buffer with a 1 s startup. */
private const val MIN_BUFFER_MS = 10_000
private const val MAX_BUFFER_MS = 30_000
private const val BUFFER_FOR_PLAYBACK_MS = 1_000
private const val BUFFER_AFTER_REBUFFER_MS = 2_000
private const val PLAYBACK_ERROR_TAG = "FeederPlayback"
private val HTTP_RESPONSE_CODE_PATTERN = Regex("""Response code:\s*(\d{3})""")

/** Removes control characters and blank fields before headers reach ExoPlayer. */
private fun sanitizePlayerHeaders(headers: Map<String, String>): Map<String, String> {
    val sanitized = linkedMapOf<String, String>()
    headers.forEach { (name, value) ->
        val safeName = sanitizePlayerHeaderText(name)
        val safeValue = sanitizePlayerHeaderText(value)
        if (safeName.isNotEmpty() && safeValue.isNotEmpty()) {
            sanitized[safeName] = safeValue
        }
    }
    return sanitized
}

private fun sanitizePlayerHeaderText(value: String?): String =
    value
        ?.filter { character ->
            character.code > 0x1F && character.code != 0x7F
        }
        ?.trim()
        .orEmpty()

private fun isSafePlayerUrl(url: String): Boolean =
    url.isNotBlank() &&
        url.startsWith("http", ignoreCase = true) &&
        url.none { character -> character.code < 0x20 || character.code == 0x7F }

private val redirectCookieHandlerInitialized = AtomicBoolean(false)

/** Lets HttpURLConnection retain cookies received during CDN redirects. */
private fun initializeRedirectCookieHandler() {
    if (redirectCookieHandlerInitialized.compareAndSet(false, true)) {
        try {
            CookieHandler.setDefault(CookieManager(null, CookiePolicy.ACCEPT_ALL))
        } catch (error: Throwable) {
            redirectCookieHandlerInitialized.set(false)
            Log.e(PLAYBACK_ERROR_TAG, "Unable to initialize redirect cookie handler", error)
        }
    }
}

/** Just-in-time resolution state of one pager page. */
sealed interface PageState {
    data object Loading : PageState
    data class Ready(val stream: ResolvedStream) : PageState
    data class Failed(val message: String) : PageState
}

/**
 * Phase 1 vertical video feed.
 *
 * Compact width (phones / folded cover screen): full-screen [VerticalPager]
 * with a source badge, title overlay and tap-to-pause.
 *
 * Medium/Expanded width (e.g. Galaxy Z Fold 6 inner screen): 60/40 split —
 * left is the clean player, right is the info + placeholder algorithm panel
 * (the real transparency panel lands in Phase 3).
 */
@Composable
fun VideoFeedScreen(
    windowSizeClass: WindowSizeClass,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val feed = remember { FeedController(context) }
    DisposableEffect(feed) { onDispose { feed.release() } }

    // Phase 2: FeedStorage (DataStore + JSON) + FeedRepository for the candidate pool.
    val scope = rememberCoroutineScope()
    val storage = remember { FeedStorage.getInstance(context, scope) }
    val repository = remember { FeedRepository(storage, scope) }
    val cache = remember { PreCacheManager.getInstance(context) }

    // Seed default user interests on first run (Phase 3 will wire the feedback buttons).
    LaunchedEffect(Unit) {
        repository.seedDefaultInterests()
    }

    // Load unplayed candidates from storage. Falls back to the Phase 1 test
    // videos when the pool is empty (first run before the discovery worker has
    // populated storage).
    var candidates by remember { mutableStateOf<List<FeedItem>>(emptyList()) }
    LaunchedEffect(Unit) {
        scope.launch {
            candidates = repository.loadCandidates()
        }
    }

    // Unified list used for both page count and pager content: storage
    // candidates when available, otherwise Phase 1 test videos mapped to
    // FeedItem so the pager never indexes into an empty list.
    val feedItems = if (candidates.isNotEmpty()) candidates else testVideosAsFeedItems()

    val pageCount = feedItems.size
    val pagerState = rememberPagerState(pageCount = { pageCount })

    // Phase 2: pre-fetch the next 3-5 items into cache when the user
    // settles on a page, so swiping is instant.
    LaunchedEffect(pagerState.settledPage) {
        val next = if (feedItems.isNotEmpty()) {
            val start = (pagerState.settledPage + 1).coerceAtMost(feedItems.size - 1)
            feedItems.subList(start, (start + 5).coerceAtMost(feedItems.size))
        } else {
            emptyList<FeedItem>()
        }
        cache.prefetchNext(next, count = 5)
    }

    // Resolve the settled page's stream just-in-time via StreamResolver.
    val settledPage = pagerState.settledPage
    LaunchedEffect(settledPage) {
        feed.pageStates[settledPage] = PageState.Loading
        val stream = try {
            if (feedItems.isNotEmpty() && settledPage < feedItems.size) {
                val candidate = feedItems[settledPage]
                repository.resolveStreamFor(candidate)
            } else {
                resolveLegacy(settledPage, feed)
            }
        } catch (e: Exception) {
            feed.pageStates[settledPage] = PageState.Failed(e.message ?: "Extractor failed")
            throw e
        }
        feed.pageStates[settledPage] = PageState.Ready(stream)
    }

    // Feed the settled page's resolved stream into the shared player.
    val settledState = feed.pageStates[settledPage]
    LaunchedEffect(settledPage, settledState) {
        when (val s = settledState) {
            is PageState.Ready -> feed.play(settledPage, s.stream)
            is PageState.Failed -> feed.stopAndClear()
            null, PageState.Loading -> feed.stopAndClear()
        }
    }

    // WindowWidthSizeClass.Medium starts at 600dp: wide windows use the
    // 60/40 split; compact windows keep the full-screen player and overlay.
    val useSplitLayout = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact
    if (!useSplitLayout) {
        FeedPager(feed, pagerState, feedItems, showOverlay = true, modifier = modifier.fillMaxSize())
    } else {
        Row(modifier = modifier.fillMaxSize()) {
            FeedPager(feed, pagerState, feedItems, showOverlay = false, modifier = Modifier.weight(0.6f))
            InfoPanel(feed, pagerState, feedItems, modifier = Modifier.weight(0.4f))
        }
    }
}

/** Resolves a stream for a legacy TestVideo (Phase 1 fallback path). */
private suspend fun resolveLegacy(page: Int, feed: FeedController): ResolvedStream {
    val url = TestVideos.videos[page].pageUrl
    return StreamResolver.resolve(url)
}

/** Maps Phase 1 TestVideos to FeedItem for fallback when storage pool is empty. */
private fun testVideosAsFeedItems(): List<FeedItem> =
    TestVideos.videos.mapIndexed { index, tv ->
        FeedItem(
            id = index.toLong(),
            pageUrl = tv.pageUrl,
            source = tv.source.name,
            title = tv.pageUrl,
            creator = "Unknown",
            durationSec = 0,
        )
    }

/** One shared ExoPlayer for the whole feed + per-page resolution state. */
private class FeedController(context: Context) {
    private val defaultUserAgent = Util.getUserAgent(context, "Feeder")

    /**
     * HTTP headers of the currently loaded video (User-Agent/Referer/Cookie from
     * yt-dlp's VideoInfo or the Reddit resolver). Each media item receives its own
     * data-source factory so headers cannot leak between videos.
     */
    @Volatile
    var currentHeaders: Map<String, String> = emptyMap()

    private var expectedStreamUrl: String? = null
    private var currentPageUrl: String? = null
    private var currentPage: Int = -1
    private var activePlayerView: PlayerView? = null

    val player: ExoPlayer = createPlayer(context)

    private fun createPlayer(context: Context): ExoPlayer {
        initializeRedirectCookieHandler()
        // Keep a comfortable forward buffer so long videos play through
        // network jitter without rebuffering, while still starting after only
        // ~1 second of media.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_AFTER_REBUFFER_MS,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        // Cap resolution/bitrate for adaptive streams. The YouTube test item is
        // a 4K 60 fps clip; decoding 4K in a scrolling feed is what makes
        // playback choppy on phones.
        val trackSelector = DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    .setMaxVideoSize(1920, 1920)
                    .setMaxVideoBitrate(6_000_000),
            )
        }
        return ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .build()
            .apply { repeatMode = Player.REPEAT_MODE_ONE }
    }

    val pageStates = mutableStateMapOf<Int, PageState>()
    var isBuffering by mutableStateOf(false)
    var playbackError by mutableStateOf<String?>(null)
    var isPlaying by mutableStateOf(true)

    init {
        // Application startup normally initializes the singleton first; this is
        // an idempotent fallback for hosts/tests that do not use FeederApplication.
        StreamResolver.initialize(context)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.d(
                    PLAYBACK_ERROR_TAG,
                    "playbackState=$playbackState isPlaying=${player.isPlaying} " +
                        "playWhenReady=${player.playWhenReady}",
                )
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    playbackError = null
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                Log.d(
                    PLAYBACK_ERROR_TAG,
                    "playWhenReady=$playWhenReady reason=$reason",
                )
            }

            override fun onPlayerErrorChanged(error: PlaybackException?) {
                if (error != null) {
                    isBuffering = false
                    playbackError = if (
                        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
                        isCurrentTikTok()
                    ) {
                        describeTikTokHttpError(error).also { message ->
                            Log.e(PLAYBACK_ERROR_TAG, message, error)
                        }
                    } else {
                        error.message ?: "Unknown playback error"
                    }
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                Log.d(
                    PLAYBACK_ERROR_TAG,
                    "onIsPlayingChanged=$playing state=${player.playbackState} " +
                        "playWhenReady=${player.playWhenReady}",
                )
                isPlaying = playing
            }
        })
    }

    private fun isCurrentTikTok(): Boolean =
        currentPageUrl?.contains("tiktok.com", ignoreCase = true) == true ||
            expectedStreamUrl?.contains("tiktok.com", ignoreCase = true) == true

    private fun describeTikTokHttpError(error: PlaybackException): String =
        try {
            val invalidResponse = findInvalidResponse(error)
            val responseCode = invalidResponse?.responseCode ?: findResponseCode(error)
            val requestHeaderKeys = currentHeaders.keys.filterNotNull().sorted()
            // HttpURLConnection's status line is represented by a null map key.
            val responseHeaderKeys = invalidResponse
                ?.headerFields
                ?.keys
                ?.filterNotNull()
                ?.sorted()
                .orEmpty()

            buildString {
                append("TikTok HTTP ")
                append(responseCode?.toString() ?: "unknown")
                append("\nRequest header keys: ")
                append(requestHeaderKeys.joinToString(", ").ifEmpty { "none" })
                if (responseHeaderKeys.isNotEmpty()) {
                    append("\nResponse header keys: ")
                    append(responseHeaderKeys.joinToString(", "))
                }
            }
        } catch (formatError: Throwable) {
            "TikTok HTTP error (${formatError.message ?: "details unavailable"})"
        }

    private fun findInvalidResponse(
        error: Throwable,
    ): HttpDataSource.InvalidResponseCodeException? {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return cause
            cause = cause.cause
        }
        return null
    }

    private fun findResponseCode(error: Throwable): Int? {
        var cause: Throwable? = error
        while (cause != null) {
            val match = HTTP_RESPONSE_CODE_PATTERN.find(cause.message.orEmpty())
            if (match != null) return match.groupValues[1].toIntOrNull()
            cause = cause.cause
        }
        return null
    }

    /**
     * The feed owns exactly one player view for its lifetime. Attaching it never
     * stops playback or tears down the surface: page switches only replace the
     * media source, so swiping does not drop frames on surface re-creation.
     */
    fun attachPlayerView(view: PlayerView) {
        if (activePlayerView === view && view.player === player) return
        activePlayerView?.player = null
        activePlayerView = view
        view.player = player
    }

    fun detachPlayerView(view: PlayerView) {
        if (view.player === player) {
            view.player = null
        }
        if (activePlayerView === view) {
            activePlayerView = null
        }
    }

    fun play(page: Int, stream: ResolvedStream) {
        // Sanitize every header before it can reach HttpURLConnection. This
        // prevents CR/LF injection and malformed yt-dlp headers from crashing
        // media preparation.
        val headers = sanitizePlayerHeaders(stream.httpHeaders)
        val streamUrl = stream.streamUrl.trim()

        if (!isSafePlayerUrl(streamUrl)) {
            expectedStreamUrl = null
            playbackError = "Invalid media URL"
            if (player.playbackState != Player.STATE_IDLE) player.stop()
            return
        }

        // The same item can be replayed by recompositions / listener updates.
        // Re-preparing it would restart from zero; leave the current playback
        // untouched instead.
        if (
            currentPage == page &&
            expectedStreamUrl == streamUrl &&
            player.playbackState != Player.STATE_IDLE
        ) {
            player.play()
            return
        }

        currentPage = page
        currentPageUrl = stream.pageUrl
        expectedStreamUrl = streamUrl
        currentHeaders = headers
        playbackError = null

        try {
            // Build the HTTP factory for this item so User-Agent, Cookie,
            // Referer, and any other yt-dlp headers are scoped to this source.
            val dataSourceFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(headers["User-Agent"] ?: defaultUserAgent)
                .setDefaultRequestProperties(headers)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000)
            val audioUrl = stream.audioStreamUrl
            val mediaSource = if (audioUrl.isNullOrBlank()) {
                // Let Media3 detect the container from the URL/content type
                // (progressive MP4, Reddit HLS, ...).
                DefaultMediaSourceFactory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(streamUrl))
            } else {
                // YouTube adaptive streams deliver video and audio separately;
                // merging them keeps playback in one player/surface.
                MergingMediaSource(
                    ProgressiveMediaSource.Factory(dataSourceFactory)
                        .createMediaSource(MediaItem.fromUri(streamUrl)),
                    ProgressiveMediaSource.Factory(dataSourceFactory)
                        .createMediaSource(MediaItem.fromUri(audioUrl)),
                )
            }
            player.setMediaSource(mediaSource)
            player.prepare()
            player.play()
        } catch (error: Throwable) {
            playbackError = "Unable to prepare video: " +
                (error.message ?: error::class.java.simpleName)
            Log.e(PLAYBACK_ERROR_TAG, playbackError ?: "Unable to prepare video", error)
        }
    }

    fun stopAndClear() {
        currentPage = -1
        currentPageUrl = null
        expectedStreamUrl = null
        playbackError = null
        // Keep the surface attached: only the media is cleared.
        if (player.playbackState != Player.STATE_IDLE) {
            player.stop()
        }
    }

    /** Seek the current playback to [positionMs]. No-op if nothing is loaded. */
    fun seekTo(positionMs: Long) {
        if (player.playbackState == Player.STATE_IDLE) return
        player.seekTo(positionMs)
    }

    fun release() {
        activePlayerView?.player = null
        activePlayerView = null
        player.release()
    }
}

@Composable
private fun FeedPager(
    feed: FeedController,
    pagerState: PagerState,
    items: List<FeedItem>,
    showOverlay: Boolean,
    modifier: Modifier = Modifier,
) {
    val coroutineScope = rememberCoroutineScope()
    // On Android, PointerInputChange.scrollDelta is measured in mouse-wheel tick units
    // (typically ±1.0 per notch), NOT pixels. One accumulated tick unit == one page flip.
    // The accumulator also lets sub-tick trackpad deltas add up to a full page.
    val wheelTickThreshold = 1f
    var scrollAccumulator by remember { mutableFloatStateOf(0f) }

    Box(modifier = modifier.fillMaxSize()) {
        // One player surface for the whole feed, fixed behind the pager. Pages
        // only draw overlays, so scrolling never re-creates the video surface.
        PlayerSurface(feed = feed, modifier = Modifier.fillMaxSize())

        VerticalPager(
            state = pagerState,
            beyondViewportPageCount = 1,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    while (true) {
                        val pointerEvent = awaitPointerEventScope { awaitPointerEvent() }
                        if (pointerEvent.type == PointerEventType.Scroll) {
                            // Ignore events already claimed by another gesture handler.
                            if (pointerEvent.changes.any { it.isConsumed }) continue

                            val deltaY = pointerEvent.changes
                                .map { it.scrollDelta.y }
                                .fold(0f) { acc, v -> acc + v }

                            if (deltaY != 0f) {
                                // Claim the scroll so nothing else (e.g. a nested scrollable) fights us.
                                pointerEvent.changes.forEach { it.consume() }
                                scrollAccumulator += deltaY
                                // Debounce: flip exactly one page once a full tick unit
                                // accumulates, then reset so a single tick/swipe cannot
                                // skip multiple pages.
                                if (abs(scrollAccumulator) >= wheelTickThreshold) {
                                    val direction = if (scrollAccumulator > 0f) 1 else -1
                                    val lastIndex = items.lastIndex
                                    val targetPage =
                                        (pagerState.currentPage + direction).coerceIn(0, lastIndex)
                                    if (targetPage != pagerState.currentPage &&
                                        !pagerState.isScrollInProgress
                                    ) {
                                        coroutineScope.launch {
                                            pagerState.animateScrollToPage(targetPage)
                                        }
                                    }
                                    scrollAccumulator = 0f
                                }
                            }
                        }
                    }
                },
        ) { page ->
            val item = items[page]
            VideoPage(
                video = TestVideo(item.pageUrl, Source.valueOf(item.source)),
                state = feed.pageStates[page],
                isActive = page == pagerState.settledPage,
                feed = feed,
                showOverlay = showOverlay,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** Inflates the feed's only player view; always attached while the feed is composed. */
@Composable
private fun PlayerSurface(
    feed: FeedController,
    modifier: Modifier = Modifier,
) {
    val playerView = remember { mutableStateOf<PlayerView?>(null) }
    AndroidView(
        factory = { context ->
            LayoutInflater.from(context)
                .inflate(R.layout.texture_player_view, null, false) as PlayerView
        },
        update = { view ->
            playerView.value = view
            feed.attachPlayerView(view)
        },
        modifier = modifier,
    )
    DisposableEffect(feed) {
        onDispose {
            playerView.value?.let(feed::detachPlayerView)
        }
    }
}

/** Seekable scrub bar for the active page. Users can drag to skip through the video. */
@Composable
private fun SeekableScrubBar(
    feed: FeedController,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    var isSeeking by remember { mutableStateOf(false) }
    var seekValue by remember { mutableFloatStateOf(0f) }

    Slider(
        value = if (isSeeking) seekValue else progress.coerceIn(0f, 1f),
        onValueChange = { value ->
            isSeeking = true
            seekValue = value
            val positionMs = (value * feed.player.duration.toFloat()).toLong()
                .coerceIn(0L, feed.player.duration)
            feed.seekTo(positionMs)
        },
        onValueChangeFinished = {
            isSeeking = false
            val positionMs = (seekValue * feed.player.duration.toFloat()).toLong()
                .coerceIn(0L, feed.player.duration)
            feed.seekTo(positionMs)
        },
        enabled = feed.player.duration > 0,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    )
}

@Composable
private fun VideoPage(
    video: TestVideo,
    state: PageState?,
    isActive: Boolean,
    feed: FeedController,
    showOverlay: Boolean,
    modifier: Modifier = Modifier,
) {
    // Only the active page polls playback progress, so off-screen pages do no
    // periodic recomposition while the user scrolls.
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isActive, feed) {
        if (!isActive) {
            progress = 0f
            return@LaunchedEffect
        }
        while (true) {
            val player = feed.player
            progress = if (player.duration > 0) {
                (player.currentPosition.toFloat() / player.duration.toFloat())
                    .coerceIn(0f, 1f)
            } else {
                0f
            }
            delay(500)
        }
    }

    Box(
        modifier = modifier
            // Tap-to-pause on the active page (the built-in controller is off,
            // so Compose sees the taps).
            .pointerInput(isActive) {
                if (isActive) {
                    detectTapGestures {
                        feed.player.playWhenReady = !feed.player.playWhenReady
                    }
                }
            },
    ) {
        if (!isActive) return@Box

        when (state) {
            // Subtle loading state while yt-dlp resolves the stream URL.
            null, PageState.Loading -> {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(36.dp),
                )
            }
            is PageState.Failed -> {
                Text(
                    text = "Couldn't load this video\n${state.message}",
                    color = Color(0xFFFF6B6B),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(16.dp),
                )
            }
            is PageState.Ready -> {
                if (feed.isBuffering && feed.playbackError == null) {
                    CircularProgressIndicator(
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(36.dp),
                    )
                }
                feed.playbackError?.let { message ->
                    Text(
                        text = message,
                        color = Color(0xFFFF6B6B),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(16.dp),
                    )
                }
                if (!feed.isPlaying && feed.playbackError == null) {
                    // Paused: play affordance in the center.
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(72.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(modifier = Modifier.size(36.dp)) {
                            drawPath(
                                Path().apply {
                                    moveTo(size.width * 0.25f, size.height * 0.15f)
                                    lineTo(size.width * 0.25f, size.height * 0.85f)
                                    lineTo(size.width * 0.9f, size.height * 0.5f)
                                    close()
                                },
                                Color.White,
                            )
                        }
                    }
                }
            }
        }

        if (showOverlay) {
            SourceBadge(video.source, Modifier.align(Alignment.TopStart).padding(12.dp))
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(16.dp),
            ) {
                when (val s = state) {
                    is PageState.Ready -> {
                        Text(
                            text = s.stream.title,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${s.stream.creator} • ${formatDuration(s.stream.durationSec)}",
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    is PageState.Failed -> {
                        Text(
                            text = "Resolution failed — ${s.message}",
                            color = Color(0xFFFF6B6B),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    else -> {
                        Text(
                            text = video.pageUrl,
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                SeekableScrubBar(
                    feed = feed,
                    progress = progress,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun SourceBadge(source: Source, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = Color.Black.copy(alpha = 0.6f),
    ) {
        Text(
            text = source.badge,
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/** Right pane on Medium/Expanded screens: current item info + algorithm panel placeholder. */
@Composable
private fun InfoPanel(
    feed: FeedController,
    pagerState: PagerState,
    items: List<FeedItem>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val page = pagerState.settledPage
    val item = items[page]
    val video = TestVideo(item.pageUrl, Source.valueOf(item.source))
    val total = items.size
    val state = feed.pageStates[page]

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SourceBadge(video.source)
            Text(
                text = "Item ${page + 1} of $total",
                style = MaterialTheme.typography.labelMedium,
            )
        }

        when (val s = state) {
            null, PageState.Loading -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                    Text("Resolving stream…", style = MaterialTheme.typography.titleMedium)
                }
            }
            is PageState.Failed -> {
                Text(
                    text = "Couldn't resolve this post",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(s.message, style = MaterialTheme.typography.bodySmall)
            }
            is PageState.Ready -> {
                Text(s.stream.title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "by ${s.stream.creator} • ${formatDuration(s.stream.durationSec)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Text("Original link", style = MaterialTheme.typography.labelMedium)
        Text(
            text = video.pageUrl,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Button(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(video.pageUrl)))
        }) {
            Text("Open original")
        }

        // Placeholder for the Phase 3 algorithm transparency panel.
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Algorithm panel (Phase 3)", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Match breakdown, hidden-gem boost, mood dial and " +
                        "\"more/less like this\" buttons land here in Phase 3.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

private fun formatDuration(totalSec: Int): String {
    if (totalSec <= 0) return "--:--"
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
