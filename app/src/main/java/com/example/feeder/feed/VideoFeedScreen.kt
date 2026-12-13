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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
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
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.example.feeder.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.util.concurrent.atomic.AtomicBoolean

/** How many pages after the settled page get pre-resolved for instant swipes. */
private const val PRE_RESOLVE_AHEAD = 2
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

    val pagerState = rememberPagerState(pageCount = { TestVideos.videos.size })

    // Pre-resolve the settled page plus the next two so swiping stays fast.
    // The resolver owns the extraction coroutine; cancelling this UI waiter on
    // a swipe does not cancel the shared app-scoped extraction.
    LaunchedEffect(pagerState.settledPage) {
        val last = TestVideos.videos.lastIndex
        for (page in pagerState.settledPage..minOf(pagerState.settledPage + PRE_RESOLVE_AHEAD, last)) {
            if (feed.pageStates[page] is PageState.Ready) continue
            feed.pageStates[page] = PageState.Loading
            launch {
                try {
                    val stream = StreamResolver.resolve(TestVideos.videos[page].pageUrl)
                    feed.pageStates[page] = PageState.Ready(stream)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    feed.pageStates[page] = PageState.Failed(e.message ?: "Extractor failed")
                }
            }
        }
    }

    // Feed the settled page's resolved stream into the shared player. Every
    // switch clears the old surface and stops playback before loading a new item.
    val settledPage = pagerState.settledPage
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
        FeedPager(feed, pagerState, showOverlay = true, modifier = modifier.fillMaxSize())
    } else {
        Row(modifier = modifier.fillMaxSize()) {
            FeedPager(feed, pagerState, showOverlay = false, modifier = Modifier.weight(0.6f))
            InfoPanel(feed, pagerState, modifier = Modifier.weight(0.4f))
        }
    }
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

    /** Page whose current media item has reached Player.STATE_READY. */
    var readyPage by mutableStateOf<Int?>(null)

    val player: ExoPlayer = createPlayer(context)

    private fun createPlayer(context: Context): ExoPlayer {
        initializeRedirectCookieHandler()
        return ExoPlayer.Builder(context)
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
                isBuffering = playbackState == Player.STATE_BUFFERING
                val playingUri = player.currentMediaItem
                    ?.localConfiguration
                    ?.uri
                    ?.toString()
                if (playbackState == Player.STATE_READY && playingUri == expectedStreamUrl) {
                    readyPage = currentPage
                    playbackError = null
                } else {
                    readyPage = null
                }
            }

            override fun onPlayerErrorChanged(error: PlaybackException?) {
                if (error != null) {
                    isBuffering = false
                    readyPage = null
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

    fun attachPlayerView(view: PlayerView) {
        if (activePlayerView === view) return

        // A new settled page owns the only surface. Clear the previous page's
        // surface before handing the player to this page.
        player.clearVideoSurface()
        player.stop()
        readyPage = null
        activePlayerView?.player = null
        activePlayerView = view
        view.player = player
    }

    fun detachPlayerView(view: PlayerView) {
        view.player = null
        if (activePlayerView === view) {
            player.clearVideoSurface()
            player.stop()
            activePlayerView = null
            readyPage = null
        }
    }

    fun play(page: Int, stream: ResolvedStream) {
        currentPage = page
        currentPageUrl = stream.pageUrl
        readyPage = null
        playbackError = null

        // Sanitize every header before it can reach HttpURLConnection. This
        // prevents CR/LF injection and malformed yt-dlp headers from crashing
        // media preparation.
        val headers = sanitizePlayerHeaders(stream.httpHeaders)
        currentHeaders = headers

        val streamUrl = stream.streamUrl.trim()
        if (!isSafePlayerUrl(streamUrl)) {
            expectedStreamUrl = null
            try {
                player.clearVideoSurface()
                player.stop()
            } catch (error: Throwable) {
                Log.e(PLAYBACK_ERROR_TAG, "Unable to clear invalid media", error)
            }
            playbackError = "Invalid media URL"
            return
        }
        expectedStreamUrl = streamUrl

        try {
            // Detach the old TextureView and stop the old item before switching.
            // Reattach afterward because clearVideoSurface() also clears the
            // PlayerView's current TextureView surface.
            val view = activePlayerView
            view?.player = null
            player.clearVideoSurface()
            player.stop()
            view?.player = player

            // Build the HTTP factory for this item so User-Agent, Cookie,
            // Referer, and any other yt-dlp headers are scoped to this source.
            val mediaItem = MediaItem.fromUri(streamUrl)
            val dataSourceFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(headers["User-Agent"] ?: defaultUserAgent)
                .setDefaultRequestProperties(headers)
                .setAllowCrossProtocolRedirects(true)
            val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
                .createMediaSource(mediaItem)
            player.setMediaSource(mediaSource)
            player.prepare()
            player.play()
        } catch (error: Throwable) {
            readyPage = null
            playbackError = "Unable to prepare video: " +
                (error.message ?: error::class.java.simpleName)
            Log.e(PLAYBACK_ERROR_TAG, playbackError ?: "Unable to prepare video", error)
        }
    }

    fun stopAndClear() {
        currentPage = -1
        currentPageUrl = null
        expectedStreamUrl = null
        readyPage = null
        player.clearVideoSurface()
        player.stop()
    }

    fun release() {
        activePlayerView?.player = null
        activePlayerView = null
        player.clearVideoSurface()
        player.stop()
        player.release()
    }
}

@Composable
private fun FeedPager(
    feed: FeedController,
    pagerState: PagerState,
    showOverlay: Boolean,
    modifier: Modifier = Modifier,
) {
    VerticalPager(state = pagerState, modifier = modifier.fillMaxSize()) { page ->
        VideoPage(
            page = page,
            video = TestVideos.videos[page],
            state = feed.pageStates[page],
            isActive = page == pagerState.settledPage,
            feed = feed,
            showOverlay = showOverlay,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun VideoPage(
    page: Int,
    video: TestVideo,
    state: PageState?,
    isActive: Boolean,
    feed: FeedController,
    showOverlay: Boolean,
    modifier: Modifier = Modifier,
) {
    // Handle on the inflated view so the player surface can be released on dispose.
    val playerViewRef = remember { mutableStateOf<PlayerView?>(null) }
    DisposableEffect(feed) {
        onDispose {
            playerViewRef.value?.let(feed::detachPlayerView)
        }
    }

    // Lightly polled playback progress for the scrub bar.
    val progress by produceState(0f, feed.player) {
        while (true) {
            val p = feed.player
            value = if (p.duration > 0) p.currentPosition.toFloat() / p.duration.toFloat() else 0f
            delay(250)
        }
    }
    val isCurrentPageReady = isActive && feed.readyPage == page

    Box(
        modifier = modifier
            .background(Color.Black)
            // Tap-to-pause on the active page (the built-in controller is off,
            // so Compose sees the taps).
            .pointerInput(isActive) {
                detectTapGestures {
                    if (isActive) feed.player.playWhenReady = !feed.player.playWhenReady
                }
            },
    ) {
        AndroidView(
            factory = { ctx ->
                LayoutInflater.from(ctx)
                    .inflate(R.layout.texture_player_view, null, false) as PlayerView
            },
            update = { view ->
                playerViewRef.value = view
                // Only the settled page owns the player surface; attaching the same
                // player to several pager pages makes them steal the surface.
                if (isActive) {
                    feed.attachPlayerView(view)
                } else {
                    feed.detachPlayerView(view)
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .alpha(if (isCurrentPageReady) 1f else 0f),
        )

        if (isActive) {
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
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.3f),
                    )
                }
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
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val page = pagerState.settledPage
    val video = TestVideos.videos[page]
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
                text = "Item ${page + 1} of ${TestVideos.videos.size}",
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
